package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import clojure.lang.Keyword;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 同一 {@link Keyword} 的共享 Flyweight：多个 {@link DBSession} 实例共享的
 * 内存态与显式指针，以及指向 {@link DBManager} 的同步交接连接。
 *
 * <p><b>线程已搬到 DBManager</b>：异步消费队列、失败状态、排空与带内消费
 * 全部由 {@link DBManager} 实现内部承担，它是消费的终端；本层不再持有
 * {@code ExecutorService}、不再有 {@code syncSubmit} / {@code drainAndConsume}
 * / {@code reportSyncFailure}。Session 只做<b>同步</b>的方法调用，因此
 * 所有权交接发生在同步线性化点，所有 gap 里都没有跨线程回调。
 *
 * <p><b>不对外暴露异步状态</b>：没有 pending 计数、没有 syncError getter、
 * 没有 awaitSync；一致性责任不推给用户。
 *
 * <p><b>所有权释放时机</b>：{@link #compareAndSet} 成功后按凭据账本差集
 * 归还，{@link #dispose()} 时全量归还；两者覆盖 session 侧所有「diff
 * 丢弃 / 缓存淘汰 / jump 替换」的释放点。
 *
 * <p>本身不对外暴露，由 {@link Databases#createSession(Keyword)} 按 id 取用：
 * {@code acquire()} 增活跃实例数，归零即 {@code dispose()}，注册表随即
 * 移除——**没有 Session 实例存在就释放**，不永久占据内存。
 *
 * <p><b>配置也挂在本 Flyweight 上</b>：{@link DBSession} 的四对
 * getter/setter 语义作用于<b>共享的 Flyweight</b>，任一实例 set、同 id 全部
 * 实例 get 到同一份值，随 Flyweight 生灭，不落盘、不跨进程。这样不会出现
 * 多个实例对同一条刷盘队列发出矛盾指令。四个字段都是 volatile，
 * setter 可来自任意线程，读取发生在 CAS 路径与单线程刷盘任务里。
 *
 * <p><b>创建即加载</b>：{@link #initialize()} 调 DBManager 的「查询当前权威
 * 状态」（内部已从 Checkpoint 应用所有 Commit），取回 {@link DataItem} 与
 * HEAD {@link DBSnapshotPointer}，构造初始共享内存态。新 DB 尚未落盘时该查询
 * 给出 seed 与指向初始快照基线的 HEAD，故创建 Session 不会因此失败。
 */
public final class DBFlyweight {

    private static final int DISPOSED = -1;

    private final Keyword id;
    private final DBSpec spec;
    private final DBManager manager;

    private final AtomicReference<DBMemoryState> state;
    private final AtomicInteger refCount = new AtomicInteger();

    /**
     * 路径失效判据的独立缓存：<b>不与 {@link DBMemoryState#getTransitions()}
     * 的重量级 DataDiff 缓存连通</b>，不进 {@link DBSession} 配置、不与
     * {@code maxDiffCacheSize} 联动、不参与 CAS 与乐观锁。纯派生、可丢弃，
     * 随 Flyweight 生灭。
     */
    private final DBPathVerdictCache pathVerdicts = new DBPathVerdictCache();

    // ── 可配置化：四对 getter/setter 的共享落点，默认值 100 / true / true / false ──
    private volatile int maxDiffCacheSize = 100;
    private volatile boolean autoPrune = true;
    private volatile boolean cacheLinearDiff = true;

    /** 自动清理窗口起点与近似计数：内部启发式状态，不是契约、不做严格一致。 */
    private volatile DBSnapshotPointer pruneFrom;
    private volatile int commitsSincePrune;

    public DBFlyweight(DBManager manager, DBSpec spec) {
        this.manager = manager;
        this.spec = spec;
        this.id = spec.getId();
        // initialize() 立即用 DBManager.state() 的权威态与 HEAD 整体替换；
        // 未 initialize 不进注册表，state() 不会被调用，不伪造初始指针。
        this.state = new AtomicReference<>();
    }

    /**
     * 同步取回权威态；必须在进入注册表、被任何实例 acquire 之前完成。
     * 失败时把底层异常原样抛出，由 {@code Databases.createSession} 在初始化
     * 边界归类成 {@link DBStorageCorruptException}；<b>绝不伪造初始指针</b>。
     */
    void initialize() {
        Result<DBStateResult> r = manager.state(id);
        if (!r.isSuccess()) {
            Throwable t = r.getException();
            if (t instanceof RuntimeException) throw (RuntimeException) t;
            throw new IllegalStateException("DBFlyweight: 初始权威态查询失败: " + id, t);
        }
        state.set(DBMemoryState.initial(r.getValue().get().getState(),
                r.getValue().get().getHead(), r.getValue().get().getCredentials()));
        // 判据窗口锚定当前 CHECKPOINT 基线：窗口只记本 Flyweight 生命周期
        // 内发生的 commit，纯内存、不查盘。
        pathVerdicts.reset(DBSnapshotPointer.memoryCheckpoint(r.getValue().get().getHead().getCheckpoint()));
    }

    public Keyword getId() { return id; }
    public DBSpec getSpec() { return spec; }
    /** 真实存储层句柄只在包内流转；用户只经 {@link DBSession} 的必要方法。 */
    DBManager getManager() { return manager; }
    public DBMemoryState state() { return state.get(); }

    /** 独立判据窗口；自动压缩 / checkpoint 清理都<b>不</b>清空它（只 reset）。 */
    public DBPathVerdictCache pathVerdicts() { return pathVerdicts; }

    /** CAS 提交共享内存态；指针不匹配返回 false，由 Session 转成乐观锁失败。 */
    /**
     * <b>Session 侧唯一的所有权释放点</b>：内存态整体 CAS 替换成功后，
     * 归还「旧账本 − 新账本」那批凭据的一份持有者。diff 完丢弃的
     * INSTANCE、缓存淘汰 / jump 替换掉的 IDiff 全部落在这里——凭据账本
     * 挂在 {@link DBMemoryState} 上，随 CAS 整体替换，不需要每个淘汰点
     * 各自记账。CAS 失败时什么也不归还（旧态仍是权威）。
     */
    public boolean compareAndSet(DBMemoryState expected, DBMemoryState next) {
        if (!state.compareAndSet(expected, next)) return false;
        DataOwnship.releaseAll(DataOwnship.minus(expected.getCredentials(),
                next.getCredentials()));
        return true;
    }

    /**
     * 异步刷盘成功后由 Session 内部把不可靠内存指针升级为带 SHA 的可靠指针：
     * 仅当当前指针仍是同一节点且尚无 sha 时升级，不覆盖别的实例后续的提交。
     */
    void upgradePointer(DBSnapshotPointer memoryPointer, DBSnapshotPointer reliable) {
        if (reliable == null || !reliable.isReliable()) return;
        while (true) {
            DBMemoryState cur = state.get();
            DBSnapshotPointer p = cur.getPointer();
            if (p.isReliable() || !p.getCheckpoint().equals(memoryPointer.getCheckpoint())
                    || !Objects.equals(p.getCommit(), memoryPointer.getCommit())) return;
            if (state.compareAndSet(cur, cur.withPointer(reliable))) return;
        }
    }

    /** 活跃 Session 实例 +1；已释放的 Flyweight 拒绝，调用方重试取新的。 */
    public boolean acquire() {
        while (true) {
            int c = refCount.get();
            if (c == DISPOSED) return false;
            if (refCount.compareAndSet(c, c + 1)) return true;
        }
    }

    /** 活跃实例 -1；归零立即释放，不等待 GC。 */
    public boolean release() {
        int c = refCount.decrementAndGet();
        if (c == 0) {
            dispose();
            return true;
        }
        return false;
    }

    public int refCount() { return refCount.get(); }

    // ─────────────── 配置读写：包内，由固定实现 DBSessionImpl 委托 ───────────────

    int getMaxDiffCacheSize() { return maxDiffCacheSize; }
    void setMaxDiffCacheSize(int n) { this.maxDiffCacheSize = Math.max(0, n); }
    boolean isAutoPrune() { return autoPrune; }
    void setAutoPrune(boolean b) { this.autoPrune = b; }
    boolean isCacheLinearDiff() { return cacheLinearDiff; }
    void setCacheLinearDiff(boolean b) { this.cacheLinearDiff = b; }

    // ─────────────── 自动清理窗口：内部启发式，不进对外契约 ───────────────

    DBSnapshotPointer pruneFrom() { return pruneFrom; }
    void setPruneFrom(DBSnapshotPointer p) { this.pruneFrom = p; }
    int noteCommitForPrune() { return ++commitsSincePrune; }
    void resetPruneWindow(DBSnapshotPointer from) {
        this.pruneFrom = from;
        this.commitsSincePrune = 0;
    }

    /**
     * 融并掉中间 COMMIT 后，把缓存里指向这些已失效指针的 diff 一并淘汰，
     * 避免 {@code cacheLinearDiff} 与 {@code autoPrune} 在缓存内容上互相打架。
     * 范围按同一 CHECKPOINT 下的 commit id 开区间判定；CAS 循环不改写入参。
     */
    void invalidateTransitions(DBSnapshotPointer from, DBSnapshotPointer to) {
        if (from == null || to == null) return;
        if (from.isCheckpoint() || to.isCheckpoint()) return; // 窗口两端都是 Commit 节点
        long lo = from.getCommit().getIdNumber();
        long hi = to.getCommit().getIdNumber();
        while (true) {
            DBMemoryState cur = state.get();
            Map<DBSnapshotPointer, DataDiff<DataItem>> m =
                    new LinkedHashMap<>(cur.getTransitions());
            Iterator<DBSnapshotPointer> it = m.keySet().iterator();
            boolean changed = false;
            while (it.hasNext()) {
                DBSnapshotPointer k = it.next();
                if (k.isCheckpoint()) continue;
                long n = k.getCommit().getIdNumber();
                if (k.getCheckpoint().equals(from.getCheckpoint())
                        && n > lo && n < hi) {
                    it.remove();
                    changed = true;
                }
            }
            if (!changed) return;
            // 淘汰的是「缓存里的 IDiff 差分数据」：账本同步扣除，CAS 成功后
            // 由 compareAndSet 的统一钩子归还差集那份所有权。
            Set<IDataOwnship> creds = DataOwnship.newSet(cur.getCredentials());
            creds.removeAll(DataOwnship.minus(
                    DataOwnship.credentialsOf(cur.getTransitions()),
                    DataOwnship.credentialsOf(m)));
            if (compareAndSet(cur, cur.at(cur.getCurrent(), cur.getPointer(), m, creds))) return;
        }
    }

    void dispose() {
        pathVerdicts.clear();
        // 最后一个 Session 实例释放：整份内存态的所有权凭据全量归还。
        // initialize 失败时未进注册表、state 从未 set；此处 null 防御是
        // 双保险，防止半构造对象进 dispose 再炸一次 NPE。
        DBMemoryState cur = state.get();
        if (cur != null) DataOwnship.releaseAll(cur.getCredentials());
        // 队列与排空归 DBManager；本层释放后不再有未结案的刷盘
        refCount.set(DISPOSED);
    }
}
