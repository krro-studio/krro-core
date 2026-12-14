package top.kzre.krro.core.data;

import clojure.lang.Keyword;

/**
 * 数据库操作 Session：一次 {@link Databases#createSession(Keyword)} 一个实例，
 * 状态比 git 简化很多：整体按一个 diff 管理、粒度较粗，默认实现没有语义
 * 感知，只有结构 diff 的能力。
 *
 * <p><b>没有 branch 抽象</b>：本系统<b>不存在 git 那种为不同 branch 维护不同
 * HEAD 指针</b>的模型。所谓「分支」只是 AOF 记录里 {@code parentIdx} 逼出来的
 * 树形历史，不是 git 的分支概念；HEAD 只有一个，定位到某个节点叫
 * <b>节点跳转（jump）</b>，不叫 checkout。因此也不存在「在任意基点提交」：
 * 见 {@link #commit(DBSnapshotPointer, DataItem, DBLogMeta)}。
 *
 * <p><b>两层</b>：{@link DBManager} 提供 AOF 的树形历史追踪能力（底层支持）；
 * 本接口在内存上对数据形成追踪，并异步刷盘到 DBManager。**用户对
 * DBManager 不感知**，也不感知刷盘：接口上没有任何 pending / error / await
 * 之类暴露异步状态的方法，一致性保证的责任留在 Session 内部——每次需要
 * 权威语义的操作开工前由 Session 自行排空并消费此前的刷盘结果，失败以
 * 对应结果类的 {@code error} 带内返回，用户只看 {@code isSuccess()}。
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
 * <p><b>可配置化</b>：实例是固定实现，不需要工厂策略化或依赖注入。四个
 * 开关直接提到本接口上，语义作用于<b>共享的 {@link DBFlyweight}</b>——任一
 * 实例 set，同 id 全部实例 get 到同一份值，配置随 Flyweight 生灭，不落盘、
 * 不跨进程、不进 SPI。默认值见各 setter 的说明。
 *
 * <p>结果一律用顶层唯一定义、{@code DB} 前缀的专属类，无泛型、不返回裸
 * 数据；失败与失效不向外抛异常。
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
     * 是否自动清理历史。开启后 DBManager 的 diff 会被清理到
     * {@link #getMaxDiffCacheSize()} 附近，<b>不保证严格一致，仅仅保证大概
     * 差不多</b>；只处理 HEAD 所在 CHECKPOINT 下属的 COMMIT，不管其他
     * CHECKPOINT 的 COMMIT。默认 true。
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

    /**
     * 建立 Checkpoint 时是否自动清理掉和上一个 Checkpoint 间的 COMMIT
     * （磁盘），内存还是保留。
     *
     * <p>清理范围是<b>旧 CHECKPOINT 到新 CHECKPOINT 中间的所有 COMMIT，
     * 包括从旧 CHECKPOINT 上发散出去的其他分支</b>，即基元 1 的
     * {@code discardCheckpointCommits} 语义（基元 9：保留旧 CHECKPOINT
     * 节点、清掉它派生的全部 COMMIT 与旁支）。此时 HEAD 已由
     * {@link #checkpoint} 移到新 CHECKPOINT，旧 CHECKPOINT 不再受
     * 共同规则 1 保护，故不冲突。
     *
     * <p>内存里仍可能持有指向已回收节点的 diff：这类 diff 只在本
     * Flyweight 生命周期内可用于 {@link #jump} 的持有-diff 路由，
     * 不保证还能从 DBManager 重新解析。默认 false（破坏性磁盘回收默认关）。
     */
    void setClearCommitOnCheckpoint(boolean clearCommitOnCheckpoint);
    boolean isClearCommitOnCheckpoint();

    // ─────────────────────── 操作 ───────────────────────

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
    DBUpdateResult commit(DataItem next);

    /**
     * 提交：<b>{@code base} 是乐观锁读点，不是任意基点，也不是分支起点</b>。
     * 它必须等于调用方从 {@link #state()} 读到的当前 HEAD 指针；不一致即
     * 以 {@link DBOptimisticLockException} 失败（不静默另开分支）。
     *
     * <p>git 的正常 API 并不支持任意基点提交：{@code git commit} 永远以当前
     * HEAD 为父；只有 plumbing 层的 {@code git commit-tree} 能指定父对象，
     * 但那是造对象、不是「在某分支的任意基点提交」。本系统同理——AOF 的分支
     * 是父指针逼出来的，没有 branch 抽象，所以这里只接受当前 HEAD 作为读点。
     *
     * <p>{@code meta} 是审计元信息参数类（message / email / username），
     * 由 Session 原样转交 {@link DBManager#commit}；DBManager 据此按
     * {@link DBLog} V1 规格生成 COMMIT 审计记录并在成功结果中返回。
     */
    DBUpdateResult commit(DBSnapshotPointer base, DataItem next, DBLogMeta meta);

    /**
     * <b>节点跳转（jump）</b>：把当前位置移到 {@code target} 指向的节点，
     * 返回跳转后的 HEAD。优先用手里持有的 diff 双向 apply；没有则向
     * DBManager 查 from → to 的 {@link DBDiffSequence}；按 {@link DBStats}
     * 判定若从 Checkpoint 同步查更合适，就显式查权威态。
     *
     * <p>不是 git 的 checkout：没有 branch、没有 per-branch HEAD，
     * 也没有工作树切换语义，只是 AOF 树林里的节点定位。
     */
    DBJumpResult jump(DBSnapshotPointer target);

    /**
     * 方便 API：HEAD <b>后退 1 步</b>。目标节点由 {@link #log()} 的历史树林
     * 按 {@code parent} 推导，定位后交给 {@link #jump}，因此手里已持有对应
     * 双向 diff 时不再读盘。已在根（无父节点）时以 {@link DBJumpResult} 的
     * {@code error} 返回，不静默停在原地。
     */
    DBJumpResult undo();

    /**
     * 方便 API：HEAD <b>前进一步，沿着最近产生的 diff 链路</b>。目标取当前
     * 节点在历史树林里<b>最后产生</b>的那个子节点，定位后交给
     * {@link #jump}；没有子节点时以 {@link DBJumpResult} 的 {@code error}
     * 返回。
     *
     * <p>分支是 AOF 的 parent 关系逼出来的，不是 git 的 branch：这里只沿
     * 最近产生的那条子链前进一步，没有 branch 选择、没有 per-branch HEAD。
     */
    DBJumpResult redo();

    /**
     * <b>基线归档</b>：不接 root，root 由 DBManager 从权威链自己算。
     *
     * <p><b>只允许带审计元信息的重载</b>：Checkpoint 是可定位的版本，没有
     * message 的归档在工程上非常糟糕（与 git 一致，版本要能辨识）。因此
     * {@code meta} 必须是由 {@link DBLogMeta#checkpoint} 构造的、带非空
     * message 的参数类——<b>message 必须</b>，与 git 的版本 message 约定
     * 一致；不满足时以 {@link DBCheckpointResult} 的
     * {@code error} 返回，不抛异常、不执行归档。COMMIT 不强制 message。
     */
    DBCheckpointResult checkpoint(DBLogMeta meta);

    /** 整个状态历史查询：Checkpoint/Commit/DataDiff 树林。 */
    DBHistoryResult log();

    /** 释放本实例对 Flyweight 的占用，幂等；内部排空刷盘队列，不向外抛异常。 */
    @Override void close();
}
