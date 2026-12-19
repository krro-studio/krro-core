package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import clojure.lang.Keyword;
import java.util.Set;

/**
 * 数据库履约契约：krro-core 唯一定义的持久化入口，krro-platform 只做实现。
 * 提供 <b>提交历史的树形追踪能力</b>，是 {@link DBSession} 的底层支持。
 *
 * <p><b>对外承诺的数据模型</b>：数据由某一个 Checkpoint + 从该 Checkpoint
 * 开始的 Commit（一条 {@link DataItemDiff} 变换的提交）导出；Checkpoint 与 Commit 各有
 * {@link CheckpointId} / {@link CommitId}。对某个状态的定位是这两个 id 加
 * 一个安全保证 SHA 字符串，即 {@link DBSnapshotPointer}。sha 不强制有值：
 * 无 sha 时指针不可靠，可能只是内存态指针，不是可靠的存储分发指针。
 * 历史是 Checkpoint、Commit 以及之间的 {@link DataDiff} 形成的<b>树林</b>。
 *
 * <p>每个方法返回一个顶层唯一定义、{@code DB} 前缀的专属结果类：无泛型、
 * 不返回裸数据，日后某个结果想加字段只改它自己。失败与失效一律由结果类
 * 表达，不向外抛异常；底层故障原样作 {@code error} 保留。
 *
 * <p><b>历史压缩（Compaction）</b>不是一个带 spec 参数的方法，而是九个按
 * 序号 1..9 排列的形态方法：<b>基元 1 / 7 / 8 / 9</b> 与 <b>HEAD 遍历便利
 * 2..6</b> 分开归类，九个方法共用唯一 {@link DBCompactResult}；共同规则写在
 * 该方法组前。没有压缩时状态是树，丢弃会让子树分离成树林。窗口 / 孤儿回收 /
 * 保留 N 个 Checkpoint 属于用户策略决策，不进本接口。
 *
 * <p><b>成功后返回审计日志</b>：COMMIT / CHECKPOINT / HEAD / COMPACT 四类会
 * 写记录的操作，成功结果类一律携带本次写下的 {@link DBLog}（{@code getLog()}）。
 * COMMIT 与 CHECKPOINT 的额外元信息经参数类 {@link DBLogMeta} 传入；
 * HEAD 与压缩动作由 DBManager 以空元信息生成对应 {@link DBLog.Kind} 的日志。
 *
 * <p><b>本接口是存储层，不是运行时权威</b>：运行时权威态在
 * {@link DBSession} 的共享内存态里，本接口只负责归档与重放。异步消费在
 * 实现侧，其失败在存储层之外没有人可以恢复，只有 Session 才握有
 * 「重新提交 / 重试」的选择权，故失败一律带内转成 {@code Result.failure(...)} 的异常。
 *
 * <p><b>本接口不由功能插件或用户直接调用</b>：装配期由
 * {@link Databases#install(DBManager)} 注入，{@code Databases.get()} 不对外
 * 暴露；Session 是用户唯一入口。
 */
public interface DBManager {

    /** id 取自 {@code spec.id}；纯内存登记，不触发 IO，不重复传递 id。 */
    Result<DBDefineResult> define(DBSpec spec);

    /** id → DBSpec 查询：Session 构造与路由只传 id。 */
    Result<DBSpecResult> spec(Keyword dbid);

    /**
     * 1. 查询当前权威状态：内部已经从 Checkpoint 应用了所有 Commit，
     * 交付的是 {@link DataItem} 与 HEAD {@link DBSnapshotPointer}。
     *
     * <p><b>新 DB 尚未落盘时</b>，{@link DBSpec#getSeed()} 就是初始快照：
     * HEAD 指向该快照的 CHECKPOINT 基线（{@code commit == null}、无 sha 的
     * 不可靠内存指针），不存在「查询失败、head 为 null」这一态。只读查询
     * 不自举、不写盘；首次写操作落盘后 HEAD 升级为可靠指针，节点位置不变
     * （sha 是安全保证，不是位置）。成功时结果的 {@code head} 必不为 null。
     */
    Result<DBStateResult> state(Keyword dbid);

    /**
     * 2. 查询 Diff：给定两个指针，返回用于 from → to 迁移的
     * {@link DBDiffSequence}（{@link DataDiff} 序列）。
     *
     * <p>序列可携带<b>伴生的轻量路径元数据</b>
     * {@link DBDiffSequence#getTouchedPaths()}：由本层从 提交记录顺手带上，
     * 不含任何 {@link DataDiff} 值、不需物化，供需要结构信息的消费方读取
     * （相交规则与 {@link DBPathVerdictCache#intersects} 共用）。不可用时
     * {@link DBDiffSequence#pathsKnown()} 为 false。
     * <b>{@link DBSession#pathChanged} 不依赖它</b>：判据是纯内存窗口，
     * 本 API 内不发生 IO。
     */
    Result<DBDiffResult> diff(Keyword dbid, DBSnapshotPointer from, DBSnapshotPointer to);

    /**
     * 3. 查询两点间的路径统计数据：步长、数据统计 blob 大小等，供 Session 决策从当前
     * 状态转移，还是从某个选定的 Checkpoint 转移更合适。
     *
     * <p><b>决策的矛盾</b>：从当前状态转移需要完整的 diff 序列、diff 数据长
     * （steps / blobBytes 大），但不需要整体取一次 Checkpoint；从选定
     * Checkpoint 转移相反，必须整块取一次 Checkpoint（checkpointBytes 全量
     * 读），但之后到达目标的 diff 可能很短（checkpointSteps 小）。两条路径
     * 代价互补，没有无条件占优者，所以 {@link DBStats} 同时给出两组量，
     * 由 Session 依当前数据分布选路（默认启发式见
     * {@link DBStats#preferCheckpoint()}）。
     */
    Result<DBStatsResult> pathStats(Keyword dbid, DBSnapshotPointer from, DBSnapshotPointer to);

    /**
     * 4. Commit（履约面，由 Session 调用）：{@code diff} 是 Session 内求出的
     * <b>完全数据库数据的提交</b>，故声明 {@link DatabaseDiff} 而非通用
     * {@link DataItemDiff}——履约面期待的就是数据库根级变换，类型上直接
     * 挡住单个数据项的 diff 被写进提交记录。<b>不收裸
     * {@code List<Oplog>}</b>，ops 只在实现层写盘时由
     * {@link DataItemDiff#getOps()} 取出编码。{@code meta} 是<b>审计元信息参数类</b>
     * {@link DBLogMeta}（message / email / username）。DBManager 据此按
     * {@link DBLog} 审计值按布局版本的编码标准编进同一
     * 条 提交记录（共享整条 CRC），成功时由 {@link DBCommitResult#getLog()}
     * 返回该日志。
     *
     * <p>返回带 SHA 的可靠 {@link DBSnapshotPointer}（{@code getPointer()}）。
     */
    Result<DBCommitResult> commit(Keyword dbid, DBSnapshotPointer parent,
                          DatabaseDiff diff, DBLogMeta meta);

    /**
     * 5. Checkpoint：把 {@code base} 处归档为基线，返回新 CheckpointId。
     *
     * <p><b>本方法会改变头指针</b>，即便 HEAD 指向的数据本质上没变。
     * 形态从「旧 Checkpoint + 若干 Commit」变成
     * 「<b>新 CHECKPOINT + 无 COMMIT</b>」，这是两个<b>不一样的指针</b>：
     * checkpoint id 换了、commit 序列清空、sha 也重新计算；新 HEAD 是
     * {@link DBSnapshotPointer#isCheckpoint()} 为 true 的<b>基线指针</b>
     * （{@code commit == null}），不是伪造的空提交。不要把它理解成
     * 「只是额外创建一份归档数据、指针不动」——它是重写历史基线，
     * 会同时移动 HEAD 到新 Checkpoint 处。
     *
     * <p>{@code meta} 是审计元信息参数类 {@link DBLogMeta}，<b>必须带非空
     * message</b>（Checkpoint 是可定位的版本，与 git 的版本 message 约定一致）；
     * 不满足时以 {@code Result.failure(...)} 返回、不执行归档。
     * COMMIT 不强制 message。成功时 {@link DBCheckpointResult#getLog()} 返回按
     * 按布局版本的编码标准生成的 {@link DBLog.Kind#CHECKPOINT} 日志。
     *
     * <p>新 {@link CheckpointId} 的 {@link CheckpointId#getOrigin()} 就是
     * {@code base}：这条 Checkpoint 溯源边保留了历史先后顺序，压缩挖掉
     * 子树后仍能回溯更早基线。
     */
    Result<DBCheckpointResult> checkpoint(Keyword dbid, DBSnapshotPointer base,
                                  DBLogMeta meta);

    /**
     * 6. HEAD 指针的移动：DBManager 的 HEAD 就是 {@link DBSnapshotPointer}。
     * 成功时 {@link DBHeadResult#getLog()} 返回 {@link DBLog.Kind#HEAD} 日志
     * （身份字段由本方法以 {@link DBLogMeta#empty()} 生成）。
     */
    Result<DBHeadResult> head(Keyword dbid, DBSnapshotPointer target);

    // ─────────────────── 7. 历史压缩（Compaction） ───────────────────
    //
    // <p><b>重排序与分组</b>：下面九个方法严格按<b>序号 1..9</b> 排列；
    // 序号把两类方法分开归类——
    // <ul>
    //   <li><b>基元方法 1 / 7 / 8 / 9</b>：最基元的压缩 API，能表达所有整理
    //       工作；分别标 {@code <b>基元 1</b>}，{@code <b>基元 7</b>}，
    //       {@code <b>基元 8</b>}，{@code <b>基元 9</b>}。基元 1 连基线一起
    //       删，基元 9 保留 CHECKPOINT、只清派生 COMMIT 与旁支，精确互补。</li>
    //   <li><b>HEAD 遍历便利方法 2 / 3 / 4 / 5 / 6</b>：基于 HEAD 指针沿溯源
    //       链遍历定位的方便操作，只做定位 + 组合基元，不引入新能力；
    //       分别标 {@code <b>遍历 2</b>} … {@code <b>遍历 6</b>}。</li>
    // </ul>
    // 序号连续可读，基元与遍历不交错混排成一组；共同结果类只有一个
    // {@link DBCompactResult}，不一种形态一个类；成功时 getLog() 返回
    // {@link DBLog.Kind#COMPACT} 日志。
    //
    // <p><b>共同规则（九个方法都必须保证）</b>：下面这组只约束本节
    // 1..9 形态；<b>九形态之后的溯源边管理
    // ({@link #detachCheckpointOrigin}) 不在此列</b>——它不丢弃 / 清理任何
    // 节点，只切换 CHECKPOINT 与溯源 COMMIT 的关联，不受规则 1 / 2 的
    // 保护拒绝约束。
    // <ol>
    //   <li><b>除非特别说明，否则整理方法不会影响 HEAD 指针所在的
    //       CHECKPOINT，以及其所有的子分支</b>。「特别说明」的例外只有
    //       遍历 4 与遍历 6：二者会以 HEAD 指针建立 / 重建 CHECKPOINT，
    //       因此<b>会改变头指针</b>。</li>
    //   <li><b>如果用户指定的区域精确指向 HEAD 指针所在 CHECKPOINT 区域</b>
    //       （主要发生在基元 1），<b>返回会携带错误信息</b>：由
    //       {@code Result.failure(...)} 承载
    //       {@link DBHeadCheckpointProtectedException}，不抛异常、不执行
    //       整理。这是可判定的保护拒绝，调用方能与普通 I/O 故障区分。</li>
    //   <li>保留下来的每个 COMMIT 必须能溯源到某个保留的 CHECKPOINT——
    //       不存在「有 COMMIT 而无 CHECKPOINT 溯源」的游离子树。这种情况
    //       数据根本无法恢复，因此它是 DBManager 必须维持的<b>不变量</b>，
    //       不是需要额外调用清理方法去回收的状态；任何整理动作结束时都不
    //       得留下这样的节点。</li>
    //   <li>HEAD 所在的子树是权威分支；其余保留子树只是可达旁支，
    //       {@link #head} 移动时仍按 {@link DBSnapshotPointer} 定位。</li>
    // </ol>
    // <p><b>为什么是多个方法而不是一个 spec 参数</b>：形态之间参数与语义
    // 差别大，一个 spec 等于把接口变成带标签的联合类型。每种形态一个方法，
    // 签名即语义；但结果形态一致，所以共用唯一结果类。反过来，<b>按数量 /
    // 时间窗口、回收孤儿、保留 N 个 Checkpoint</b> 这类属于用户的策略决策：
    // DBManager 无法编程判定「最近几个才算合适」，提供了也不能自动决断，
    // 因此不进本接口；调用方若要，可先 {@link #history} 查树林自行决断，
    // 再调基元。
    // <p><b>树林</b>：没有历史压缩时状态是树；丢弃会在中间挖掉节点，剩下的
    // 子树可能彼此失去共同根，树退化成树林（见 {@link DBHistoryForest}）。
    // {@link DBCompactResult} 的 {@code head} / {@code keptCheckpoint} 标明
    // 权威分支的保留边界。
    //
    // <p><b>多头模型，没有显式 branch</b>：提交是记录数据、不是打版本，
    // 打版本的是 CHECKPOINT（用户显式标签）。分支是 {@code parent} 关系逼
    // 出来的形态，不是声明出来的隔离单元；{@link #head} 把头指针移到图上
    // 另一位置、旧链不删，于是 HEAD 移动过程中产生若干分支。
    //
    // <p><b>多头指针的唯一动机是支持协作</b>：单份头指针下，远程托管无法
    // 在一个仓库里表达多个状态，用户也就无法在一个仓库中并行工作。因此
    // 指针<b>不是简单的位置数据</b>，而是<b>有身份、可持久化标识的实体</b>
    // ——身份 + 当前 {@link DBSnapshotPointer} 位置。git 的 branch 本质上
    // 就是指针的身份：别人往远程 push 了进度，本地先 pull；
    // pull 到哪里的依据正是 branch 这个指针身份。
    //
    // <p><b>命名定稿：这个实体叫 DBRef</b>，身份叫 {@code DBRefId}（与
    // {@code CommitId} / {@code CheckpointId} 同风格的 id 值类）；
    // {@link DBSnapshotPointer} 保持原义，只表示「图上某个位置的标识」，
    // 是 DBRef 的当前位置、不是身份本身。{@link #head} 系列不改名：
    // 单份 head 即「默认 DBRef 的位置」，多头化后该方法移动默认 ref。
    // 我们与 git 类似但不同：都有身份，但
    // git 的 branch 是隔离的指针 + 完整快照 DAG；我们是
    // <b>同一张图不同位置的具名指针</b>，共享同一份树林、彼此不隔离。
    //
    // <p><b>当前身份是本地 DB 的全局状态</b>：以哪个 {@code DBRefId} 操作
    // <b>不需要显式声明</b>，它与当前状态强绑定。当前 API 不因此改动——
    // 它们操作的就是本地 DB 当前记录的那个身份，在当前实现即默认身份；
    // {@link #head} 读写的仍是它的位置。git 里 {@code HEAD} 作为符号引用
    // 指向当前 branch 是同一层定性：命令默认作用于当前身份，不逐次传参。
    //
    // <p><b>pull 的本质</b>：把本地这个身份 {@code DBRef} 的 position
    // 移到对端记录的该身份位置。该位置的 COMMIT 本地可能没有，
    // 必须先把缺失节点从对端拉下来并入同一张图，<b>才能</b>移动过去
    // ——位置必须先在本地图上可验证（拓扑 + sha），否则等于制造一个
    // 悬空 HEAD，下次
    // 加载只会落进恢复层 bootstrap。与恢复层是同一条不变量的两种走法：
    // 恢复是「在本地已有节点里选可验证落点」，pull 是「先把远端位置变成
    // 本地已有节点，再落到它」。
    //
    // <p><b>两层定序要分清</b>：图内先后由拓扑 + sha 判定，不依赖指针；
    // 协作层 pull / push 的路由由<b>指针身份</b>判定。指针身份参与协作
    // 定序，不参与图内定序；不引入外部权威序 / 版本向量。
    //
    // <p><b>A 段两项设计定稿（只定设计，不改实现行为）</b>：A-1 令
    // {@code moveCheckpoint} 兑现「origin 有效 ⇒ 重连拓扑 / 无效 ⇒ 移动 +
    // 即时删除被吸收段」，删除前按 {@code DBRefId} 枚举本地 ref 与对端
    // 声明视图做悬空判定，段外 parent 须经 rehang 重挂到新基线；A-2 给路径
    // 折叠代数补段起始值树（{@code from} 位置的 CHECKPOINT 基线可直接求
    // 得），把祖先覆盖剪枝与存在性翻转从保守拒绝转为可执行消去。两者均
    // 不扩大本接口 / {@code DBSession} 方法面，不改动已定稿的窗口判据、
    // 双向等价与所有权边界。
    //
    // <p><b>协作协议层与 git 对齐</b>：ref 声明、want/have 协商、按内容
    // 寻址的节点/载荷传输、先校验后入图、最后原子移动 ref、非快进拒绝，
    // 都沿用 git 的成熟语义；差异只在存储模型（CHECKPOINT 基线 + 变换
    // 序列，不是完整目录树快照）与「没有隔离的 branch」。协议是<b>独立
    // 装配层接口</b>，不碰本地权威态，因此<b>本接口与 DBSession 方法面
    // 一概不因此改动</b>；对端可以是远程托管服务器，也可以是本地另一个
    // DB 位置，协议不区分。
    //
    // <p><b>stage 与 commit 合并了</b>：数据不是磁盘文件夹里的陌生文件，
    // 全都是用户资产、全都要追踪，不需要用户区分那么多数据状态——没有
    // index / 工作树 / 暂存区，提交即记录变换。这也解释了自动保存为何成立、
    // 合并为何整体拒绝（没有 index 承载冲突态）、以及提交为何只是记录数据。
    //
    // <p>任何删段 / 折叠动作都要考虑「哪些具名指针落在被删段上」，不能
    // 只看单份 head；身份本身不得被段删除抹掉。共同规则 1 的保护集在多头
    // 下应读作「各指针所在子树的并集」。

    /**
     * <b>基元 1</b>：丢弃 {@code checkpoint} 指定的 CHECKPOINT，以及从它身上
     * 衍生的所有 COMMIT。
     *
     * <p>其余整理工作都可由本基元与 {@link #mergeCommits} /
     * {@link #moveCheckpoint} 组合表达。受共同规则 2 约束：指定的区域精确
     * 指向 HEAD 指针所在 CHECKPOINT 区域时，{@link DBCompactResult} 携带
     * {@link DBHeadCheckpointProtectedException} 错误信息返回。
     */
    Result<DBCompactResult> discardCheckpointSubtree(
            Keyword dbid, DBSnapshotPointer checkpoint);

    /**
     * <b>遍历 2</b>：线性化历史。砍掉 HEAD 溯源链以外的全部分叉旁支，
     * 保留链上<b>全部</b>节点（链上各 CHECKPOINT 与中间 COMMIT 都在），
     * 不压缩、不合并链上节点。结果是一条从无父 CHECKPOINT 到 HEAD 的
     * 单链，但仍带若干 CHECKPOINT 基线。
     */
    Result<DBCompactResult> linearizeHistory(Keyword dbid);

    /**
     * <b>遍历 3</b>：折叠历史 = <b>线性化历史 + 历史的所有 COMMIT</b>。
     * 在 {@link #linearizeHistory} 基础上，把链上历史段的 COMMIT 用
     * {@link #mergeCommits} 基元折叠掉，压成一条 CHECKPOINT 链；CHECKPOINT
     * 本身是完整基线，折叠后每个 CHECKPOINT 仍自解释。
     *
     * <p><b>边界</b>：共同规则 1 保护 HEAD 所在的 CHECKPOINT <b>及其所有
     * 子分支</b>，所以折叠的是「HEAD 溯源链上的历史段」，最近 CHECKPOINT →
     * HEAD 之间与该 CHECKPOINT 的子分支不受影响。想连这些一起丢，用遍历 6。
     */
    Result<DBCompactResult> foldHistory(Keyword dbid);

    /**
     * <b>遍历 4</b>：丢弃所有历史，直到 HEAD 指针。
     *
     * <p><b>特别说明（共同规则 1 的例外）</b>：<b>会以 HEAD 指针建立
     * CHECKPOINT</b>，因此<b>会改变头指针</b>——形态从「旧 CHECKPOINT +
     * 若干 COMMIT」变成「新 CHECKPOINT + 从头重挂的 COMMIT」，是两个不一样
     * 的指针。旧 CHECKPOINT、旧 COMMIT 与旧旁支全部删除；HEAD 所在
     * CHECKPOINT 的子分支（<b>包括往后的 COMMIT</b>）重挂到新基线后保留。
     * 与遍历 6 的区别正在于本方法不丢弃往后的 COMMIT。
     */
    Result<DBCompactResult> discardBeforeHead(Keyword dbid);

    /**
     * <b>遍历 5</b>：丢弃所有历史，直到 <b>HEAD 指针所在的 CHECKPOINT</b>。
     *
     * <p>不新建 CHECKPOINT、<b>不改变头指针</b>：只是把该 CHECKPOINT 之前
     * 的更早 CHECKPOINT 及其 COMMIT 全部删除，HEAD 所在的 CHECKPOINT
     * <b>以及其所有子分支</b>按共同规则 1 原样保留（含往后的 COMMIT）。
     * 相比遍历 4，省掉了重建基线与重挂子树的开销。
     */
    Result<DBCompactResult> discardBeforeHeadCheckpoint(Keyword dbid);

    /**
     * <b>遍历 6</b>：丢弃所有，<b>以 HEAD 指针重建 CHECKPOINT</b>，
     * 其他的 CHECKPOINT、COMMIT <b>全部丢弃（包括往后的）</b>。
     *
     * <p><b>特别说明（共同规则 1 的例外）</b>：这是唯一连 HEAD 所在
     * CHECKPOINT 的子分支都不保留的整理方法；<b>会改变头指针</b>，结果只剩
     * 一个新 CHECKPOINT、无 COMMIT。与遍历 4 互补：后者保留重挂后往后的
     * COMMIT，本方法不保留。
     */
    Result<DBCompactResult> rebuildHeadCheckpoint(Keyword dbid);

    /**
     * <b>基元 7 = 历史折叠</b>：把 {@code from} → {@code to} 之间一段连续的
     * COMMIT 序列合成为一个 COMMIT。不再只拼 ops：由 {@link OplogFold} 做
     * 路径覆盖消去（core 的代数，与实例类型无关），由
     * {@link IDataType#foldable()} / {@link IDataType#fold} 做实例内部差分
     * 复合，产出与原序列<b>正向与反向都等价</b>的净 ops。中间载荷不再写盘，
     * 步数、ops 数与 blob 写放大一起降下来。被融并掉的中间 COMMIT 指针失效。
     *
     * <p><b>窗口是硬条件，任一不满足即 {@code Result.failure} 携带
     * {@link DBFoldNonLinearException}</b>：线性链（{@code [from, to)} 内
     * 每个节点出度恰为 1，{@code to} 出度不限——子指针整体重挂到融合节点）、
     * 不跨 CHECKPOINT（CHECKPOINT 只能通过基元 8 移动）、以及
     * <b>HEAD 若落在窗口内必须是 {@code to}</b>（中间覆盖 HEAD 会毁掉当前
     * 状态）。有分支是<b>拒绝</b>而不是「遇分支即止」——后者是
     * {@code DBSession#setAutoPrune} 的渐进语义。落在 HEAD 所在 CHECKPOINT
     * 子树内同样合法：折叠不破坏 HEAD 的溯源求值。
     *
     * <p><b>日志丢失是折叠的固有语义</b>，与 git 的 squash / rebase 一样；
     * 融合节点就是一条普通的净变换边 + 新 sha，{@link DBCommitNode} 不
     * 标记「融合过」，旧→新位置由 {@link DBLog.Kind#COMPACT} 承载。
     * 折叠动作不新增所有权释放点，凭据仍沿 Oplog 顶层载荷收集。
     */
    Result<DBCompactResult> mergeCommits(Keyword dbid,
                              DBSnapshotPointer from, DBSnapshotPointer to);

    /**
     * <b>基元 8</b>：把 CHECKPOINT 前向 / 后向移动（少见操作）：
     * {@code offset} 为带符号步长，正=沿 COMMIT 方向前移、负=后移。移动后
     * 原 CHECKPOINT 的派生链按新基线重挂，受共同规则约束。
     * <b>在调整图结构时有用</b>。
     *
     * <p><b>开销与指针有效性</b>：本基元开销大，但使得图能整理成任意形状。
     * 大部分<b>子指针仍然有效</b>，因为 {@code idNumber} 不是索引、是 id；
     * <b>例外是向前移动后不再属于我们的指针</b>——它们随被移走的节点一起
     * 失效。
     *
     * <p><b>数据丢失边界</b>：CHECKPOINT 的父 CHECKPOINT 尚未被删除时，
     * 旧数据仍可溯源、不会被丢弃；一旦父 CHECKPOINT 已被删除，<b>向前移动
     * 会丢弃旧 CHECKPOINT 的 DataDiff，那是真正的数据丢失</b>，不是归档
     * 整理。实现必须在此时保守处理或返回 {@code error}。
     *
     * <p><b>失败与继承规则</b>：
     * <ul>
     *   <li>CHECKPOINT 有子分支时<b>无法向前移动</b>，返回失败——前移会把
     *       分支切走，图结构不容许。</li>
     *   <li>CHECKPOINT 向上无 DataDiff 时移动失败（没有可迁移的变换）。</li>
     *   <li>向上 DataDiff 存在分支时，移动后<b>继承该分支</b>，不另造根。</li>
     * </ul>
     *
     * <p><b>前向移动的 origin 处理（拓扑 + sha 定序）</b>：重建方向恒为
     * 「基线 root + 沿 COMMIT 方向重放变换」，{@code origin} 只是回指溯源边，
     * 不承载「从基线往回走」的变换，因此<b>不支持从基线后退的表达</b>。
     * <ul>
     *   <li><b>origin 有效 ⇒ 重连拓扑</b>：新基线的 {@code origin} = 旧
     *       CHECKPOINT 的 {@code origin}，溯源边跨过被吸收的 COMMIT 段；
     *       指向段内最后一个 COMMIT 会随它一起被删、origin 悬空。按最小惊讶
     *       原则，前移不该顺手丢掉回退能力——丢溯源是
     *       {@link #detachCheckpointOrigin} 那种带显式代价的独立动作。</li>
     *   <li><b>origin 无效 ⇒ 移动 + 即时删除旧提交</b>：没有可回接的锚点，
     *       旧提交既不在可达 HEAD 链上也没有 origin 需要它们，不重连、不伪造
     *       溯源。<b>不留不可达旁支</b>：允许「从基线反向应用」的路径保留会
     *       让局部 tree 失去可靠起点，折叠 / 合并窗口判定与远程协作的 LCA
     *       判定都要多一层资格检查。与恢复层的「被动残留、不自动回收」明确
     *       区分：压缩是主动删文件。</li>
     * </ul>
     * 基线是用户显式打的标签，<b>自动策略（{@code DBSession#setAutoPrune}）
     * 永远不调本方法</b>；前移只由用户手动操作。
     */
    Result<DBCompactResult> moveCheckpoint(Keyword dbid, DBSnapshotPointer checkpoint,
                                long offset);

    /**
     * <b>基元 9</b>：只清理 {@code checkpoint} 指定的 CHECKPOINT 上发散出来的
     * <b>所有 COMMIT 与所有分支</b>，<b>CHECKPOINT 节点本身保留</b>。
     *
     * <p>与基元 1 {@link #discardCheckpointSubtree} 精确互补：基元 1 连基线
     * 一起删、CHECKPOINT 不复存在；本方法把 CHECKPOINT 留作仍可定位的完整
     * 基线，只砍掉它派生出来的全部 COMMIT（含旁支）。清理后该 CHECKPOINT
     * 仍可作为权威态查询与后续提交的起点。
     *
     * <p>共同规则 2 对本方法同样适用：指定区域精确指向 HEAD 所在 CHECKPOINT
     * 区域时（会切断 HEAD 的溯源 COMMIT、使头指针悬空），
     * {@link DBCompactResult} 携带 {@link DBHeadCheckpointProtectedException}
     * 错误信息返回，不执行清理。
     */
    Result<DBCompactResult> discardCheckpointCommits(
            Keyword dbid, DBSnapshotPointer checkpoint);

    // ───────────────── 溯源边管理（独立于九个压缩形态，不进 1..9 序号） ─────────────────

    /**
     * <b>手动切断某个 CHECKPOINT 与 origin 的关联</b>：清空该 CHECKPOINT 的
     * {@link CheckpointId#getOrigin()} 溯源边，使它成为无来源的<b>根</b>
     * CHECKPOINT。只重写这一份基线的溯源字段，<b>基线数据、sha、节点位置
     * 都不变，不删任何 COMMIT / CHECKPOINT、不改 HEAD</b>；因为身份只认
     * {@code idNumber}，已有指针继续有效。
     *
     * <p><b>代价（显式、可判定的能力削减）</b>：origin 是 CHECKPOINT 之间
     * 唯一的溯源边，基线位置的父位置借它跨到父 CHECKPOINT。清空后<b>无法
     * 通过该 CHECKPOINT 往前回退到更早基线，跨 CHECKPOINT 的 undo 从这里
     * 断掉</b>；树林在此分离，但权威态数据不受影响。
     *
     * <p><b>收益</b>：切断后旧基线的 original COMMIT 不再可观测，正是
     * {@link DBSession#setAutoPrune} 契约里「HEAD 所在 CHECKPOINT 的
     * original COMMIT 失效」的触发条件，于是中间 COMMIT 得以逐渐自动合并到
     * CHECKPOINT（CHECKPOINT 向前移动），占用回到合理范围。<b>从该
     * CHECKPOINT 衍生出去的 CHECKPOINT 仍带各自的 origin</b>，仍是线性链的
     * 一段，自动清理照常生效。
     *
     * <p><b>边界</b>：本方法<b>不在共同规则 1 / 2 的保护范围内</b>。共同规则
     * 保护的是 HEAD 所在 CHECKPOINT 及其子分支不被丢弃 / 清理动作影响，而本
     * 方法处理的是<b>CHECKPOINT 与溯源 COMMIT 的关联</b>：只切换一份基线的
     * origin 溯源边，不删任何 COMMIT / CHECKPOINT、不改 HEAD。因此落在
     * <b>HEAD 所在 CHECKPOINT 同样合法</b>——它的溯源被切换成根，而 HEAD
     * 本身依旧可以从该 CHECKPOINT 基线完整恢复；落在 HEAD 溯源链上的更早
     * CHECKPOINT 也不拒绝，不携带 {@link DBHeadCheckpointProtectedException}。
     * 唯一失败情形是 CHECKPOINT 不存在（普通 error）。根 CHECKPOINT
     * （origin 已为 null）幂等成功、prunedCount 为 0。
     *
     * <p>这是改历史图结构的整理动作，成功时与九个压缩形态共用唯一
     * {@link DBCompactResult} 并写 {@link DBLog.Kind#COMPACT} 日志；不并入
     * 1..9 的基元 / 遍历分类。
     */
    Result<DBCompactResult> detachCheckpointOrigin(
            Keyword dbid, DBSnapshotPointer checkpoint);

    /**
     * 8. 整个数据库的<b>审计历史查询</b>：Checkpoint / Commit 拓扑形成的
     * <b>树林</b>（{@link DBHistoryForest}），多根、互不连通，不是单棵树。
     * 每个 {@link DBCommitNode} 是一条 {@code parent → commit} 的有向边，
     * 只带 {@code checkpoint / commit / parent / sha} 审计与指针信息，
     * <b>边不带载荷、不返回 {@link DataDiff} 等业务对象</b>，查询不物化
     * 差分、不发生所有权交接。差分载荷由 {@link #diff} 的
     * {@link DBDiffSequence#getSteps()} 单独交付。
     */

    Result<DBHistoryResult> history(Keyword dbid);

    // ───────── 恢复层：底层能力由 DBManager 提供，门面在 Databases ─────────
    //
    // <p>三者都<b>不进 1..9 压缩形态序号</b>，也不归共同规则 1/2 约束。
    // 恢复发生在<b>没有内存态、没有 Session、没有所有权账本</b>的窗口，
    // 因此不 shared、不 release、不产生新凭据；由 Databases 静态门面
    // 代理给上层，用户代码与功能插件不直接调用本接口的这些方法。
    //
    // <p><b>三档判定</b>：Ⅰ 加载期自愈（内建于 Databases.createSession 的
    // 加载路径，用户无感）、Ⅱ 带病加载、Ⅲ 强制恢复。只有 Ⅲ 档才走
    // 用户参与的 verify → 指定 head 位置 → recover 这套恢复流程。
    //
    // <p><b>恢复更像 bootstrap</b>：目标是走一个合适的落点、能进入
    // Session 运行时，并不强求把数据恢复到最好。历史链断裂
    // （COMMIT_CHAIN_BROKEN）也有合适落点＝距离 HEAD 最近的完好祖先，
    // 有就先落下去，绝不因此推进强制恢复流程；真正的修复依赖 Session
    // 运行时的语义分割 / merge / 远程拉备份 merge / 历史操作等后续能力。

    /**
     * <b>全图摘要（只读）</b>：逐节点给出 {@link DBNodeStatus} 的
     * {@code isOk()} / {@code getReason()}，覆盖 head / 全部 CHECKPOINT /
     * 全部 COMMIT / blob 引用 / 审计日志 / layout。
     *
     * <p><b>不阻断加载、不改任何文件</b>；{@link DBVerifyReport#getOkAnchors()}
     * 是可作恢复落点的排序全集，<b>不给 suggested anchor</b>——
     * 排序可以，推荐等于自动猜。全量扫描只在显式 verify 时做，
     * 绝不塞进 {@code createSession} 的启动路径。
     */
    Result<DBVerifyReport> verify(Keyword dbid);

    /**
     * <b>指针位置移动 = 把 HEAD 重写到用户指定的 {@code targetPointer}</b>。
     * 只在 Ⅲ 档（没有任何可验证落点）由上层调用；上层先读
     * {@link DBStorageCorruptException#getReason()}、经 {@link #verify} 重查
     * 全量清单，再把「我接受的原因」以 {@code acceptedReasons} 集合传入。
     *
     * <p>只重写 HEAD 指针 + 写一条 HEAD / COMPACT 日志，
     * <b>不动 CHECKPOINT 基线版本、不删 COMMIT 文件</b>；
     * {@code targetPointer} 必须可验证、且从某完好 CHECKPOINT 沿 COMMIT
     * 方向可达；落在损坏点之后、无 CHECKPOINT 溯源、拓扑歧义处一律以
     * {@code Result.failure} 拒绝。
     *
     * <p><b>知情同意 + TOCTOU 防护</b>：实现层重新确认当前实际诊断是
     * {@code acceptedReasons} 的子集，不匹配即拒绝；诊断与恢复之间盘
     * 可能又变了，不靠早退线索做决定。
     * {@link DBCorruptReason#LAYOUT_UNSUPPORTED} 明确拒绝。
     */
    Result<DBRecoverResult> recover(Keyword dbid, DBSnapshotPointer targetPointer,
                                   Set<DBCorruptReason> acceptedReasons);

    /**
     * <b>C 段合并（独立整理动作，不进 1..9 序号）</b>：把 {@code other}
     * 位置那一支的效果折进<b>当前身份</b>。当前身份是本地 DB 的全局状态，
     * 不显式入参；{@code head} 即合并的 base。
     *
     * <p>以拓扑 + sha 求 LCA 与两条段，用 {@link OplogFold#net} 得两条净变换，
     * 按 {@link DBSpec#getEngine()} 在 LCA 值树上的一份划分切分组集合：
     * <b>不相交 ⇒ 可并行合并</b>，落成一次新 COMMIT（单 parent = 当前 HEAD、
     * ops = 另一支净变换、新 sha），当前身份 HEAD 推进到它；
     * <b>相交 ⇒ {@link DBMergeConflictException}</b> 带结构化上下文整体拒绝，
     * 不产半成品权威态。另一支仍作旁支保留、不即时删；不动 CHECKPOINT 基线。
     *
     * <p>不引入 branch 抽象 / 双 parent / per-branch HEAD；「合并了两支」由
     * 一条 {@link DBLog.Kind#COMPACT} 日志承载。新 COMMIT 的凭据走既有
     * {@code shared → finally release} 路径，合并不新增释放点。
     *
     * <p>已是快进（{@code current ∈ ancestors(other)}）以
     * {@link DBMergeFastForwardException} 拒绝——该走 D 段 pull 先拉后移；
     * 前置不可判定（LCA 歧义、链不完整、折叠段内位置无法经 COMPACT 日志
     * 旧→新映射解析、跨 CHECKPOINT）以 {@link DBMergeUnresolvableException}
     * 拒绝。三者都走 {@code Result.failure} 带内交付。
     */
    Result<DBMergeResult> merge(Keyword dbid, DBSnapshotPointer other, DBLogMeta meta);

    // ─────────────────── 协作段：两个新增原子原语 ───────────────────
    //
    // <p>四步设计定稿（工作流 → API → 原语 → 结构）落地：L1 原子动作
    // 由 12 个扩到 14 个，只新增 absorb / land 两个；它们与九个压缩
    // 形态、detachCheckpointOrigin、恢复三动作一样<b>不进 1..9 序号</b>，
    // 也<b>不进 DBSession 必要方法面</b>——协作是装配 / 运维面，Session
    // 运行时不承担。门面组合层（DBCollab）只用原子原语 ∪ DBPeer 三方法。

    /**
     * <b>图补全（信息到达的唯一新增原语）</b>：把 {@link DBBundle} 的缺失
     * 节点并入同一张图。
     *
     * <p><b>写序</b>：quarantine 逐项 {@code verifyShaCrc}（prerequisites
     * 必须本地已存在且 sha 可验证）→ <b>一次性并图</b> → 刷新声明视图；
     * 半包失败则整包丢弃、Ref 与图都不动。遵循「entry + sha 先落、
     * head 最后原子重写」——本方法<b>根本不写 head</b>。
     *
     * <p><b>所有权</b>：节点保留原 id / sha、parent 可能不在 HEAD 链上，
     * 属历史搬运，<b>不 shared、不 release、不产凭据</b>；manager 侧
     * 唯一释放点仍是 {@link #commit}。不动 HEAD、不 merge、不产新
     * COMMIT、不进 1..9 序号。只交付 want 的祖先闭包、不拉旁支，是
     * 「占用有界」的前提。
     */
    Result<DBAbsorbResult> absorb(Keyword dbid, DBBundle bundle);

    /**
     * <b>落地（唯一新增的写侧原语）</b>：在<b>指定 parent</b> 上写一次新
     * 提交，并把当前身份 Ref 指向它。
     *
     * <p>统一三处看似不同的动作：C 段 {@link #merge} 是
     * {@code land(当前 HEAD, 另一支净变换)} 的实例；协作 rebase 落地是
     * {@code land(远程位置, 本地净变换)}；决议落地是
     * {@code land(远程位置, diffState(远程状态, 决议状态))}。单 parent，
     * 不引入双 parent / branch 抽象 / per-branch HEAD。
     *
     * <p><b>与 commit 的根本差异</b>：{@code commit} 要求
     * {@code parent == HEAD}、走 {@code shared → finally release}、产生新
     * id；本方法 parent 可不在 HEAD 链上，ops 属历史搬运 / 决议差，
     * <b>不 shared、不 release</b>。ops 仍以 {@link DatabaseDiff} 表达，
     * 与 commit 同口径——不收裸 {@code List<Oplog>}。
     *
     * <p><b>写序</b>：落点可验证 → 写 entry + sha（新 id）→ head 最后
     * 原子重写 → 一条 {@link DBLog.Kind#COMPACT} 日志接续。旧→新位置
     * 映射由 {@link DBLandResult#getOldToNew()} 承载，<b>不进日志</b>：
     * 日志只审计、不参与定序（A 段核查结论不回潮）。失败走
     * {@code Result.failure} 带内交付，不留半成品权威态。
     */
    Result<DBLandResult> land(Keyword dbid, DBSnapshotPointer parent,
                              DatabaseDiff diff, DBLogMeta meta);

    /**
     * <b>一键清理（创建后运维的底层能力）</b>：带默认实现，故不属于
     * 21 个抽象契约方法；{@link DBSession#purgeCorrupt()} 代理到此。
     *
     * <p>删所有损坏节点（完好子节点优先重连到最近完好祖先），再以全部
     * 完好 CHECKPOINT 为起点重算可达性，删掉清理后无 CHECKPOINT 溯源的
     * 不可达 COMMIT。<b>悬空 blob 只报告不删</b>：内容寻址可能被多份基线
     * 共享，与身份去重 / 所有权口径冲突。
     *
     * <p>不动内存态、不动所有权账本、不触发 CAS、不触发 autoPrune；
     * 写一条 COMPACT 日志接续，不补写伪造历史日志。
     */
    default Result<DBPurgeResult> purgeCorrupt(Keyword dbid) {
        return Result.failure(
                new UnsupportedOperationException("DBManager 未实现 purgeCorrupt"));
    }
}
