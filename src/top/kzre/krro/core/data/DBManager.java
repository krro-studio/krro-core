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
