package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link DBSession} 的 core 默认实现：一个实例一个句柄，内存态全在共享的
 * {@link DBFlyweight} 上。
 *
 * <p><b>一致性责任在本类</b>：每个需要权威语义的操作开工前先
 * {@link DBFlyweight#drainAndConsume()}，把此前异步刷盘的失败带内转成结果
 * 类的 {@code error}；接口上不存在任何暴露异步状态的方法。内存态可以领先
 * 磁盘（commit 后到下一个同步点之间），但用户永远不需要查询或等待它。
 *
 * <p><b>手上没有的 diff 找 DBManager 查</b>：{@code jump} 先试内存态
 * 持有的双向 {@link DataDiff}，没有则取 {@link DBDiffSequence}，并按
 * {@link DBStats} 判定是否改为显式查询权威态。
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
    private volatile Databases.SessionRef ref;

    DBSessionImpl(DBFlyweight flyweight) { this.flyweight = flyweight; }

    void attach(Databases.SessionRef ref) { this.ref = ref; }

    /** 内部路由用的 dbid（不属于 {@link DBSession} 对外契约）。 */
    Keyword getId() { return flyweight.getId(); }
    @Override public DBSnapshotPointer head() { return flyweight.state().getPointer(); }
    @Override public DBMemoryState state() { return flyweight.state(); }

    // ─────────── 配置委托：作用在共享 Flyweight，同 id 全部实例一致 ───────────
    @Override public void setMaxDiffCacheSize(int n) { flyweight.setMaxDiffCacheSize(n); }
    @Override public int getMaxDiffCacheSize() { return flyweight.getMaxDiffCacheSize(); }
    @Override public void setAutoPrune(boolean b) { flyweight.setAutoPrune(b); }
    @Override public boolean isAutoPrune() { return flyweight.isAutoPrune(); }
    @Override public void setCacheLinearDiff(boolean b) { flyweight.setCacheLinearDiff(b); }
    @Override public boolean isCacheLinearDiff() { return flyweight.isCacheLinearDiff(); }
    @Override public void setClearCommitOnCheckpoint(boolean b) {
        flyweight.setClearCommitOnCheckpoint(b);
    }
    @Override public boolean isClearCommitOnCheckpoint() {
        return flyweight.isClearCommitOnCheckpoint();
    }

    /** 幂等：已释放的 Flyweight 不能再入队排空任务，重复 close 直接返回。 */
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        flyweight.drainAndConsume();      // 关闭前内部排空，不向外抛
        Databases.SessionRef r = ref;
        if (r != null) r.dispose();
    }

    /** 开工前的同步点：消费此前刷盘失败；非空即本次操作的失败载荷。 */
    private Throwable drain() { return flyweight.drainAndConsume(); }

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

    private DBSpec getSpec() { return flyweight.getSpec(); }

    /** 把一个 DataItemDiff 包成可双向 apply 的 DataDiff（java8 lambda，不新增类）。 */
    private DataDiff<DataItem> asDiff(DataItemDiff d, boolean forwardIsApply) {
        DataItemDiff fwd = forwardIsApply ? d : d.inverse();
        DataItemDiff bwd = forwardIsApply ? d.inverse() : d;
        return DataDiff.create(fwd::apply, bwd::apply);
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
        flyweight.syncSubmit(() -> {
            DBCompactResult r = flyweight.getManager().mergeCommits(
                    getId(), from, newPointer);
            if (!r.isSuccess()) {
                flyweight.reportSyncFailure(r.getError());
                return;
            }
            flyweight.invalidateTransitions(from, newPointer);
        });
    }

    @Override
    public DBUpdateResult commit(DataItem next) {
        return commit(flyweight.state().getPointer(), next, DBLogMeta.empty());
    }

    @Override
    public DBUpdateResult commit(DBSnapshotPointer base, DataItem next, DBLogMeta meta) {
        Throwable t = drain();
        if (t != null) return DBUpdateResult.fail(t);
        DBMemoryState cur = flyweight.state();
        if (!samePosition(cur.getPointer(), base)) return DBUpdateResult.fail(conflict(base));

        // diff 在 Session 内：用户只交目标状态，不交 Oplog、不需要自己 diff。
        // 拿到的是数据库级 DatabaseDiff 标记，类型上区分根与单个数据项；
        // ops 只由实现层履约时从 getOps 取。
        DatabaseDiff d = Databases.createDatabaseDiff(
                getSpec().getTypes(), cur.getCurrent(), next);
        // 恒等变换 = 无变化：不提交、不记日志、不触发刷盘，也不动内存态。
        // 失败但不是异常——error 为 null，调用方按一次空操作拒绝处理。
        if (d == null || d.isEmpty()) return DBUpdateResult.noChange();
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
        DBMemoryState nextState = cur.at(nextCurrent, newPointer, bounded(cur, transitions));
        if (!flyweight.compareAndSet(cur, nextState)) {
            return DBUpdateResult.fail(conflict(base));
        }

        // O(1) 窗口记账：本次 update 改变了哪些路径，一次 put 即可。
        // 判据此后直接从窗口算，不需要向 DBManager 查盘。
        flyweight.pathVerdicts().record(base, newPointer, pathsOf(d));

        final DBSnapshotPointer parent = base;
        flyweight.syncSubmit(() -> {
            DBCommitResult r = flyweight.getManager().commit(
                    getId(), parent, d, meta);
            if (!r.isSuccess()) {
                flyweight.reportSyncFailure(r.getError());
            } else {
                flyweight.upgradePointer(newPointer, r.getPointer());
            }
        });
        maybeAutoPrune(newPointer);
        return DBUpdateResult.ok(newPointer);
    }

    @Override
    public DBJumpResult jump(DBSnapshotPointer target) {
        Throwable t = drain();
        if (t != null) return DBJumpResult.fail(t);
        DBMemoryState cur = flyweight.state();
        DBSnapshotPointer from = cur.getPointer();
        if (from.equals(target)) return DBJumpResult.ok(target);

        // 1. 手里持有的 diff：直接双向 apply
        DataDiff<DataItem> held = cur.diffTo(target);
        if (held != null) {
            DBMemoryState next = cur.at(held.apply(cur.getCurrent()), target,
                    bounded(cur, Collections.singletonMap(from, asUndoOf(held))));
            if (!flyweight.compareAndSet(cur, next)) {
                return DBJumpResult.fail(conflict(from));
            }
            moveHead(target);
            return DBJumpResult.ok(target);
        }

        // 2. 没持有：查 from → to 的 diff 序列，并用统计决策是否改走 Checkpoint
        DBManager m = flyweight.getManager();
        DBDiffResult dr = m.diff(getId(), from, target);
        DBStatsResult sr = m.pathStats(getId(), from, target);
        if (dr.isSuccess() && sr.isSuccess() && !sr.getStats().preferCheckpoint()) {
            DBDiffSequence seq = dr.getSequence();
            DataItem nc = seq.apply(cur.getCurrent());
            // 只缓存线性历史 diff 时，从 DBManager 查回的序列不进缓存
            // （不做拓扑查询、不引入额外 IO）；关闭该开关才缓存。
            Map<DBSnapshotPointer, DataDiff<DataItem>> tr = new LinkedHashMap<>();
            if (!flyweight.isCacheLinearDiff()) {
                tr.put(from, DataDiff.create(seq::undo, seq::apply));
            }
            DBMemoryState next = cur.at(nc, target, bounded(cur, tr));
            if (!flyweight.compareAndSet(cur, next)) {
                return DBJumpResult.fail(conflict(from));
            }
            moveHead(target);
            return DBJumpResult.ok(target);
        }

        // 3. 无法通过 diff 到达 / Checkpoint 更合适：显式从 DBManager 同步查
        DBHeadResult hr = m.head(getId(), target);
        if (!hr.isSuccess()) return DBJumpResult.fail(hr.getError());
        DBStateResult str = m.state(getId());
        if (!str.isSuccess()) return DBJumpResult.fail(str.getError());
        DBMemoryState next = DBMemoryState.initial(str.getState(), str.getHead());
        if (!flyweight.compareAndSet(cur, next)) {
            return DBJumpResult.fail(conflict(from));
        }
        return DBJumpResult.ok(str.getHead());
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
        return DataDiff.create(d::undo, d::apply);
    }

    /**
     * 方便 API 的公共骨架：用 {@link #log()} 的历史树林定位 1 步之外的节点，
     * 再交给 {@link #jump} 的三路由。定位这一步要一次 history 查询；定位后
     * 若手里已持有双向 diff，jump 的路由 1 不再读盘。
     */
    private DBJumpResult step(boolean forward) {
        DBHistoryResult hr = log();
        if (!hr.isSuccess()) return DBJumpResult.fail(hr.getError());
        DBHistoryForest tree = hr.getForest();
        if (tree == null) return DBJumpResult.fail(new IllegalStateException("历史树林为空"));
        DBSnapshotPointer from = flyweight.state().getPointer();
        CommitId here = from.getCommit();
        CheckpointId cp = from.getCheckpoint();
        DBSnapshotPointer target = forward
                ? lastChild(tree, here, cp)
                : parentOf(tree, here, cp);
        if (target == null) {
            return DBJumpResult.fail(new IllegalStateException(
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

    private void moveHead(DBSnapshotPointer target) {
        flyweight.syncSubmit(() -> {
            DBHeadResult r = flyweight.getManager().head(getId(), target);
            if (!r.isSuccess()) flyweight.reportSyncFailure(r.getError());
        });
    }

    @Override
    public DBCheckpointResult checkpoint(DBLogMeta meta) {
        if (meta == null || !meta.hasMessage()) {
            return DBCheckpointResult.fail(new IllegalArgumentException(
                    "CHECKPOINT 必须带非空 message 的 DBLogMeta"));
        }
        Throwable t = drain();
        if (t != null) return DBCheckpointResult.fail(t);
        DBMemoryState cur = flyweight.state();
        DBCheckpointResult r = flyweight.getManager().checkpoint(getId(), cur.getPointer(), meta);
        if (!r.isSuccess() || r.getHead() == null) return r;
        // 归档后 HEAD 是「新 CHECKPOINT + 无 COMMIT」，即 commit == null 的
        // 基线指针；直接采用 DBManager 返回的 head，不把旧 commit 号带过去，
        // 也不需要伪造一次空提交。
        DBSnapshotPointer p = cur.getPointer();
        DBSnapshotPointer upgraded = r.getHead();
        flyweight.compareAndSet(cur, cur.withPointer(upgraded));
        // HEAD 已移到新 CHECKPOINT：窗口起点前移，旧 CHECKPOINT 内的记账作废，
        // 结论缓存作为历史事实保留。
        flyweight.pathVerdicts().reset(upgraded);

        // checkpoint 已把 HEAD 移到新 CHECKPOINT，旧 CHECKPOINT 不再受共同
        // 规则 1 保护：按配置清掉旧段全部 COMMIT（含发散出去的旁支），
        // 内存态仍原样保留（"内存还是保留"）。
        if (flyweight.isClearCommitOnCheckpoint()) {
            final DBSnapshotPointer oldCheckpoint =
                    DBSnapshotPointer.memoryCheckpoint(p.getCheckpoint());
            flyweight.syncSubmit(() -> {
                DBCompactResult cr = flyweight.getManager().discardCheckpointCommits(
                        getId(), oldCheckpoint);
                if (!cr.isSuccess()) flyweight.reportSyncFailure(cr.getError());
            });
        }
        return r;
    }

    @Override
    public DBJumpResult undo() { return step(false); }

    @Override
    public DBJumpResult redo() { return step(true); }

    @Override
    public DBHistoryResult log() {
        Throwable t = drain();
        if (t != null) return DBHistoryResult.fail(t);
        return flyweight.getManager().history(getId());
    }
}
