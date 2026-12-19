package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import java.util.List;

/**
 * 数据库操作 Session：一次 {@link Databases#createSession(clojure.lang.Keyword)} 一个实例，
 * 状态比 git 简化很多：整体按一个 diff 管理、粒度较粗，默认实现没有语义
 * 感知，只有结构 diff 的能力。
 *
 * <p><b>没有 branch 抽象</b>：本系统<b>不存在 git 那种为不同 branch 维护不同
 * HEAD 指针</b>的模型。所谓「分支」只是 提交记录里 {@code parentIdx} 逼出来的
 * 树形历史，不是 git 的分支概念；HEAD 只有一个，定位到某个节点叫
 * <b>节点跳转（jump）</b>，不叫 checkout。因此也不存在「在任意基点提交」：
 * 见 {@link #commit(DBSnapshotPointer, DataItem, DBLogMeta)}。
 *
 * <p><b>两层</b>：{@link DBManager} 提供 提交历史的树形追踪能力（底层支持）；
 * 本接口在内存上对数据形成追踪，并异步刷盘到 DBManager。**用户对
 * DBManager 不感知**，也不感知刷盘：接口上没有任何 pending / error / await
 * 之类暴露异步状态的方法，一致性保证的责任留在 Session 内部——每次需要
 * 权威语义的操作开工前由 Session 自行排空并消费此前的刷盘结果，失败以
 * {@code Result.failure(...)} 的异常带内返回，用户只看 {@code isSuccess()}。
 *
 * <p><b>创建即加载</b>：DBManager 的「查询当前权威状态」承诺内部已从
 * Checkpoint 应用所有 Commit、直接交付 {@link DataItem}；Flyweight 在进入
 * 注册表前同步取回它作为初始内存态。Session 上不存在 {@code load()}，
 * 也不对外暴露 tip / HEAD 的移动细节。
 *
 * <p><b>不是每 DB 单实例</b>：同 id 的多个实例经 {@link DBFlyweight} 共享
 * 一份内存态与刷盘连接，无实例存在即释放，不永久占据内存。
 *
 * <p><b>定位全走显式指针</b>：{@link DBSnapshotPointer} 由
 * {@link CheckpointId} + {@link CommitId} + 可空 sha 组成。sha 为空表示
 * 不可靠的内存指针（异步刷盘尚未给 SHA）；有 sha 才是可靠的存储分发指针。
 * 裸 long 位置编码已废除。
 *
 * <p><b>内存态只管当前状态与 DataDiff 的双向 apply</b>。无法通过 diff
 * 到达的状态，显式从 DBManager 同步查权威态；手里没持有的 diff，从
 * DBManager 查迁移序列；走哪条路由 {@link DBStats} 决策。
 *
 * <p><b>不做物化缓存</b>：{@link IProxy#materialize()} 的缓存由用户在求值
 * 过程中自行管理（缓存的生命周期归 UI 组件 / 订阅 / 帧），本层只提供
 * <b>失效判据</b> {@link #pathChanged}。判据零物化、只读结构元数据，
 * 其结论另由 {@link DBPathVerdictCache} 独立缓存——那个缓存只存短路径与
 * 三态结论，与重量级 DataDiff 缓存不连通、不共享上限。
 *
 * <p><b>可配置化</b>：实例是固定实现，不需要工厂策略化或依赖注入。四个
 * 开关直接提到本接口上，语义作用于<b>共享的 {@link DBFlyweight}</b>——任一
 * 实例 set，同 id 全部实例 get 到同一份值，配置随 Flyweight 生灭，不落盘、
 * 不跨进程、不进 SPI。默认值见各 setter 的说明。
 *
 * <p><b>全权代理：必要方法在本接口重新暴露，不给存储层句柄</b>：
 * {@code Databases.get()} 包内可见、用户拿不到 {@link DBManager} 实例，
 * 接口上也没有 {@code getManager()}。{@link DBManager} 的 18 方法里只有
 * <b>不返回资源</b>的动作类方法被收回本接口（去掉 {@code dbid}，Session
 * 自带 id）：{@code define}、{@link #moveHead} 与九个压缩形态；它们都是
 * 会改动存储层历史或装配前提的动作，必须经 Session 才能知道
 * <b>什么时候得刷新数据</b>——成功后按结果里的 HEAD 走 {@link #jump} 的
 * 路由（手里持有的 diff 双向 apply / steps 查迁移序列 / 从 CHECKPOINT
 * 同步重建），由 {@link #pathChanged} 之外的内部统计选 steps 还是 checkpoint。
 *
 * <p><b>返回资源的方法不回到用户手里</b>：{@code spec} / {@code state} /
 * {@code diff} / {@code pathStats} / {@code history} 的结果里携带
 * {@link DBSpec} 定义、{@link DataItem} 权威态、{@link DBDiffSequence}
 * 迁移序列、{@link DBStats} 决策统计、{@link DBHistoryForest} 树林这类
 * 数据资源与内部决策数据，只由 Session 内部与装配层使用（创建即加载、
 * {@link #jump} 三路由、{@link #undo} / {@link #redo} 定位、{@link #getSpec}）；
 * {@code commit} / {@code checkpoint} 由本接口的语义 API 接管。用户接触
 * 数据的入口只有 {@link #state()} 的内存态、{@link #log()} 的历史树林与
 * {@link #pathChanged} 的失效判据。
 *
 * <p>结果一律用顶层唯一定义、{@code DB} 前缀的专属类，无泛型、不返回裸
 * 数据；失败与失效不向外抛异常。<b>唯一例外是 {@link #pathChanged}</b>：
 * 只读失效判据直接返回 {@link DBPathStatus} 枚举，失败一律 UNKNOWN，
 * 不需要结果类包装。
 */
public interface DBSession extends AutoCloseable {

    // ─────────────────────── 可配置化（作用于共享 Flyweight） ───────────────────────

    /**
     * 最大 diff 缓存个数。0 = 不缓存，{@link #jump} 全部走 DBManager 查询。
     * 同时是自动清理磁盘历史的<b>近似目标</b>：实际大小不做契约，内部可
     * 灵活调整。默认 100。
     */
    void setMaxDiffCacheSize(int maxDiffCacheSize);
    int getMaxDiffCacheSize();

    /**
     * <b>是否自动清理历史，默认 true</b>。与「线性历史」
     * ({@link #setCacheLinearDiff}，默认 true) 一起构成默认配置：
     * <b>线性历史 + 自动清理</b>，<b>只做提交合并（基元 7）</b>，
     * 占用维持在合理范围，<b>磁盘空间不会无限增长</b>。
     *
     * <p><b>基线版本不动</b>：CHECKPOINT 是用户显式打的标签，任何情况下
     * 都不得由自动策略移动；前移基线只由用户手动调 {@link #moveCheckpoint}。
     * 折叠实施后中间 COMMIT 的 ops 已被路径覆盖消去与类型实例折叠压下来，
     * CHECKPOINT 前进与否带来的额外开销收益已经不大——为那点收益偷偷改
     * 用户打过的标签，违背最小惊讶原则。
     *
     * <p><b>触发与合并</b>：当前 HEAD 所在 CHECKPOINT 的 original COMMIT
     * 失效时（中间 COMMIT 被融并、原指针不再可观测），其下的中间 COMMIT
     * 由基元 7 <b>逐渐自动合并</b>，最终压到只剩 HEAD；<b>CHECKPOINT 基线
     * 文件、id、origin 与 HEAD 溯源链一律不动</b>，不调用基元 8。
     *
     * <p><b>停止条件</b>：CHECKPOINT 存在分支时<b>无法自动前进</b>（前移会
     * 把旁支切走），与共同规则 1 保护 HEAD 所在 CHECKPOINT 及其所有子分支
     * 一致；只处理 HEAD 所在 CHECKPOINT 下属的 COMMIT，不管其他
     * CHECKPOINT 的 COMMIT。
     *
     * <p><b>默认组合的保证</b>：历史保持线性（无分叉）且本开关开启时，
     * 提交合并总能推进，占用总是在合理范围。清理以
     * {@link #getMaxDiffCacheSize()} 为<b>近似目标</b>，<b>不保证严格一致，
     * 仅仅保证大概差不多</b>；阈值与触发时机是内部启发式，不是契约。
     */
    void setAutoPrune(boolean autoPrune);
    boolean isAutoPrune();

    /**
     * 是否只缓存线性历史的 diff。开启时只缓存本 Flyweight 自己产生的、
     * HEAD 链上的双向 diff；从 DBManager 查回的 diff 序列不进缓存
     * （不做拓扑查询、不引入额外 IO）。默认 true。
     */
    void setCacheLinearDiff(boolean linearHistory);
    boolean isCacheLinearDiff();

    // ─────────────────────── 操作 ───────────────────────

    /**
     * 本 Session 的 {@link DBSpec} 定义（含 per-DB 类型集）。<b>只给定义
     * 元数据，不给存储层句柄</b>：运行时权威在本 Session 的共享内存态，
     * {@link DBManager} 只在装配期被取用，用户与功能插件一律经 Session
     * 操作。需要类型集做顶层包装时从这里取，不必绕去门面查存储层。
     */
    DBSpec getSpec();

    /** 当前全局唯一的 HEAD 指针；无 sha 时表示内存态指针。 */
    DBSnapshotPointer head();

    /** 当前内存态：current + 显式指针 + 手中持有的双向 diff。 */
    DBMemoryState state();

    /**
     * 提交：以当前 HEAD 为基点，交出目标状态 {@code next}。
     * 等价于 {@code commit(state().getPointer(), next, DBLogMeta.empty())}。
     * Session 内部求结构 diff → 生成 ops → 以该指针为 CAS 期望推进内存态 →
     * 异步刷盘到 DBManager；刷盘拿到 SHA 后由 Session 内部把指针升级为
     * 可靠指针，用户不感知。
     */
    Result<DBUpdateResult> commit(DataItem next);

    /**
     * 提交：<b>{@code base} 是乐观锁读点，不是任意基点，也不是分支起点</b>。
     * 它必须等于调用方从 {@link #state()} 读到的当前 HEAD 指针；不一致即
     * 以 {@link DBOptimisticLockException} 失败（不静默另开分支）。
     *
     * <p>git 的正常 API 并不支持任意基点提交：{@code git commit} 永远以当前
     * HEAD 为父；只有 plumbing 层的 {@code git commit-tree} 能指定父对象，
     * 但那是造对象、不是「在某分支的任意基点提交」。本系统同理——提交记录 的分支
     * 是父指针逼出来的，没有 branch 抽象，所以这里只接受当前 HEAD 作为读点。
     *
     * <p><b>无变化不提交</b>：Session 内求出的 ops 为空即数据没变化，返回
     * {@link DBUpdateResult#noChange()} —— {@code isSuccess()==false} 但
     * {@code error} 为 null，是「失败，但不是异常」；不产生 Commit、不写
     * 审计记录、不触发刷盘、不推进 HEAD 与内存态。这与乐观锁冲突、刷盘
     * 故障等真正的异常失败由 {@code error} 区分开。
     *
     * <p>{@code meta} 是审计元信息参数类（message / email / username），
     * 由 Session 原样转交 {@link DBManager#commit}；DBManager 据此按
     * 生成 COMMIT 审计值并在成功结果中返回；编码标准由 DBManager 的布局版本决定。
     */
    Result<DBUpdateResult> commit(DBSnapshotPointer base, DataItem next, DBLogMeta meta);

    /**
     * <b>节点跳转（jump）</b>：把当前位置移到 {@code target} 指向的节点，
     * 返回跳转后的 HEAD。优先用手里持有的 diff 双向 apply；没有则向
     * DBManager 查 from → to 的 {@link DBDiffSequence}；按 {@link DBStats}
     * 判定若从 Checkpoint 同步查更合适，就显式查权威态。
     *
     * <p>不是 git 的 checkout：没有 branch、没有 per-branch HEAD，
     * 也没有工作树切换语义，只是 提交树林里的节点定位。
     */
    Result<DBJumpResult> jump(DBSnapshotPointer target);

    /**
     * 方便 API：HEAD <b>后退 1 步</b>。目标节点由 {@link #log()} 的历史树林
     * 按 {@code parent} 推导，定位后交给 {@link #jump}，因此手里已持有对应
     * 双向 diff 时不再读盘。已在根（无父节点）时以 {@link DBJumpResult} 的
     * {@code error} 返回，不静默停在原地。
     */
    Result<DBJumpResult> undo();

    /**
     * 方便 API：HEAD <b>前进一步，沿着最近产生的 diff 链路</b>。目标取当前
     * 节点在历史树林里<b>最后产生</b>的那个子节点，定位后交给
     * {@link #jump}；没有子节点时以 {@code Result.failure(...)} 携带异常返回。
     *
     * <p>分支是 提交记录的 parent 关系逼出来的，不是 git 的 branch：这里只沿
     * 最近产生的那条子链前进一步，没有 branch 选择、没有 per-branch HEAD。
     */
    Result<DBJumpResult> redo();

    /**
     * <b>基线归档</b>：不接 root，root 由 DBManager 从权威链自己算。
     *
     * <p><b>只允许带审计元信息的重载</b>：Checkpoint 是可定位的版本，没有
     * message 的归档在工程上非常糟糕（与 git 一致，版本要能辨识）。因此
     * {@code meta} 必须是由 {@link DBLogMeta#checkpoint} 构造的、带非空
     * message 的参数类——<b>message 必须</b>，与 git 的版本 message 约定
     * 一致；不满足时以 {@code Result.failure(...)} 携带异常返回，不抛异常、
     * 不执行归档。COMMIT 不强制 message。
     */
    Result<DBCheckpointResult> checkpoint(DBLogMeta meta);

    /** 整个审计历史查询：Checkpoint / Commit 拓扑树林，不含 DataDiff 业务对象。 */
    Result<DBHistoryResult> log();

    /**
     * <b>物化缓存的失效判据</b>：给定 {@code path} 与观测点
     * {@code observedAt}，回答「从观测点到当前 {@link #head()} 的这段迁移
     * 是否触及该路径」，<b>直接返回 {@link DBPathStatus} 三态</b>：
     * 不套结果类、不附带步数或别的数据。
     *
     * <p><b>只判结构、零物化、<u>零 IO</u></b>：不调
     * {@link IProxy#materialize()}、不读 blob、不碰 {@code IDataType}、
     * <b>不查 {@link DBManager}</b>。判据从 {@link DBPathVerdictCache} 的
     * 内存窗口直接算出——窗口记「最近改变路径」，每次 update 一次 put
     * 即 O(1) 增量维护；能记忆的就判定，记忆不到的返回 UNKNOWN，
     * 不退化成查盘。用户据此决定复用还是重新物化，并把观测点更新为
     * 当前 HEAD。{@link DBPathStatus#UNCHANGED} 保证一定没触及，
     * {@link DBPathStatus#CHANGED} 允许 {@code A → B → A} 的 false positive；
     * {@link DBPathStatus#UNKNOWN} 是能力边界（观测点不可靠、跨 CHECKPOINT、
     * 路径元数据不可用），必须按 CHANGED 处理，不是 {@code error}。
     *
     * <p><b>path 相交规则</b>：与 op 路径双向前缀相交——路径本身、其子树
     * 内发生变换、或其祖先被整体替换/删除，都算触及；兄弟分支不算。元素
     * 整数归一 long、浮点归一 double，与封闭标量 tag 一致。kind 不豁免：
     * {@code :diff} 同样可能改变叶子值。
     *
     * <p><b>失败一律 {@link DBPathStatus#UNKNOWN}</b>：刷盘失败、参数非法、
     * DBManager 查询失败、路径元数据不可用、乃至内部异常，都不抛异常、
     * 不返回 error，统一由 UNKNOWN 承担——最坏结果只是重新求值一次，
     * 不会有正确性问题，因此不需要结果类包装。UNKNOWN 必须按 CHANGED
     * 处理，禁止静默降级成 UNCHANGED。
     *
     * <p>结论在 {@link DBPathVerdictCache} 里 memoize：key 含观测点与 HEAD 的
     * <b>节点位置</b>（sha 不参与），HEAD 一换自然换 key，无需失效协议；
     * UNKNOWN 不缓存。窗口与结论缓存都<b>不与
     * {@link #getMaxDiffCacheSize()} 联动</b>。
     */
    DBPathStatus pathChanged(List<Object> path, DBSnapshotPointer observedAt);

    // ─────────────── DBManager 的必要方法（去掉 dbid，全权代理） ───────────────

    /**
     * 登记一份 {@link DBSpec}（id 取自 {@code spec.id}）。<b>纯内存登记、
     * 不触发 IO、不改 HEAD、不改历史</b>，是唯一允许在 Session 之外也存在的
     * 装配动作（见 {@link Databases#define(DBSpec)}）——它是 {@code createSession}
     * 的前置条件，用户必须能定义第一个 DBSpec。从已有 Session 调用同样转发，
     * 不构成绕过：它不碰权威链，故没有一致性风险。
     */
    Result<DBDefineResult> define(DBSpec spec);

    /**
     * 移动 HEAD 指针到 {@code target}。<b>必须经 Session 代理</b>：成功后
     * Session 按 {@link #jump} 的完整路由刷新内存态，避免用户直接改
     * 存储层的头指针造成内存态与存储层分叉。
     */
    Result<DBHeadResult> moveHead(DBSnapshotPointer target);

    /**
     * 九个压缩形态的代理，签名即语义、共用 {@link DBCompactResult}。
     * 遍历 4 / 6 会改变 HEAD，成功后 Session 据结果的 {@code getHead()}
     * 走 {@link #jump} 刷新；其余形态不改 HEAD 链内容，只转发不刷新
     * （持有 diff 指向被回收节点时由 {@link #jump} 的路由 3 兜底）。
     */
    Result<DBCompactResult> discardCheckpointSubtree(DBSnapshotPointer checkpoint);
    Result<DBCompactResult> linearizeHistory();
    Result<DBCompactResult> foldHistory();
    Result<DBCompactResult> discardBeforeHead();
    Result<DBCompactResult> discardBeforeHeadCheckpoint();
    Result<DBCompactResult> rebuildHeadCheckpoint();
    Result<DBCompactResult> mergeCommits(DBSnapshotPointer from, DBSnapshotPointer to);
    Result<DBCompactResult> moveCheckpoint(DBSnapshotPointer checkpoint, long offset);
    Result<DBCompactResult> discardCheckpointCommits(DBSnapshotPointer checkpoint);

    /**
     * <b>手动切断某个 CHECKPOINT 与 origin 的关联</b>（代理
     * {@link DBManager#detachCheckpointOrigin}）。清空溯源边后，该 CHECKPOINT
     * 成为根：<b>无法通过它往前回退到更早基线，跨 CHECKPOINT 的 undo 从
     * 这里断掉</b>；换来的是 {@link #setAutoPrune} 契约里「original COMMIT
     * 失效 → 中间 COMMIT 逐渐自动合并」被触发（基线版本仍不动），从它
     * 衍生的 CHECKPOINT 仍能自动清理。不改 HEAD、不删节点，成功时按结果的
     * {@code getHead()} 刷新
     * （head 不变即空操作）。<b>不在共同规则 1 / 2 的保护范围内</b>：落在
     * HEAD 所在 CHECKPOINT 同样合法，HEAD 依旧可从该基线恢复。这是用户主动
     * 的破坏性整理，不是配置项。
     */
    Result<DBCompactResult> detachCheckpointOrigin(DBSnapshotPointer checkpoint);

    /**
     * <b>一键清理所有损坏节点，以及损坏节点清理后的不可达 COMMIT</b>。
     * 创建后运维动作：Ⅲ 档连 Session 都创建不出来时不可用，必须先走
     * 强制恢复流程再 {@code createSession}。
     *
     * <p>先删损坏节点（完好子节点优先重连到最近完好祖先），再重算
     * 「有 CHECKPOINT 溯源」可达性、删净连带不可达 COMMIT；悬空 blob
     * 只报告不删。<b>不动内存态、不动所有权账本、不触发 CAS /
     * autoPrune</b>，被删节点从未进入当前账本，故不 shared、不 release。
     * 显式一键，恢复路径绝不自动删文件。
     */
    Result<DBPurgeResult> purgeCorrupt();

    /**
     * <b>C 段合并</b>：把 {@code other} 位置那一支的效果折进当前身份，
     * 代理到 {@link DBManager#merge}。当前身份由本 Session 的 DB 全局状态
     * 给出，不显式入参。
     *
     * <p>不相交语义块可并行合并，落成一次新 COMMIT 并推进 HEAD；相交则
     * {@code Result.failure(DBMergeConflictException)} 带上相撞组与两条净
     * 变换的上下文，整体拒绝、不产半成品。成功结果按 {@code getNewCommit()}
     * 刷新内存态（与 {@code moveHead} 同构），失败不刷新。
     */
    Result<DBMergeResult> merge(DBSnapshotPointer other, DBLogMeta meta);

    /** 释放本实例对 Flyweight 的占用，幂等；内部排空刷盘队列，不向外抛异常。 */
    @Override void close();
}
