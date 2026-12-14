package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JUnit 5 测试夹具（仅存在于测试源，不进 core/java 契约树）。
 *
 * <p>纯 Java 自洽，不加载 Clojure 命名空间：{@link JavaDiffSpec} 是
 * {@link Databases.DatabaseDiffSpec} 的一份结构 diff 实现，
 * {@link FakeDBManager} 是 {@link DBManager} 18 个方法的一份内存履约实现。
 * 两者都只实现够用的语义，不复制 Clojure 逻辑内核。
 */
final class DBTestSupport {

    private DBTestSupport() {}

    static final DataTypeRegistry TYPES =
            new DataTypeRegistry(Collections.emptyList());
    static final JavaDiffSpec SPEC = new JavaDiffSpec();
    private static final CheckpointId CP0 = new CheckpointId(0L);
    private static volatile boolean installed;
    private static final AtomicInteger SEQ = new AtomicInteger();

    static Keyword dbid(String name) {
        return Keyword.intern("junit." + name + "." + SEQ.incrementAndGet());
    }

    /** 一次性的全局装配：DBManager 显式 install + 纯 Java diff SPI 注入。 */
    static synchronized void install() {
        if (installed) return;
        Databases.setDatabaseDiffSpec(SPEC);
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

    static DBSession session(Keyword id) { return Databases.createSession(id); }

    /** 顶层值树：一个 MAP 型 DataItem，子项为 EDN_SCALAR 叶子。 */
    static DataItem map(Object... kv) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], DataItem.scalar(kv[i + 1]));
        }
        return DataItem.map(m);
    }

    static DataItem emptyMap() { return DataItem.map(new LinkedHashMap<String, Object>()); }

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

    // ──────────────────────── 纯 Java 结构 diff SPI ────────────────────────

    /**
     * 只做一层 map 的结构 diff：逐键产出 REPLACE op，路径为 [key]。
     * SPI 只有 diff(old, next) 一个方法；返回的 {@link DatabaseDiff} 把 ops
     * 包装在接口后面，提供 apply / inverse / getOps / isEmpty。
     */
    static final class JavaDiffSpec implements Databases.DatabaseDiffSpec {
        @Override
        public DataItemDiff diff(DataTypeRegistry types, DataItem old, DataItem next) {
            // types 由 SPI 签名要求；纯结构 diff 不依赖类型集
            return new StructDiff(diffOps(types, old, next));
        }

        /** 求封闭 ops 序列；StructDiff.apply/inverse 都据此单步应用。 */
        static List<Oplog> diffOps(DataTypeRegistry types, DataItem old, DataItem next) {
            Map<?, ?> om = asMap(old), nm = asMap(next);
            List<Oplog> ops = new ArrayList<>();
            LinkedHashMap<Object, Object> keys = new LinkedHashMap<>();
            for (Object k : om.keySet()) keys.put(k, k);
            for (Object k : nm.keySet()) keys.put(k, k);
            for (Object k : keys.keySet()) {
                Object a = om.get(k), b = nm.get(k);
                if (same(a, b)) continue;
                List<Object> path = Collections.singletonList(k);
                if (a == null) ops.add(Oplog.insert(path, (DataItem) b));
                else if (b == null) ops.add(Oplog.delete(path, (DataItem) a));
                else ops.add(Oplog.replace(path, (DataItem) a, (DataItem) b));
            }
            return ops;
        }

        /** ops 的包装：DataItemDiff 接口表达，不把裸列表当跨桥 API。 */
        static final class StructDiff implements DatabaseDiff {
            private final List<Oplog> ops;
            StructDiff(List<Oplog> ops) { this.ops = ops; }
            @Override public DataItem apply(DataItem base) { return applyOps(ops, true, base); }
            @Override public DataItemDiff inverse() { return new BackwardDiff(ops); }
            @Override public List<Oplog> getOps() { return ops; }
            @Override public boolean isEmpty() { return ops.isEmpty(); }
        }

        private static final class BackwardDiff implements DataItemDiff {
            private final List<Oplog> ops;
            BackwardDiff(List<Oplog> ops) { this.ops = ops; }
            @Override public DataItem apply(DataItem base) { return applyOps(ops, false, base); }
            @Override public DataItemDiff inverse() { return new StructDiff(ops); }
            @Override public List<Oplog> getOps() { return ops; }
            @Override public boolean isEmpty() { return ops.isEmpty(); }
        }

        static DataItem applyOps(List<Oplog> ops, boolean forward, DataItem base) {
            LinkedHashMap<Object, Object> m = new LinkedHashMap<>(asMap(base));
            List<Oplog> ordered = new ArrayList<>(ops);
            if (!forward) Collections.reverse(ordered);
            for (Oplog op : ordered) {
                DataItem replacement = forward ? op.getNewItem() : op.getOldItem();
                if (op.getPath().isEmpty()) {
                    return replacement == null ? emptyMap() : replacement;
                }
                Object k = op.getPath().get(0);
                switch (op.getKind()) {
                    case INSERT:
                        if (forward) m.put(k, op.getNewItem()); else m.remove(k);
                        break;
                    case DELETE:
                        if (forward) m.remove(k); else m.put(k, op.getOldItem());
                        break;
                    case REPLACE:
                        m.put(k, replacement);
                        break;
                    default:
                        throw new IllegalStateException("夹具不支持 DIFF op");
                }
            }
            return DataItem.map(m);
        }

        private static Map<?, ?> asMap(DataItem i) {
            return (Map<?, ?>) i.getData();
        }

        private static boolean same(Object a, Object b) {
            if (a == b) return true;
            if (a == null || b == null) return false;
            if (a instanceof DataItem && b instanceof DataItem) {
                DataItem x = (DataItem) a, y = (DataItem) b;
                return x.getKind() == y.getKind() && same(x.getData(), y.getData());
            }
            return Objects.equals(a, b);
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

    /** 18 个方法的一份内存履约；所有计数线程安全，供并发/压力测试断言。 */
    static final class FakeDBManager implements DBManager {
        final ConcurrentHashMap<Keyword, St> states = new ConcurrentHashMap<>();

        synchronized St st(Keyword id) {
            St s = states.get(id);
            if (s == null) {
                s = new St(emptyMap());
                states.put(id, s);
            }
            return s;
        }

        private DBLog makeLog(DBLog.Kind kind, DBSnapshotPointer p, DBLogMeta meta) {
            return DBLog.V1.builder().pointer(p).kind(kind)
                    .meta(meta == null ? DBLogMeta.empty() : meta).build();
        }

        private DBCompactResult compact(Keyword id) {
            St s = st(id);
            s.compactCalls.incrementAndGet();
            return DBCompactResult.ok(0L, s.head,
                    DBSnapshotPointer.memoryCheckpoint(s.checkpoint),
                    makeLog(DBLog.Kind.COMPACT, s.head, DBLogMeta.empty()));
        }

        @Override public DBDefineResult define(DBSpec spec) { return DBDefineResult.ok(); }

        @Override public DBSpecResult spec(Keyword id) {
            return DBSpecResult.ok(new DBSpec(id, TYPES, emptyMap()));
        }

        @Override public DBStateResult state(Keyword id) {
            St s = st(id);
            s.stateCalls.incrementAndGet();
            if (s.failState) return DBStateResult.fail(new IllegalStateException("injected state"));
            return DBStateResult.ok(s.current, s.head);
        }

        @Override public DBDiffResult diff(Keyword id, DBSnapshotPointer from,
                                          DBSnapshotPointer to) {
            St s = st(id);
            s.diffCalls.incrementAndGet();
            if (s.failDiff) return DBDiffResult.fail(new IllegalStateException("injected diff"));
            List<DataDiff<DataItem>> steps = new ArrayList<>();
            List<List<Object>> touched = new ArrayList<>();
            List<CommitRec> snapshot;
            synchronized (s) { snapshot = new ArrayList<>(s.commits); }
            for (CommitRec r : snapshot) {
                steps.add(new DataDiff<>(
                        t -> JavaDiffSpec.applyOps(r.ops, true, t),
                        t -> JavaDiffSpec.applyOps(r.ops, false, t)));
                for (Oplog op : r.ops) touched.add(op.getPath());
            }
            return DBDiffResult.ok(new DBDiffSequence(from, to, steps, touched));
        }

        @Override public DBStatsResult pathStats(Keyword id, DBSnapshotPointer from,
                                                DBSnapshotPointer to) {
            St s = st(id);
            s.statsCalls.incrementAndGet();
            return DBStatsResult.ok(new DBStats(s.commits.size(), 0L, 0L, 0L, 1L));
        }

        @Override public DBCommitResult commit(Keyword id, DBSnapshotPointer parent,
                                               DatabaseDiff diff, DBLogMeta meta) {
            // 履约面编码出口：ops 只在这里从 DataItemDiff 接口取出
            List<Oplog> ops = diff.getOps();
            St s = st(id);
            s.commitCalls.incrementAndGet();
            s.lastMeta = meta;
            if (s.failCommit) return DBCommitResult.fail(new IllegalStateException("injected commit"));
            synchronized (s) {
                CheckpointId cp = parent == null ? s.checkpoint : parent.getCheckpoint();
                int n = s.commits.size() + 1;
                DBSnapshotPointer p = DBSnapshotPointer.reliable(cp, new CommitId(n), "sha-" + n);
                s.current = JavaDiffSpec.applyOps(ops, true, s.current);
                s.head = p;
                DBLog log = makeLog(DBLog.Kind.COMMIT, p, meta);
                s.lastLog = log;
                s.commits.add(new CommitRec(p, parent, new ArrayList<>(ops), log));
                return DBCommitResult.ok(p, log);
            }
        }

        @Override public DBCheckpointResult checkpoint(Keyword id, DBSnapshotPointer base,
                                                       DBLogMeta meta) {
            St s = st(id);
            s.checkpointCalls.incrementAndGet();
            if (meta == null || !meta.hasMessage()) {
                return DBCheckpointResult.fail(new IllegalArgumentException("CHECKPOINT 必须有 message"));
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
                return DBCheckpointResult.ok(cp, s.head, log);
            }
        }

        @Override public DBHeadResult head(Keyword id, DBSnapshotPointer target) {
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
            return DBHeadResult.ok(target, makeLog(DBLog.Kind.HEAD, target, DBLogMeta.empty()));
        }

        @Override public DBCompactResult discardCheckpointSubtree(
                Keyword id, DBSnapshotPointer checkpoint) { return compact(id); }
        @Override public DBCompactResult linearizeHistory(Keyword id) { return compact(id); }
        @Override public DBCompactResult foldHistory(Keyword id) { return compact(id); }
        @Override public DBCompactResult discardBeforeHead(Keyword id) { return compact(id); }
        @Override public DBCompactResult discardBeforeHeadCheckpoint(Keyword id) { return compact(id); }
        @Override public DBCompactResult rebuildHeadCheckpoint(Keyword id) { return compact(id); }
        @Override public DBCompactResult mergeCommits(
                Keyword id, DBSnapshotPointer from, DBSnapshotPointer to) {
            st(id).mergeCalls.incrementAndGet();
            return compact(id);
        }
        @Override public DBCompactResult moveCheckpoint(
                Keyword id, DBSnapshotPointer checkpoint, long offset) { return compact(id); }
        @Override public DBCompactResult discardCheckpointCommits(
                Keyword id, DBSnapshotPointer checkpoint) { return compact(id); }

        @Override public DBHistoryResult history(Keyword id) {
            St s = st(id);
            List<DBCommitNode> nodes = new ArrayList<>();
            synchronized (s) {
                for (CommitRec r : s.commits) {
                    CommitId parent = r.parent == null ? null : r.parent.getCommit();
                    nodes.add(new DBCommitNode(r.pointer.getCheckpoint(),
                            r.pointer.getCommit(), parent,
                            new DataDiff<>(
                                    t -> JavaDiffSpec.applyOps(r.ops, true, t),
                                    t -> JavaDiffSpec.applyOps(r.ops, false, t)),
                            r.pointer.getSha()));
                }
                return DBHistoryResult.ok(new DBHistoryForest(
                        new ArrayList<>(s.checkpoints), nodes, s.head));
            }
        }
    }
}
