package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import clojure.lang.Keyword;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link DBSession} 的 core 默认实现：一个实例一个句柄，内存态全在共享的
 * {@link DBFlyweight} 上。
 *
 * <p><b>线程与一致性责任已搬到 DBManager</b>：异步消费队列、失败状态、
 * 排空与带内消费全部在 {@link DBManager} 实现内部；本类只做<b>同步</b>的
 * 方法调用，不再有 {@code drain()} / {@code syncSubmit}，接口上也不存在
 * 任何暴露异步状态的方法。内存态可以领先磁盘，但用户永远不需要查询或
 * 等待它。
 *
 * <p>唯一留在 Session 的是<b>一次带内消费槽</b>：上次履约失败由下一次
 * {@code commit} 开工前取出并作为该次结果返回，不暴露、不等待、不回滚
 * 已领先的内存态；详见 {@link #pendingSyncFailure}。
 *
 * <p><b>手上没有的 diff 找 DBManager 查</b>：{@code jump} 先试内存态
 * 持有的双向 {@link DataDiff}，没有则取 {@link DBDiffSequence}，并按
 * {@link DBStats} 判定是否改为显式查询权威态。
 *
 * <p><b>存储层句柄不出本包</b>：{@link DBManager} 只由
 * 私有的 {@code manager()} 取用，{@link DBSession} 接口上没有
 * {@code getManager()}、也没有装饰代理；必要方法直接在本类实现，
 * 返回资源的方法只供本类内部路由使用。
 *
 * <p><b>所有权交接在本类的同步线性化点</b>：{@code IDataOwnship.shared()}
 * 只在把 diff 交给 {@link DBManager} 保存磁盘时发生一次，manager 异步消费
 * 完归还它那份，session 在 diff 中丢弃旧值时归还自己那份；所有 gap 里
 * 交接都是同步的。计数归零由数据项自己释放非托管资源，本类不判断可达性。
 *
 * <p>变换的求取与应用一律经 {@link Databases} 两个公开 create 方法拿到
 * {@link DataItemDiff}（Clojure 作为 {@link IDiff} 实现者供能），本类只调
 * {@code apply} / {@code inverse} / {@code isEmpty}，不解释 ops、不碰裸
 * {@code List<Oplog>}、不认识 Clojure 类。
 *
 * <p><b>可配置化，不策略化</b>：四对 getter/setter 直接委托共享的
 * {@link DBFlyweight}；缓存上限、自动清理、线性缓存、checkpoint 时清理
 * 磁盘 COMMIT 都按配置走，实现固定，不引入工厂或依赖注入。
 */
final class DBSessionImpl implements DBSession {

    private final DBFlyweight flyweight;
    private final AtomicBoolean closed = new AtomicBoolean();
    /**
     * 上一次存储层履约失败：由下一次 {@code commit} 开工前<b>带内消费一次</b>。
     * 不是异步状态查询，用户永远看不到它；消费时直接作为那次 commit 的
     * {@code Result.failure} 返回，且不推进内存态——这样「内存态领先权威盘」
     * 只发生在失败的那一次，下一次操作不会在用户不知情的情况下继续领先。
     */
    private final AtomicReference<Throwable> pendingSyncFailure = new AtomicReference<>();
    private volatile Databases.SessionRef ref;

    DBSessionImpl(DBFlyweight flyweight) { this.flyweight = flyweight; }

    void attach(Databases.SessionRef ref) { this.ref = ref; }

    /** 内部路由用的 dbid（不属于 {@link DBSession} 对外契约）。 */
    Keyword getId() { return flyweight.getId(); }
    /**
     * 定义元数据随共享 Flyweight 走，不向外暴露 DBManager 句柄。
     * 不标 {@code @Override}：接口声明与实现同批交付，避免接口文件未同步
     * 时编译期把它当成不存在的超类型方法（方法本身照常实现契约）。
     */
    public DBSpec getSpec() { return flyweight.getSpec(); }

    @Override public DBSnapshotPointer head() { return flyweight.state().getPointer(); }
    @Override public DBMemoryState state() { return flyweight.state(); }

    // ─────────── 配置委托：作用在共享 Flyweight，同 id 全部实例一致 ───────────
    @Override public void setMaxDiffCacheSize(int n) { flyweight.setMaxDiffCacheSize(n); }
    @Override public int getMaxDiffCacheSize() { return flyweight.getMaxDiffCacheSize(); }
    @Override public void setAutoPrune(boolean b) { flyweight.setAutoPrune(b); }
    @Override public boolean isAutoPrune() { return flyweight.isAutoPrune(); }
    @Override public void setCacheLinearDiff(boolean b) { flyweight.setCacheLinearDiff(b); }
    @Override public boolean isCacheLinearDiff() { return flyweight.isCacheLinearDiff(); }
    /** 幂等：已释放的 Flyweight 不能再入队排空任务，重复 close 直接返回。 */
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        // 排空与队列生命周期归 DBManager，Session 关闭不碰线程
        Databases.SessionRef r = ref;
        if (r != null) r.dispose();
    }

    /**
     * 节点位置相等：{@code checkpoint} + {@code commit}（可 null）一致即同一
     * 状态，<b>sha 不参与</b>。sha 是安全保证而非位置，异步刷盘把内存指针
     * 升级成可靠指针时不应让 {@link DBUpdateResult#getPointer()} 立刻过期、
     * 也不应造成误报乐观锁冲突。
     */
    private boolean samePosition(DBSnapshotPointer a, DBSnapshotPointer b) {
        return a != null && b != null
                && a.getCheckpoint().equals(b.getCheckpoint())
                && java.util.Objects.equals(a.getCommit(), b.getCommit());
    }

    private DBOptimisticLockException conflict(DBSnapshotPointer expected) {
        return new DBOptimisticLockException(expected, flyweight.state().getPointer());
    }

    /** 把一个 DataItemDiff 包成可双向 apply 的 DataDiff（java8 lambda，不新增类）。 */
    private DataDiff<DataItem> asDiff(DataItemDiff d, boolean forwardIsApply) {
        DataItemDiff fwd = forwardIsApply ? d : d.inverse();
        DataItemDiff bwd = forwardIsApply ? d.inverse() : d;
        // 复合 diff 携带 ops 里两类凭据：缓存淘汰时一次归还，不按出现次数重复
        return DataDiff.create(fwd::apply, bwd::apply,
                DataOwnship.credentialsOf(fwd.getOps()));
    }

    /**
     * 手中持有的双向 diff 缓存按配置封顶：以现有 transitions 为底，叠加本次
     * 新增项，超出 {@link DBSession#getMaxDiffCacheSize()} 时按插入顺序
     * 淘汰最老项。0 表示不缓存（每次都向 DBManager 查）。
     */
    private Map<DBSnapshotPointer, DataDiff<DataItem>> bounded(
            DBMemoryState cur, Map<DBSnapshotPointer, DataDiff<DataItem>> additions) {
        int max = flyweight.getMaxDiffCacheSize();
        if (max <= 0) return Collections.emptyMap();
        LinkedHashMap<DBSnapshotPointer, DataDiff<DataItem>> m =
                new LinkedHashMap<>(cur.getTransitions());
        m.putAll(additions);
        while (m.size() > max) {
            Iterator<DBSnapshotPointer> it = m.keySet().iterator();
            it.next();
            it.remove();
        }
        return m;
    }

    /**
     * 自动清理：把 DBManager 的 diff 清理到 {@code maxDiffCacheSize} 附近，
     * 但<b>不保证严格一致，仅仅保证大概差不多</b>——阈值与触发时机是内部
     * 启发式，实际大小不做契约、内部可灵活调整。
     *
     * <p>只用基元 7 {@code mergeCommits} 融并本 Flyweight 自己产生的连续
     * COMMIT 段（天然都在 HEAD 所在 CHECKPOINT 下属链上），不动拓扑、不改
     * HEAD、不碰其他 CHECKPOINT 的 COMMIT；会改头指针的遍历 4 / 6 与
     * 会砍旁支的遍历 2 / 3 都不进自动策略。
     *
     * <p>融并掉的中间指针失效，缓存里指向它们的 diff 由
     * {@link DBFlyweight#invalidateTransitions} 一并淘汰，避免与
     * {@code cacheLinearDiff} 在缓存内容上互相打架。
     */
    private void maybeAutoPrune(DBSnapshotPointer newPointer) {
        if (!flyweight.isAutoPrune()) return;
        int size = flyweight.getMaxDiffCacheSize();
        int threshold = size < 1 ? 1 : size;      // 近似目标，非契约
        if (flyweight.pruneFrom() == null) flyweight.setPruneFrom(newPointer);
        if (flyweight.noteCommitForPrune() < threshold) return;
        final DBSnapshotPointer from = flyweight.pruneFrom();
        flyweight.resetPruneWindow(newPointer);
        if (from == null || from.equals(newPointer)) return;
        // 同步调用：manager 是消费终端，内部自管异步队列
        Result<DBCompactResult> r = manager().mergeCommits(getId(), from, newPointer);
        if (r.isSuccess()) flyweight.invalidateTransitions(from, newPointer);
        // 自动清理是近似策略，失败不阻塞提交；由 manager 侧结果类表达
    }

    /**
     * CAS 前算出新内存态的所有权账本。只走 ops 边界与 transitions 缓存，
     * 绝不递归值树；两类凭据都在这里登记：
     *   - INSTANCE 实例数据：old 侧被 diff 丢弃的从账本扣除，new 侧转移进来的登记；
     *   - IDiff 差分数据：缓存里新增 / 淘汰的复合 diff 凭据同步增减。
     * 与 {@link DBFlyweight#compareAndSet} 的差集释放配套：CAS 成功后归还
     * 「旧账本 − 新账本」，覆盖 diff 完丢弃的部分与缓存淘汰。
     */
    private static Set<IDataOwnship> nextCredentials(
            DBMemoryState cur, List<Oplog> ops,
            Map<DBSnapshotPointer, DataDiff<DataItem>> newTransitions) {
        Set<IDataOwnship> c = DataOwnship.newSet(cur.getCredentials());
        Set<IDataOwnship> oldSide = DataOwnship.credentialsOfOps(ops, Boolean.TRUE);
        Set<IDataOwnship> newSide = DataOwnship.credentialsOfOps(ops, Boolean.FALSE);
        Set<IDataOwnship> dropped = DataOwnship.minus(oldSide, newSide); // diff 丢弃的 INSTANCE
        Set<IDataOwnship> oldCache = DataOwnship.credentialsOf(cur.getTransitions().values());
        Set<IDataOwnship> newCache = DataOwnship.credentialsOf(newTransitions.values());
        c.removeAll(DataOwnship.minus(oldCache, newCache)); // 淘汰的 IDiff 缓存
        // 只登记缓存「新增」的凭据：c 从 cur 账本起算，仍持有的本就在其中。
        c.addAll(DataOwnship.minus(newCache, oldCache));
        // diff 边界优先于缓存：asDiff 会把本次 ops 的 oldItem 凭据带进新缓存，
        // 与「刚被 diff 丢弃」是同一批对象。若先扣 oldSide 再让缓存回加，
        // seed / 空缓存场景下它会复活，CAS 差集算出空集、计数停在 1 永不归零。
        // 统一放到最后扣除，顺序无关；转移进 session 的 newSide 再补回。
        c.removeAll(dropped);
        c.addAll(newSide);
        return c;
    }

    @Override
    public Result<DBUpdateResult> commit(DataItem next) {
        return commit(flyweight.state().getPointer(), next, DBLogMeta.empty());
    }

    @Override
    public Result<DBUpdateResult> commit(DBSnapshotPointer base, DataItem next, DBLogMeta meta) {
        // 上一次履约失败在此带内消费一次：早于乐观锁校验与任何状态推进。
        Throwable pending = pendingSyncFailure.getAndSet(null);
        if (pending != null) return Result.failure(pending);

        DBMemoryState cur = flyweight.state();
        if (!samePosition(cur.getPointer(), base)) return Result.failure(conflict(base));

        // diff 在 Session 内：用户只交目标状态，不交 Oplog、不需要自己 diff。
        // 拿到的是数据库级 DatabaseDiff 标记，类型上区分根与单个数据项；
        // ops 只由实现层履约时从 getOps 取。
        DatabaseDiff d = Databases.createDatabaseDiff(
                getSpec().getTypes(), cur.getCurrent(), next);
        // 恒等变换 = 无变化：不提交、不记日志、不触发刷盘，也不动内存态。
        // 失败但不是异常——error 为 null，调用方按一次空操作拒绝处理。
        if (d == null || d.isEmpty()) return Result.failure(null);
        // 无 sha 的不可靠内存指针：异步刷盘拿到 SHA 后由 Flyweight 内部升级。
        // base 可能是 CHECKPOINT 基线指针（commit == null），此时该基线下的
        // 首个 Commit 从 0 起预分配；idNumber 是 id 不是索引，正式指针由
        // DBManager 的 DBCommitResult 给出，这里只是内存占位。
        long nextCommitNum = base.isCheckpoint() ? 0L
                : base.getCommit().getIdNumber() + 1;
        DBSnapshotPointer newPointer = DBSnapshotPointer.memory(
                base.getCheckpoint(), new CommitId(nextCommitNum));
        DataItem nextCurrent = d.apply(cur.getCurrent());
        Map<DBSnapshotPointer, DataDiff<DataItem>> transitions = new LinkedHashMap<>();
        // 手里持有「回到 base」的 diff（apply 即 undo 方向），供 jump 双向用
        transitions.put(base, asDiff(d, false));
        Map<DBSnapshotPointer, DataDiff<DataItem>> cache = bounded(cur, transitions);
        DBMemoryState nextState = cur.at(nextCurrent, newPointer, cache,
                nextCredentials(cur, d.getOps(), cache));

        // ── 所有权交接（同步线性化点）────────────────────────────
        // shared() 的唯一时机：把 diff 交给 DBManager 保存磁盘。凭据含两类：
        // Oplog 顶层 INSTANCE 载荷与 DIFF op 的 IDiff 差分数据。
        // **必须在 CAS 之前**：CAS 成功后 Flyweight 会立即归还「旧账本−新账本」
        // （diff 完丢弃的 INSTANCE + 淘汰的缓存 IDiff）。先 shared 保证这批
        // 凭据在差集释放时计数 ≥ 2，不会出现归零后被复活的 gap。
        Set<IDataOwnship> submitted = DataOwnship.credentialsOf(d.getOps());
        DataOwnship.sharedAll(submitted);
        if (!flyweight.compareAndSet(cur, nextState)) {
            // CAS 失败：旧内存态仍是权威，账本没换、差集没释放；撤销刚
            // 分裂的那份，不做任何所有权交接
            DataOwnship.releaseAll(submitted);
            return Result.failure(conflict(base));
        }

        // O(1) 窗口记账：本次 update 改变了哪些路径，一次 put 即可。
        // 判据此后直接从窗口算，不需要向 DBManager 查盘。
        flyweight.pathVerdicts().record(base, newPointer, pathsOf(d));

        final DBSnapshotPointer parent = base;

        // DBManager 是消费终端，写盘写完后由它在 finally 归还这一份
        // （含失败路径）——这是 manager 侧唯一的释放点，其余都是转移。
        Result<DBCommitResult> r = manager().commit(getId(), parent, d, meta);
        if (r.isSuccess()) {
            flyweight.upgradePointer(newPointer, r.getValue().get().getPointer());
        } else {
            // 写盘失败（或消费到存储层上一次的失败）：内存态这次可以领先，
            // 但失败必须带内交给下一次操作，不能静默吞掉。
            pendingSyncFailure.compareAndSet(null,
                    r.getException() == null
                            ? new IllegalStateException("存储层提交失败")
                            : r.getException());
        }

        maybeAutoPrune(newPointer);
        return Result.success(new DBUpdateResult(newPointer));
    }

    @Override
    public Result<DBJumpResult> jump(DBSnapshotPointer target) {
        DBMemoryState cur = flyweight.state();
        DBSnapshotPointer from = cur.getPointer();
        if (from.equals(target)) return Result.success(new DBJumpResult(target));

        // 1. 手里持有的 diff：直接双向 apply
        DataDiff<DataItem> held = cur.diffTo(target);
        if (held != null) {
            Map<DBSnapshotPointer, DataDiff<DataItem>> cache =
                    bounded(cur, Collections.singletonMap(from, asUndoOf(held)));
            DBMemoryState next = cur.at(held.apply(cur.getCurrent()), target, cache,
                    nextCredentials(cur, null, cache));
            if (!flyweight.compareAndSet(cur, next)) {
                return Result.failure(conflict(from));
            }
            syncHeadPointer(target);
            return Result.success(new DBJumpResult(target));
        }

        // 2. 没持有：查 from → to 的 diff 序列，并用统计决策是否改走 Checkpoint
        DBManager m = manager();
        Result<DBDiffResult> dr = m.diff(getId(), from, target);
        Result<DBStatsResult> sr = m.pathStats(getId(), from, target);
        if (dr.isSuccess() && sr.isSuccess() && !sr.getValue().get().getStats().preferCheckpoint()) {
            DBDiffSequence seq = dr.getValue().get().getSequence();
            DataItem nc = seq.apply(cur.getCurrent());
            // 只缓存线性历史 diff 时，从 DBManager 查回的序列不进缓存
            // （不做拓扑查询、不引入额外 IO）；关闭该开关才缓存。
            Map<DBSnapshotPointer, DataDiff<DataItem>> tr = new LinkedHashMap<>();
            if (!flyweight.isCacheLinearDiff()) {
                // 复合 diff 携带查回序列的 IDiff 凭据：缓存淘汰时归还
                tr.put(from, DataDiff.create(seq::undo, seq::apply,
                        DataOwnship.credentialsOf(seq.getSteps())));
            }
            Map<DBSnapshotPointer, DataDiff<DataItem>> cache = bounded(cur, tr);
            DBMemoryState next = cur.at(nc, target, cache,
                    nextCredentials(cur, null, cache));
            if (!flyweight.compareAndSet(cur, next)) {
                return Result.failure(conflict(from));
            }
            syncHeadPointer(target);
            return Result.success(new DBJumpResult(target));
        }

        // 3. 无法通过 diff 到达 / Checkpoint 更合适：显式从 DBManager 同步查
        Result<DBHeadResult> hr = m.head(getId(), target);
        if (!hr.isSuccess()) return Result.failure(hr.getException());
        Result<DBStateResult> str = m.state(getId());
        if (!str.isSuccess()) return Result.failure(str.getException());
        // 路由 3 整体重建：旧账本里的凭据（含缓存 IDiff）由 CAS 差集全量
        // 归还；新内存态不持有任何缓存，账本换成 Kotlin 交付边界收集的
        // 凭据（权威态里的裸 INSTANCE 叶子归 session 持有），否则后续 diff
        // 丢弃这批实例时无归还点。
        DBMemoryState next = DBMemoryState.initial(str.getValue().get().getState(),
                str.getValue().get().getHead(), str.getValue().get().getCredentials());
        if (!flyweight.compareAndSet(cur, next)) {
            return Result.failure(conflict(from));
        }
        return Result.success(new DBJumpResult(str.getValue().get().getHead()));
    }

    @Override
    public DBPathStatus pathChanged(List<Object> path, DBSnapshotPointer observedAt) {
        // 纯内存窗口判据：不 drain、不查 DBManager、不物化。
        // 能记忆的直接算，记忆不到的由窗口返回 UNKNOWN；异常同样 UNKNOWN。
        try {
            return flyweight.pathVerdicts().status(observedAt, head(), path);
        } catch (Exception e) {
            return DBPathStatus.UNKNOWN;
        }
    }

    /** 本次 update 触及的 op 路径（结构元数据，不物化、不解释 ops 内容）。 */
    private static List<List<Object>> pathsOf(DataItemDiff d) {
        List<List<Object>> ps = new ArrayList<>();
        List<Oplog> ops = d.getOps();
        if (ops == null) return ps;
        for (Oplog op : ops) {
            if (op != null && op.getPath() != null) ps.add(op.getPath());
        }
        return ps;
    }

    /** 手里那份 diff 的反向视图：apply 回退、undo 前进。 */
    private DataDiff<DataItem> asUndoOf(DataDiff<DataItem> d) {
        return DataDiff.create(d::undo, d::apply, DataOwnship.credentialsOf(d));
    }

    /**
     * 方便 API 的公共骨架：用 {@link #log()} 的历史树林定位 1 步之外的节点，
     * 再交给 {@link #jump} 的三路由。定位这一步要一次 history 查询；定位后
     * 若手里已持有双向 diff，jump 的路由 1 不再读盘。
     */
    private Result<DBJumpResult> step(boolean forward) {
        Result<DBHistoryResult> hr = log();
        if (!hr.isSuccess()) return Result.failure(hr.getException());
        DBHistoryForest tree = hr.getValue().get().getForest();
        if (tree == null) return Result.failure(new IllegalStateException("历史树林为空"));
        DBSnapshotPointer from = flyweight.state().getPointer();
        CommitId here = from.getCommit();
        CheckpointId cp = from.getCheckpoint();
        DBSnapshotPointer target = forward
                ? lastChild(tree, here, cp)
                : parentOf(tree, here, cp);
        if (target == null) {
            return Result.failure(new IllegalStateException(
                    forward ? "无子节点，无法 redo" : "已在根，无法 undo"));
        }
        return jump(target);
    }

    /** 当前节点的父；当前节点本身不在树林里（如根）时返回 null。 */
    private DBSnapshotPointer parentOf(DBHistoryForest tree, CommitId here,
                                       CheckpointId cp) {
        if (here == null) return null;    // 已在 CHECKPOINT 基线位置，无法 undo
        DBCommitNode n = tree.node(cp, here);
        if (n == null) return null;       // 当前节点不在树林里
        if (n.getParent() == null) {
            return DBSnapshotPointer.memoryCheckpoint(n.getCheckpoint()); // 退回基线
        }
        return pointerFor(tree, n.getParent(), n.getCheckpoint());
    }

    /** 当前节点最后产生的那个子节点：沿最近产生的 diff 链路前进一步的落点。 */
    private DBSnapshotPointer lastChild(DBHistoryForest tree, CommitId here,
                                        CheckpointId cp) {
        List<CommitId> kids = tree.childrenOf(cp, here);
        if (kids.isEmpty()) return null;
        return pointerFor(tree, kids.get(kids.size() - 1), cp);
    }

    /** 由树林按 (checkpoint, commit) 补出 sha；找不到节点时退为内存指针。 */
    private DBSnapshotPointer pointerFor(DBHistoryForest tree, CommitId id,
                                         CheckpointId cp) {
        if (id == null) return DBSnapshotPointer.memoryCheckpoint(cp);
        DBCommitNode n = tree.node(cp, id);
        return n == null ? DBSnapshotPointer.memory(cp, id) : n.pointer();
    }

    private void syncHeadPointer(DBSnapshotPointer target) {
        // 同步交接，失败由 DBManager 侧结果类 / 内部消费队列表达
        manager().head(getId(), target);
    }

    @Override
    public Result<DBCheckpointResult> checkpoint(DBLogMeta meta) {
        if (meta == null || !meta.hasMessage()) {
            return Result.failure(new IllegalArgumentException(
                    "CHECKPOINT 必须带非空 message 的 DBLogMeta"));
        }
        DBMemoryState cur = flyweight.state();
        Result<DBCheckpointResult> r = manager().checkpoint(getId(), cur.getPointer(), meta);
        if (!r.isSuccess() || r.getValue().get().getHead() == null) return r;
        // 归档后 HEAD 是「新 CHECKPOINT + 无 COMMIT」，即 commit == null 的
        // 基线指针；直接采用 DBManager 返回的 head，不把旧 commit 号带过去，
        // 也不需要伪造一次空提交。
        DBSnapshotPointer p = cur.getPointer();
        DBSnapshotPointer upgraded = r.getValue().get().getHead();
        flyweight.compareAndSet(cur, cur.withPointer(upgraded));
        // HEAD 已移到新 CHECKPOINT：窗口起点前移，旧 CHECKPOINT 内的记账作废，
        // 结论缓存作为历史事实保留。
        flyweight.pathVerdicts().reset(upgraded);

        return r;
    }

    @Override
    public Result<DBJumpResult> undo() { return step(false); }

    @Override
    public Result<DBJumpResult> redo() { return step(true); }

    @Override
    public Result<DBHistoryResult> log() {
        return manager().history(getId());
    }

    // ───────────── DBManager 的必要方法（去掉 dbid，经 Session 代理） ─────────────

    /** 存储层句柄只在本类内部取用；用户拿不到它，接口上也没有装饰代理。 */
    @Override
    public Result<DBPurgeResult> purgeCorrupt() {
        // 只改磁盘文件与拓扑边：不动内存态、不动账本、不触发 CAS /
        // autoPrune；被删节点从未进入当前账本，故无需 shared / release。
        return manager().purgeCorrupt(getId());
    }

    @Override
    public Result<DBMergeResult> merge(DBSnapshotPointer other, DBLogMeta meta) {
        Result<DBMergeResult> r = manager().merge(getId(), other, meta);
        if (r.isSuccess()) refreshIfHeadMoved(r.getValue().get().getNewCommit());
        return r;
    }

    private DBManager manager() { return flyweight.getManager(); }

    /**
     * 代理动作后的刷新口径：只有<b>结果的 HEAD 与当前内存态指针位置不同</b>
     * 才走 {@link #jump} 刷新。jump 自己按「持有 diff / steps 序列 /
     * CHECKPOINT 同步重建」三条路由决策；刷新是让内存态跟上 Session 自己
     * 代理出去的动作，不是拿存储层覆盖运行时权威。
     */
    private void refreshIfHeadMoved(DBSnapshotPointer resultHead) {
        if (resultHead == null) return;
        if (samePosition(flyweight.state().getPointer(), resultHead)) return;
        jump(resultHead);
    }

    @Override
    public Result<DBDefineResult> define(DBSpec spec) {
        // 纯内存登记，不改 HEAD / 历史：唯一无一致性风险的门面动作
        return manager().define(spec);
    }

    @Override
    public Result<DBHeadResult> moveHead(DBSnapshotPointer target) {
        Result<DBHeadResult> r = manager().head(getId(), target);
        if (r.isSuccess()) refreshIfHeadMoved(target);
        return r;
    }

    @Override
    public Result<DBCompactResult> discardCheckpointSubtree(DBSnapshotPointer checkpoint) {
        Result<DBCompactResult> r = manager().discardCheckpointSubtree(getId(), checkpoint);
        if (r.isSuccess()) refreshIfHeadMoved(r.getValue().get().getHead());
        return r;
    }

    @Override public Result<DBCompactResult> linearizeHistory() {
        return manager().linearizeHistory(getId());
    }

    @Override public Result<DBCompactResult> foldHistory() {
        return manager().foldHistory(getId());
    }

    @Override public Result<DBCompactResult> discardBeforeHead() {
        Result<DBCompactResult> r = manager().discardBeforeHead(getId());
        if (r.isSuccess()) refreshIfHeadMoved(r.getValue().get().getHead());
        return r;
    }

    @Override public Result<DBCompactResult> discardBeforeHeadCheckpoint() {
        return manager().discardBeforeHeadCheckpoint(getId());
    }

    @Override public Result<DBCompactResult> rebuildHeadCheckpoint() {
        Result<DBCompactResult> r = manager().rebuildHeadCheckpoint(getId());
        if (r.isSuccess()) refreshIfHeadMoved(r.getValue().get().getHead());
        return r;
    }

    @Override
    public Result<DBCompactResult> mergeCommits(DBSnapshotPointer from, DBSnapshotPointer to) {
        Result<DBCompactResult> r = manager().mergeCommits(getId(), from, to);
        if (r.isSuccess()) flyweight.invalidateTransitions(from, to);
        return r;
    }

    @Override
    public Result<DBCompactResult> moveCheckpoint(DBSnapshotPointer checkpoint, long offset) {
        Result<DBCompactResult> r = manager().moveCheckpoint(getId(), checkpoint, offset);
        if (r.isSuccess()) refreshIfHeadMoved(r.getValue().get().getHead());
        return r;
    }

    @Override
    public Result<DBCompactResult> discardCheckpointCommits(DBSnapshotPointer checkpoint) {
        return manager().discardCheckpointCommits(getId(), checkpoint);
    }

    @Override
    public Result<DBCompactResult> detachCheckpointOrigin(DBSnapshotPointer checkpoint) {
        Result<DBCompactResult> r = manager().detachCheckpointOrigin(getId(), checkpoint);
        // 不改 HEAD / 不删节点，刷新是空操作；保持与其它整理形态同一入口。
        if (r.isSuccess()) refreshIfHeadMoved(r.getValue().get().getHead());
        return r;
    }
}
