package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import clojure.lang.AFn;
import clojure.lang.IPersistentVector;
import clojure.lang.ISeq;
import clojure.lang.Keyword;
import clojure.lang.MapEntry;
import clojure.lang.PersistentArrayMap;
import clojure.lang.PersistentVector;
import clojure.lang.RT;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JUnit 5 测试夹具（仅存在于测试源，不进 core/java 契约树）。
 *
 * <p><b>纯 Java 自洽，不加载求值内核的 Clojure ns</b>：JUnit 的源文件与
 * 资源里没有 {@code data.clj}，{@code RT.load} 必然 FileNotFoundException。
 * 调用方按 Clojure 惯例自己准备 Var 绑定（{@link JavaDiffKernel#installVars()}
 * 把两个内核 Var 绑成纯 Java 桩），{@link Databases} 只静态取 Var 并 invoke。
 * 值树一律用 Clojure 持久化容器构造（{@link RT#map} /
 * {@link PersistentArrayMap#EMPTY}）。{@link JavaDiffSpec} 只把 ops 交给夹具
 * 的 {@link JavaDiffKernel} 应用；{@link FakeDBManager} 是 {@link DBManager}
 * 19 个方法的一份内存履约实现。桩只服务于 Java 契约测试（Session /
 * Flyweight / 结果类），Clojure 内核逻辑由 {@code data_test} /
 * {@code data_kernel_test} 测，不在 JUnit 里测。
 */
final class DBTestSupport {

    private DBTestSupport() {}

    /**
     * 非托管资源替身：{@code onRelease} 次数就是「释放是否恰好一次」的判据。
     * 它实现 {@link IDataOwnship}，作为<b>裸实例叶子</b>放进值树；命中
     * {@link #TYPES} 的注册集后，{@code DataItem.wrap} 才能把它包成
     * {@code DataKind#INSTANCE} 的 Oplog 顶层载荷。
     */
    static final class Owned extends AbstractDataOwnship {
        final AtomicInteger freed = new AtomicInteger();
        @Override protected void onRelease() { freed.incrementAndGet(); }
    }

    /** JUnit 履约桩不测序列化，只给注册表提供 typeKey / typeClass / diff。 */
    private static final class OwnedDataType implements IDataType<Owned> {
        @Override public Keyword typeKey() { return Keyword.intern("junit.owned"); }
        @Override public Class<Owned> typeClass() { return Owned.class; }
        @Override public void writeInstance(OutputStream out, Owned inst) throws IOException {
            throw new UnsupportedOperationException("JUnit 桩不写盘");
        }
        @Override public Owned readInstance(InputStream in) throws IOException {
            throw new UnsupportedOperationException("JUnit 桩不读盘");
        }
        @Override public void writeDiff(OutputStream out, DataDiff<Owned> diff) throws IOException {
            throw new UnsupportedOperationException("JUnit 桩不写盘");
        }
        @Override public DataDiff<Owned> readDiff(InputStream in) throws IOException {
            throw new UnsupportedOperationException("JUnit 桩不读盘");
        }
        @Override public DataDiff<Owned> diff(Owned old, Owned next) {
            return DataDiff.empty();       // 对象身份不同但 JUnit 桩只走 REPLACE
        }
    }

    /** 注册 {@link Owned}：裸注册实例必须命中 typeFor 才允许包成 INSTANCE 载荷。 */
    static final DataTypeRegistry TYPES =
            new DataTypeRegistry(Collections.<IDataType<?>>singletonList(new OwnedDataType()));
    private static final CheckpointId CP0 = new CheckpointId(0L);
    private static volatile boolean installed;
    private static final AtomicInteger SEQ = new AtomicInteger();

    static Keyword dbid(String name) {
        return Keyword.intern("junit." + name + "." + SEQ.incrementAndGet());
    }

    /** 一次性的全局装配：调用方自己准备内核 Var 绑定，再显式 install DBManager。 */
    static synchronized void install() {
        if (installed) return;
        // JUnit 不把 data.clj 列入源/资源：调用方自己绑定 Var，门面不 require、
        // 不 deref。绝不触发 RT.load，否则就是 Could not locate ... data.clj。
        JavaDiffKernel.installVars();
        DBManager existing = null;
        try {
            existing = Databases.get();
        } catch (RuntimeException noService) {
            // 未 install 且无 SPI 条目：get() 明确报 No DBManager found!
        }
        if (existing == null) {
            Databases.install(new FakeDBManager());
        } else if (!(existing instanceof FakeDBManager)) {
            throw new IllegalStateException(
                    "JUnit 夹具要求纯 Java FakeDBManager，但 SPI 已装上: "
                            + existing.getClass().getName());
        }
        installed = true;
    }

    static FakeDBManager manager() { return (FakeDBManager) Databases.get(); }

    /** 同包可见：取 Session 绑定的 dbid（仅测试用，不对外暴露）。 */
    static Keyword idOf(DBSession s) { return ((DBSessionImpl) s).getId(); }

    static DBSession session(Keyword id) { return Databases.createSession(id).getValue().get(); }

    /** 顶层值树：一个 MAP 型 DataItem，容器是 Clojure 持久化 map，
     *  子项是裸标量糖（不递归包装）。 */
    static DataItem map(Object... kv) { return DataItem.map(RT.map(kv)); }

    static DataItem emptyMap() { return DataItem.map(PersistentArrayMap.EMPTY); }

    /** 顶层 map 里某个键的叶子值；不存在返回 null。 */
    static Object at(DataItem item, String key) {
        Object d = item.getData();
        if (!(d instanceof Map)) return null;
        Object v = ((Map<?, ?>) d).get(key);
        return v instanceof DataItem ? ((DataItem) v).getData() : v;
    }

    /** 仅压力测试用：反射取内部 Flyweight，观察缓存容量，不进契约。 */
    static DBFlyweight flyweightOf(DBSession s) {
        try {
            java.lang.reflect.Field f = DBSessionImpl.class.getDeclaredField("flyweight");
            f.setAccessible(true);
            return (DBFlyweight) f.get(s);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 触发一次内部刷盘屏障，让异步任务追上内存态。 */
    static void drain(DBSession s) { s.log(); }

    // ──────────────────────── 纯 Java 测试辅助 ────────────────────────

    // ──────────────────── 内核 Var 的纯 Java 绑定 ────────────────────

    /**
     * <b>JUnit 夹具自己准备的求值桩</b>：把 {@code db-diff-spec} /
     * {@code wrap-data-item-diff} 两个 Var 绑定为纯 Java 实现。
     *
     * <p>这不是第二份被测内核，而是让 JUnit 能测 Java 契约的最小履约桩：
     * {@code diffAt} 贴近 Clojure 内核（identical? 短路 → map 逐键 →
     * vector 逐 index → 叶子 REPLACE/INSERT/DELETE），{@code applyOps} 按
     * 同一套 op-compare 排序后用 {@link RT#assoc} / {@code IPersistentMap.without} 操作
     * Clojure 持久化容器。JUnit 侧不加载 {@code data.clj}，也就不需要把
     * Clojure 源文件列入测试资源；真正的求值逻辑仍只由 Clojure 测试套件覆盖。
     */
    static final class JavaDiffKernel {

        static void installVars() {
            RT.var("top.kzre.krro.core.data", "db-diff-spec")
                    .bindRoot(new AFn() {
                        @Override public Object invoke() {
                            return new Databases.DatabaseDiffSpec() {
                                @Override public DatabaseDiff diffDatabase(
                                        DataTypeRegistry types, DataItem old, DataItem next) {
                                    List<Oplog> ops = new ArrayList<>();
                                    diffAt(types, new ArrayList<Object>(),
                                            rootValue(old), rootValue(next), ops);
                                    return new Diff(ops, true);
                                }
                            };
                        }
                    });
            RT.var("top.kzre.krro.core.data", "wrap-data-item-diff")
                    .bindRoot(new AFn() {
                        @Override public Object invoke(Object types, Object ops) {
                            @SuppressWarnings("unchecked")
                            List<Oplog> os = (List<Oplog>) ops;
                            return new Diff(new ArrayList<>(os), true);
                        }
                    });
        }

        static final class Diff implements DatabaseDiff {
            private final List<Oplog> ops;
            private final boolean fwd;
            Diff(List<Oplog> ops, boolean fwd) {
                this.ops = Collections.unmodifiableList(new ArrayList<>(ops));
                this.fwd = fwd;
            }
            @Override public DataItem apply(DataItem base) { return applyOps(ops, fwd, base); }
            @Override public List<Oplog> getOps() { return ops; }
            @Override public boolean isEmpty() { return ops.isEmpty(); }
            @Override public DataItemDiff inverse() { return new Diff(ops, !fwd); }
        }

        /** 输入归一：顶层壳只拆一层；INSTANCE 形态保留 DataItem。 */
        static Object rootValue(Object v) {
            if (!(v instanceof DataItem)) return v;
            DataItem it = (DataItem) v;
            return it.getKind() == DataKind.INSTANCE ? it : it.getData();
        }

        /** op 载荷写回值树用：一律拆一层，INSTANCE 载荷还原成裸实例叶子。 */
        static Object leafValue(Object v) {
            return v instanceof DataItem ? ((DataItem) v).getData() : v;
        }

        static void diffAt(DataTypeRegistry types, List<Object> path,
                           Object old, Object next, List<Oplog> out) {
            if (old == next) return;
            if (old instanceof clojure.lang.IPersistentMap
                    && next instanceof clojure.lang.IPersistentMap) {
                Set<Object> keys = new LinkedHashSet<>();
                for (ISeq s = RT.seq(old); s != null; s = s.next())
                    keys.add(((MapEntry) s.first()).getKey());
                for (ISeq s = RT.seq(next); s != null; s = s.next())
                    keys.add(((MapEntry) s.first()).getKey());
                for (Object k : keys) {
                    List<Object> p = conj(path, k);
                    boolean ho = hasKey(old, k), hn = hasKey(next, k);
                    if (ho && hn) diffAt(types, p, RT.get(old, k), RT.get(next, k), out);
                    else if (hn) out.add(Oplog.insert(p, DataItem.wrap(types, RT.get(next, k))));
                    else out.add(Oplog.delete(p, DataItem.wrap(types, RT.get(old, k))));
                }
            } else if (old instanceof IPersistentVector && next instanceof IPersistentVector) {
                int no = RT.count(old), nn = RT.count(next);
                for (int i = 0; i < Math.max(no, nn); i++) {
                    List<Object> p = conj(path, (long) i);
                    boolean ho = i < no, hn = i < nn;
                    if (ho && hn) diffAt(types, p, RT.nth(old, i), RT.nth(next, i), out);
                    else if (hn) out.add(Oplog.insert(p, DataItem.wrap(types, RT.nth(next, i))));
                    else out.add(Oplog.delete(p, DataItem.wrap(types, RT.nth(old, i))));
                }
            } else {
                out.add(Oplog.replace(path, DataItem.wrap(types, old),
                        DataItem.wrap(types, next)));
            }
        }

        static boolean hasKey(Object m, Object k) {
            for (ISeq s = RT.seq(m); s != null; s = s.next())
                if (((MapEntry) s.first()).getKey().equals(k)) return true;
            return false;
        }

        static List<Object> conj(List<Object> p, Object k) {
            List<Object> q = new ArrayList<>(p);
            q.add(k);
            return q;
        }

        static DataItem applyOps(List<Oplog> ops, boolean fwd, DataItem base) {
            List<Oplog> sorted = new ArrayList<>(ops);
            Collections.sort(sorted, new Comparator<Oplog>() {
                @Override public int compare(Oplog a, Oplog b) { return compareOps(a, b); }
            });
            Object tree = rootValue(base);
            if (fwd) {
                for (Oplog op : sorted) tree = applyOp(tree, op, true);
            } else {
                for (int i = sorted.size() - 1; i >= 0; i--)
                    tree = applyOp(tree, sorted.get(i), false);
            }
            return DataItem.wrap(TYPES, tree);
        }

        static Object applyOp(Object tree, Oplog op, boolean fwd) {
            List<Object> p = new ArrayList<>(op.getPath());
            switch (op.getKind()) {
                case INSERT:
                    return fwd ? setAt(tree, p, leafValue(op.getNewItem()))
                            : dissocAt(tree, p);
                case DELETE:
                    return fwd ? dissocAt(tree, p)
                            : setAt(tree, p, leafValue(op.getOldItem()));
                case REPLACE:
                    return setAt(tree, p,
                            leafValue(fwd ? op.getNewItem() : op.getOldItem()));
                default:
                    throw new IllegalStateException("JUnit 桩不产生 DIFF op");
            }
        }

        static Object setAt(Object tree, List<Object> p, Object value) {
            return p.isEmpty() ? value : assocIn(tree, p, 0, value);
        }

        static Object assocIn(Object tree, List<Object> p, int i, Object value) {
            if (i == p.size()) return value;
            Object k = p.get(i);
            Object child = tree == null ? null : RT.get(tree, k);
            Object sub = assocIn(child, p, i + 1, value);
            Object target = tree == null
                    ? (k instanceof Number ? PersistentVector.EMPTY : PersistentArrayMap.EMPTY)
                    : tree;
            if (target instanceof IPersistentVector && k instanceof Number) {
                int n = ((Number) k).intValue();
                while (RT.count(target) < n)
                    target = RT.assoc(target, RT.count(target), null);
            }
            return RT.assoc(target, k, sub);
        }

        static Object dissocAt(Object tree, List<Object> p) {
            List<Object> pp = p.subList(0, p.size() - 1);
            Object k = p.get(p.size() - 1);
            Object parent = pp.isEmpty() ? tree : getIn(tree, pp);
            Object changed;
            if (parent instanceof IPersistentVector && k instanceof Number) {
                changed = vecRemove((IPersistentVector) parent, ((Number) k).intValue());
            } else {
                changed = ((clojure.lang.IPersistentMap) parent).without(k);
            }
            return pp.isEmpty() ? changed : assocIn(tree, pp, 0, changed);
        }

        static Object getIn(Object tree, List<Object> p) {
            Object cur = tree;
            for (Object k : p) cur = cur == null ? null : RT.get(cur, k);
            return cur;
        }

        static Object vecRemove(IPersistentVector v, int i) {
            Object out = PersistentVector.EMPTY;
            for (int j = 0; j < RT.count(v); j++)
                if (j != i) out = RT.assoc(out, RT.count(out), RT.nth(v, j));
            return out;
        }

        static int compareOps(Oplog a, Oplog b) {
            List<Object> pa = new ArrayList<>(a.getPath()), pb = new ArrayList<>(b.getPath());
            int d = Integer.compare(pa.size(), pb.size());
            if (d != 0) return d;
            int c = Integer.compare(category(a), category(b));
            if (c != 0) return c;
            int r = cmpPath(pa, pb);
            return category(a) == 0 ? -r : r;
        }

        static int category(Oplog op) {
            switch (op.getKind()) {
                case DELETE: return 0;
                case INSERT: return 2;
                default: return 1;
            }
        }

        static int cmpPath(List<Object> p, List<Object> q) {
            int n = Math.min(p.size(), q.size());
            for (int i = 0; i < n; i++) {
                int c = String.valueOf(p.get(i)).compareTo(String.valueOf(q.get(i)));
                if (c != 0) return c;
            }
            return Integer.compare(p.size(), q.size());
        }
    }

    /** 夹具内部便利：交给 {@link JavaDiffKernel} 的纯 Java 应用器。 */
    static final class JavaDiffSpec {
        static DataItem applyOps(List<Oplog> ops, boolean forward, DataItem base) {
            return JavaDiffKernel.applyOps(ops, forward, base);
        }
    }

    // ──────────────────────── 内存 DBManager ────────────────────────

    static final class St {
        volatile DataItem current;
        volatile DBSnapshotPointer head;
        CheckpointId checkpoint = CP0;
        final List<CommitRec> commits = new ArrayList<>();
        final List<CheckpointId> checkpoints = new ArrayList<>();
        final AtomicInteger stateCalls = new AtomicInteger();
        final AtomicInteger diffCalls = new AtomicInteger();
        final AtomicInteger statsCalls = new AtomicInteger();
        final AtomicInteger commitCalls = new AtomicInteger();
        final AtomicInteger checkpointCalls = new AtomicInteger();
        final AtomicInteger compactCalls = new AtomicInteger();
        final AtomicInteger mergeCalls = new AtomicInteger();
        final AtomicInteger mergeBranchCalls = new AtomicInteger();
        volatile boolean failCommit;
        volatile boolean failDiff;
        volatile boolean failState;
        volatile DBLogMeta lastMeta;
        volatile DBLog lastLog;

        St(DataItem seed) {
            current = seed;
            head = DBSnapshotPointer.reliable(CP0, new CommitId(0L), "root-sha");
            checkpoints.add(CP0);
        }
    }

    static final class CommitRec {
        final DBSnapshotPointer pointer;
        final DBSnapshotPointer parent;
        final List<Oplog> ops;
        final DBLog log;
        CommitRec(DBSnapshotPointer pointer, DBSnapshotPointer parent,
                  List<Oplog> ops, DBLog log) {
            this.pointer = pointer; this.parent = parent;
            this.ops = ops; this.log = log;
        }
    }

    /** 19 个方法的一份内存履约；所有计数线程安全，供并发/压力测试断言。 */
    static final class FakeDBManager implements DBManager {
        final ConcurrentHashMap<Keyword, St> states = new ConcurrentHashMap<>();
        /** 注入的全图摘要：为 null 时给一份干净报告。 */
        volatile DBVerifyReport report;
        volatile int recoverCalls;
        volatile int purgeCalls;
        volatile Set<DBCorruptReason> acceptedReasons;
        /** 上一次 bootstrap 落点，供「距离 HEAD 最近完好祖先」回归断言。 */
        volatile DBSnapshotPointer lastRecoverTarget;

        synchronized St st(Keyword id) {
            St s = states.get(id);
            if (s == null) {
                s = new St(emptyMap());
                states.put(id, s);
            }
            return s;
        }

        private DBLog makeLog(DBLog.Kind kind, DBSnapshotPointer p, DBLogMeta meta) {
            return DBLog.builder().pointer(p).kind(kind)
                    .meta(meta == null ? DBLogMeta.empty() : meta).build();
        }

        private Result<DBCompactResult> compact(Keyword id) {
            St s = st(id);
            s.compactCalls.incrementAndGet();
            return Result.success(new DBCompactResult(0L, s.head,
                    DBSnapshotPointer.memoryCheckpoint(s.checkpoint),
                    makeLog(DBLog.Kind.COMPACT, s.head, DBLogMeta.empty())));
        }

        @Override public Result<DBDefineResult> define(DBSpec spec) { return Result.success(new DBDefineResult()); }

        @Override public Result<DBSpecResult> spec(Keyword id) {
            return Result.success(new DBSpecResult(new DBSpec(id, TYPES, emptyMap())));
        }

        @Override public Result<DBStateResult> state(Keyword id) {
            St s = st(id);
            s.stateCalls.incrementAndGet();
            if (s.failState) return Result.failure(new IllegalStateException("injected state"));
            return Result.success(new DBStateResult(s.current, s.head));
        }

        @Override public Result<DBDiffResult> diff(Keyword id, DBSnapshotPointer from,
                                          DBSnapshotPointer to) {
            St s = st(id);
            s.diffCalls.incrementAndGet();
            if (s.failDiff) return Result.failure(new IllegalStateException("injected diff"));
            List<DataDiff<DataItem>> steps = new ArrayList<>();
            List<List<Object>> touched = new ArrayList<>();
            List<CommitRec> snapshot;
            synchronized (s) { snapshot = new ArrayList<>(s.commits); }
            for (CommitRec r : snapshot) {
                steps.add(DataDiff.create(
                        t -> JavaDiffSpec.applyOps(r.ops, true, t),
                        t -> JavaDiffSpec.applyOps(r.ops, false, t)));
                for (Oplog op : r.ops) touched.add(op.getPath());
            }
            return Result.success(new DBDiffResult(new DBDiffSequence(from, to, steps, touched)));
        }

        @Override public Result<DBStatsResult> pathStats(Keyword id, DBSnapshotPointer from,
                                                DBSnapshotPointer to) {
            St s = st(id);
            s.statsCalls.incrementAndGet();
            return Result.success(new DBStatsResult(new DBStats(s.commits.size(), 0L, 0L, 0L, 1L)));
        }

        @Override public Result<DBCommitResult> commit(Keyword id, DBSnapshotPointer parent,
                                               DatabaseDiff diff, DBLogMeta meta) {
            // 履约面编码出口：ops 只在这里从接口取出（DatabaseDiff 是 DataItemDiff 子类型）
            List<Oplog> ops = diff.getOps();
            // 消费终端履约：写盘等价动作完成（含失败）后归还 Session 交接的那份
            Set<IDataOwnship> creds = DataOwnship.credentialsOf(ops);
            try {
                return commitBody(id, parent, diff, meta, ops);
            } finally {
                DataOwnship.releaseAll(creds);
            }
        }

        private Result<DBCommitResult> commitBody(Keyword id, DBSnapshotPointer parent,
                                          DatabaseDiff diff, DBLogMeta meta,
                                          List<Oplog> ops) {
            St s = st(id);
            s.commitCalls.incrementAndGet();
            s.lastMeta = meta;
            if (s.failCommit) return Result.failure(new IllegalStateException("injected commit"));
            synchronized (s) {
                CheckpointId cp = parent == null ? s.checkpoint : parent.getCheckpoint();
                int n = s.commits.size() + 1;
                DBSnapshotPointer p = DBSnapshotPointer.reliable(cp, new CommitId(n), "sha-" + n);
                s.current = JavaDiffSpec.applyOps(ops, true, s.current);
                s.head = p;
                DBLog log = makeLog(DBLog.Kind.COMMIT, p, meta);
                s.lastLog = log;
                s.commits.add(new CommitRec(p, parent, new ArrayList<>(ops), log));
                return Result.success(new DBCommitResult(p, log));
            }
        }

        @Override public Result<DBCheckpointResult> checkpoint(Keyword id, DBSnapshotPointer base,
                                                       DBLogMeta meta) {
            St s = st(id);
            s.checkpointCalls.incrementAndGet();
            if (meta == null || !meta.hasMessage()) {
                return Result.failure(new IllegalArgumentException("CHECKPOINT 必须有 message"));
            }
            synchronized (s) {
                CheckpointId cp = new CheckpointId(
                        s.checkpoint.getIdNumber() + 1, base);
                s.checkpoint = cp;
                s.checkpoints.add(cp);
                s.head = DBSnapshotPointer.reliableCheckpoint(cp, "cp-sha-" + cp.getIdNumber());
                DBLog log = makeLog(DBLog.Kind.CHECKPOINT, s.head, meta);
                s.lastLog = log;
                s.commits.clear();
                return Result.success(new DBCheckpointResult(cp, s.head, log));
            }
        }

        @Override public Result<DBHeadResult> head(Keyword id, DBSnapshotPointer target) {
            St s = st(id);
            synchronized (s) {
                s.head = target;
                // 权威态按目标节点重算：seed + 该节点之前的 commit 序列
                long n = target.getCommit() == null ? 0L
                        : target.getCommit().getIdNumber();
                DataItem cur = emptyMap();
                for (CommitRec r : s.commits) {
                    if (r.pointer.getCommit().getIdNumber() <= n) {
                        cur = JavaDiffSpec.applyOps(r.ops, true, cur);
                    }
                }
                s.current = cur;
            }
            return Result.success(new DBHeadResult(target, makeLog(DBLog.Kind.HEAD, target, DBLogMeta.empty())));
        }

        @Override public Result<DBCompactResult> discardCheckpointSubtree(
                Keyword id, DBSnapshotPointer checkpoint) { return compact(id); }
        @Override public Result<DBCompactResult> linearizeHistory(Keyword id) { return compact(id); }
        @Override public Result<DBCompactResult> foldHistory(Keyword id) { return compact(id); }
        @Override public Result<DBCompactResult> discardBeforeHead(Keyword id) { return compact(id); }
        @Override public Result<DBCompactResult> discardBeforeHeadCheckpoint(Keyword id) { return compact(id); }
        @Override public Result<DBCompactResult> rebuildHeadCheckpoint(Keyword id) { return compact(id); }
        @Override public Result<DBCompactResult> mergeCommits(
                Keyword id, DBSnapshotPointer from, DBSnapshotPointer to) {
            st(id).mergeCalls.incrementAndGet();
            return compact(id);
        }
        @Override public Result<DBCompactResult> moveCheckpoint(
                Keyword id, DBSnapshotPointer checkpoint, long offset) { return compact(id); }
        @Override public Result<DBCompactResult> discardCheckpointCommits(
                Keyword id, DBSnapshotPointer checkpoint) { return compact(id); }
        @Override public Result<DBCompactResult> detachCheckpointOrigin(
                Keyword id, DBSnapshotPointer checkpoint) { return compact(id); }

        @Override public Result<DBHistoryResult> history(Keyword id) {
            St s = st(id);
            List<DBCommitNode> nodes = new ArrayList<>();
            synchronized (s) {
                for (CommitRec r : s.commits) {
                    CommitId parent = r.parent == null ? null : r.parent.getCommit();
                    nodes.add(new DBCommitNode(r.pointer.getCheckpoint(),
                            r.pointer.getCommit(), parent, r.pointer.getSha()));
                }
                return Result.success(new DBHistoryResult(new DBHistoryForest(
                        new ArrayList<>(s.checkpoints), nodes, s.head)));
            }
        }

        @Override public Result<DBVerifyReport> verify(Keyword id) {
            DBVerifyReport r = report;
            if (r == null) {
                St s = st(id);
                r = new DBVerifyReport(id,
                        Collections.singletonList(new DBNodeStatus(DBNodeStatus.Kind.HEAD,
                                "head", -1L, -1L, true, null, true, true, true, false,
                                "HEAD pointer")),
                        Collections.singletonList(s.head), s.head);
            }
            return Result.success(r);
        }

        @Override public Result<DBRecoverResult> recover(Keyword id,
                DBSnapshotPointer target, Set<DBCorruptReason> accepted) {
            recoverCalls++;
            acceptedReasons = accepted;
            lastRecoverTarget = target;
            DBVerifyReport r = report;
            if (r != null) {
                Set<DBCorruptReason> actual = new LinkedHashSet<>();
                for (DBNodeStatus n : r.getNodes())
                    if (!n.isOk() && n.getReason() != null) actual.add(n.getReason());
                if (!accepted.containsAll(actual)
                        || accepted.contains(DBCorruptReason.LAYOUT_UNSUPPORTED)) {
                    return Result.failure(new IllegalStateException("accepted reasons mismatch"));
                }
            }
            St s = st(id);
            s.head = target;
            s.failState = false;      // 自愈后 state 可成功，等价于 HEAD 重写完成
            return Result.success(new DBRecoverResult(s.head, target, accepted, 0, "",
                    makeLog(DBLog.Kind.HEAD, target, DBLogMeta.empty())));
        }

        @Override public Result<DBMergeResult> merge(Keyword id,
                DBSnapshotPointer other, DBLogMeta meta) {
            St s = st(id);
            s.mergeBranchCalls.incrementAndGet();
            return Result.success(new DBMergeResult(s.head, s.head, other,
                    Collections.<Keyword>emptySet(),
                    makeLog(DBLog.Kind.COMPACT, s.head, meta)));
        }

        /** 协作段第一批：absorb / land 夹具桩，行为与 VfsDBManager 接线一致。 */
        @Override public Result<DBAbsorbResult> absorb(Keyword id, DBBundle bundle) {
            // 声明视图刷新摘要必须透传 bundle，与 VfsDBManager.absorb 同口径：
            // DBCollab.pull 取 want 与 DBCollabTest 验收都依赖它，不能写死空集。
            return Result.success(new DBAbsorbResult(bundle.getNodes().size(), 0L,
                    bundle.getDeclaredRefs(),
                    makeLog(DBLog.Kind.COMPACT, st(id).head, DBLogMeta.empty())));
        }

        @Override public Result<DBLandResult> land(Keyword id,
                DBSnapshotPointer parent, DatabaseDiff diff, DBLogMeta meta) {
            St s = st(id);
            return Result.success(new DBLandResult(s.head, parent, s.head,
                    Collections.<DBSnapshotPointer, DBSnapshotPointer>emptyMap(),
                    makeLog(DBLog.Kind.COMPACT, s.head, meta)));
        }

        @Override public Result<DBPurgeResult> purgeCorrupt(Keyword id) {
            purgeCalls++;
            return Result.success(new DBPurgeResult(0, 0, 0, 0,
                    makeLog(DBLog.Kind.COMPACT, st(id).head, DBLogMeta.empty())));
        }
    }
}
