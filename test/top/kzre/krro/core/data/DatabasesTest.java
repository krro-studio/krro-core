package top.kzre.krro.core.data;

import clojure.lang.Keyword;
import top.kzre.krro.core.util.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static top.kzre.krro.core.data.DBTestSupport.*;

/**
 * Databases 正确性测试：唯一门面、install / SPI 回退、RT 注入的 diff SPI，
 * 以及 get() 不对外暴露、用户唯一入口是 Session。
 */
@Execution(ExecutionMode.SAME_THREAD)
class DatabasesTest {

    private final List<DBSession> opened = new ArrayList<>();

    @BeforeAll static void setUp() { install(); }

    @AfterEach void tearDown() {
        for (DBSession s : opened) s.close();
        opened.clear();
    }

    /** 两类凭据 + 身份去重 + 差集：所有权履约为释放时间点提供的唯一工具。 */
    @Test void dataOwnshipCollectsBothKindsByIdentity() {
        Box inst = new Box();                       // INSTANCE 实例数据
        OwnedDiff patch = new OwnedDiff();          // IDiff 差分数据（载荷自身是凭据）
        IDiff<DataItem> id = t -> t;
        List<Oplog> ops = new ArrayList<>();
        ops.add(Oplog.insert(
                Collections.singletonList("a"),
                DataItem.instance(inst)));
        ops.add(Oplog.replace(
                Collections.singletonList("b"),
                DataItem.instance(inst),           // 同一凭据出现在多个 op
                DataItem.scalar(1L)));
        DataDiff<DataItem> dd = DataDiff.create(id, patch);   // undo 载荷是另一份凭据
        java.util.Set<IDataOwnship> creds = DataOwnship.credentialsOf(ops);
        creds.addAll(DataOwnship.credentialsOf(dd));
        assertEquals(2, creds.size(), "按对象身份去重：inst 出现两次只算一份");
        assertTrue(creds.contains(inst) && creds.contains(patch));
        // 复合 diff 携带底层凭据：淘汰复合体一次归还全部
        DataDiff<DataItem> composite = DataDiff.create(id, dd::apply, creds);
        java.util.Set<IDataOwnship> carried = composite.getCredentials();
        assertNotNull(carried, "复合 diff 必须携带底层凭据");
        assertEquals(2, carried.size());
        assertEquals(2, DataOwnship.credentialsOf(composite).size());
        // minus 是身份判据的差集，供 CAS 账本释放
        java.util.Set<IDataOwnship> onlyInst = DataOwnship.newSet();
        onlyInst.add(inst);
        java.util.Set<IDataOwnship> onlyPatch = DataOwnship.minus(creds, onlyInst);
        assertEquals(1, onlyPatch.size());
        assertTrue(onlyPatch.contains(patch));
        // 空 diff 不是所有权单位
        assertTrue(DataOwnship.credentialsOf(DataDiff.empty()).isEmpty());
    }

    /** 账本随内存态 CAS 替换；差集恰好是「diff 丢弃 + 缓存淘汰」那批凭据。 */
    @Test void ownershipLedgerTracksOnlyCredentialDifferences() {
        Box kept = new Box(), dropped = new Box(), cached = new Box();
        java.util.Set<IDataOwnship> before = DataOwnship.newSet();
        before.add(kept);
        before.add(dropped);
        before.add(cached);
        java.util.Set<IDataOwnship> after = DataOwnship.newSet();
        after.add(kept);
        DBMemoryState s0 = new DBMemoryState(DataItem.scalar(0L),
                DBSnapshotPointer.memoryCheckpoint(new CheckpointId(0L)),
                Collections.emptyMap(), before);
        DBMemoryState s1 = s0.at(DataItem.scalar(1L), s0.getPointer(),
                Collections.emptyMap(), after);
        assertEquals(3, s0.getCredentials().size());
        assertEquals(1, s1.getCredentials().size());
        assertEquals(2, DataOwnship.minus(s0.getCredentials(), s1.getCredentials()).size());
        // 归还差集：kept 仍存活，dropped / cached 各自 onRelease 恰好一次
        DataOwnship.releaseAll(DataOwnship.minus(s0.getCredentials(), s1.getCredentials()));
        assertFalse(kept.isReleased());
        assertTrue(dropped.isReleased() && cached.isReleased());
        assertEquals(1, dropped.freed.get());
        assertEquals(1, cached.freed.get());
        // withPointer 只换指针、账本原样保留，不触发任何释放
        assertEquals(1, s1.withPointer(s1.getPointer()).getCredentials().size());
    }

    @Test void installWritesOnceAndGetAlwaysReturnsThatInstance() {
        DBManager m = Databases.get();
        assertInstanceOf(FakeDBManager.class, m);
        assertSame(m, Databases.get(), "缓存优先，不重复走 SPI");
        assertThrows(IllegalStateException.class,
                () -> Databases.install(new FakeDBManager()),
                "重复 install 明确报错，不静默替换");
    }

    @Test void getIsPackagePrivateAndSessionIsTheOnlyUserEntry() throws Exception {
        // get() 只在同包装配 / 测试基础设施内可见，Clojure 与用户代码拿不到
        java.lang.reflect.Method g = Databases.class.getDeclaredMethod("get");
        assertFalse(java.lang.reflect.Modifier.isPublic(g.getModifiers()),
                "get() 不对外暴露：DBManager 是存储层，运行时权威在 Session");
        assertTrue(java.lang.reflect.Modifier.isStatic(g.getModifiers()));
        assertEquals(DBManager.class, g.getReturnType());
        // 用户必须总是通过 Session 操作：定义元数据也由 Session 自己给
        assertNotNull(DBSession.class.getMethod("getSpec"));

        Keyword id = dbid("manual");
        DBSession s = session(id);
        opened.add(s);
        assertSame(manager().spec(id).getValue().get().getSpec().getTypes(),
                s.getSpec().getTypes());
        s.setAutoPrune(false);
        assertTrue(s.commit(map("a", 1L)).isSuccess());
        drain(s);

        // 历史整理由 Session 的配置驱动（autoPrune → 基元 7），不绕去存储层
        s.setAutoPrune(true);
        s.setMaxDiffCacheSize(1);
        // 近似启发式：第一次开窗口只记起点、不融并；下一次提交才达标
        assertTrue(s.commit(map("a", 2L)).isSuccess());
        drain(s);
        assertTrue(s.commit(map("a", 3L)).isSuccess());
        drain(s);
        assertTrue(manager().st(id).mergeCalls.get() >= 1);
        // 压缩不动判据窗口：窗口是关于演化的历史事实
        assertEquals(DBPathStatus.UNCHANGED, s.pathChanged(Collections.singletonList("a"), s.head()));
    }

    /** 全权代理：必要方法收回 DBSession，返回资源的方法仍不外露。 */
    @Test void sessionExposesNecessaryMethodsButNotResourceQueries() throws Exception {
        // 没有装饰代理入口，也没有真实存储层句柄
        assertEquals(0, (int) java.util.Arrays.stream(DBSession.class.getMethods())
                .filter(m -> m.getName().equals("getManager")).count());
        java.util.Set<String> names = new java.util.HashSet<>();
        for (java.lang.reflect.Method m : DBSession.class.getMethods()) {
            names.add(m.getName());
            assertTrue(m.getReturnType().equals(DBPathStatus.class)
                            || m.getReturnType().getName().startsWith("top.kzre.krro.core.util.Result")
                            || m.getReturnType().isPrimitive()
                            || m.getReturnType().equals(void.class)
                            || m.getReturnType().equals(DBSpec.class)
                            || m.getReturnType().equals(DBSnapshotPointer.class)
                            || m.getReturnType().equals(DBMemoryState.class)
                            || m.getReturnType().getName().startsWith("java."),
                    m.getName() + " 不应返回存储层句柄");
        }
        // 11 个必要方法在接口上，且一律不带 dbid
        String[] necessary = {"define", "moveHead", "discardCheckpointSubtree",
                "linearizeHistory", "foldHistory", "discardBeforeHead",
                "discardBeforeHeadCheckpoint", "rebuildHeadCheckpoint",
                "mergeCommits", "moveCheckpoint", "discardCheckpointCommits"};
        for (String name : necessary) {
            assertTrue(names.contains(name), "DBSession 必须重新暴露 " + name);
            for (java.lang.reflect.Method m : DBSession.class.getMethods()) {
                if (!m.getName().equals(name)) continue;
                for (Class<?> pt : m.getParameterTypes()) {
                    assertNotEquals(Keyword.class, pt,
                            name + " 由 Session 自带 id，不该要求用户传 dbid");
                }
                assertEquals(Result.class, m.getReturnType(),
                        name + " 直接返回 Result 容器");
            }
        }
        // 返回资源 / 供内部决策的方法不回到用户手里
        for (String name : java.util.Arrays.asList("authoritativeState", "diff",
                "pathStats", "spec", "history", "managerInternal")) {
            assertFalse(names.contains(name),
                    name + " 返回数据资源或内部决策数据，不暴露给用户");
        }
        // 装配期唯一例外：用户能定义第一个 DBSpec，否则 createSession 无从起步
        assertNotNull(Databases.class.getMethod("define", DBSpec.class));
        assertTrue(Databases.define(new DBSpec(dbid("defined"), TYPES,
                emptyMap())).isSuccess());

        Keyword id = dbid("proxy");
        DBSession s = session(id);
        opened.add(s);
        s.setAutoPrune(false);
        assertTrue(s.commit(map("a", 1L)).isSuccess());
        drain(s);

        // 从 Session 定义：直接返回 Result 容器，成功后载荷可观测
        Result<DBDefineResult> defined = s.define(new DBSpec(dbid("defined2"), TYPES,
                emptyMap()));
        assertTrue(defined.isSuccess());
        assertTrue(defined.getValue().isPresent());

        // moveHead 是必须经 Session 的改动：成功后 Session 自己刷新内存态
        DBMemoryState before = s.state();
        DBSnapshotPointer target =
                DBSnapshotPointer.memoryCheckpoint(new CheckpointId(9L));
        Result<DBHeadResult> moved = s.moveHead(target);
        assertTrue(moved.isSuccess());
        assertNotNull(moved.getValue().get().getLog());
        assertNotSame(before, s.state(), "改动代理的出口必须刷新");
        assertEquals(target, s.head());

        // 压缩形态同样直接返回 Result 容器
        Result<DBCompactResult> compact = s.linearizeHistory();
        assertTrue(compact.isSuccess());
        assertTrue(compact.getValue().isPresent());
        assertNotNull(compact.getValue().get().getHead());
    }

    @Test void createSessionEachCallNewInstanceSharingOneFlyweight() {
        Keyword id = dbid("multi");
        DBSession a = session(id), b = session(id);
        opened.add(a); opened.add(b);
        assertNotSame(a, b);
        assertSame(a.state(), b.state(), "共享同一份不可变内存态快照");
        assertEquals(a.head(), b.head());
        assertEquals(1, Databases.activeFlyweightCount());
        a.setAutoPrune(false);
        assertTrue(a.commit(map("a", 1L)).isSuccess());
        drain(b);
        assertEquals(1L, at(b.state().getCurrent(), "a"));
        assertEquals(a.head(), b.head());
    }

    @Test void isProxyExpectAndRealizeUseJvmStaticMethods() {
        IProxy<String> proxy = () -> "materialized";
        assertTrue(Databases.isProxy(proxy));
        assertFalse(Databases.isProxy("materialized"));
        assertEquals(Optional.of("materialized"), Databases.expect(proxy, String.class));
        assertEquals(Optional.of("materialized"), Databases.expect("materialized", String.class));
        assertEquals(Optional.empty(), Databases.expect(proxy, Integer.class));
        assertEquals(Optional.empty(), Databases.expect(null, String.class));
        assertEquals("materialized", Databases.realize(proxy));
        assertEquals("plain", Databases.realize("plain"));
        assertNull(Databases.realize(null), "nil 是合法 EDN 标量，交由调用方区分");
    }

    @Test void diffSpecMethodsAreSeparatedByContract() throws Exception {
        DataItem old = map("a", 1L), next = map("a", 2L);
        assertEquals(2, Databases.DatabaseDiffSpec.class.getDeclaredMethods().length);
        assertEquals(DatabaseDiff.class,
                Databases.DatabaseDiffSpec.class
                        .getMethod("diffDatabase", DataTypeRegistry.class, DataItem.class, DataItem.class)
                        .getReturnType());
        assertEquals(DataItemDiff.class,
                Databases.DatabaseDiffSpec.class
                        .getMethod("diffDataItem", DataTypeRegistry.class, DataItem.class, DataItem.class)
                        .getReturnType());
        assertTrue(Databases.DatabaseDiffSpec.class
                .getMethod("diffDataItem", DataTypeRegistry.class, DataItem.class, DataItem.class)
                .isDefault(), "通用方法默认委托根级，实现方只写一份差分逻辑");
        DatabaseDiff dd = Databases.createDatabaseDiff(TYPES, old, next);
        DataItemDiff id = Databases.createDataItemDiff(TYPES, old, next);
        assertInstanceOf(DatabaseDiff.class, dd,
                "createDatabaseDiff 是数据库级标记的唯一暴露点");
        assertNotNull(dd);
        assertNotNull(id);
        assertEquals(2L, at(dd.apply(old), "a"));
        assertEquals(2L, at(id.apply(old), "a"));
        assertEquals(1L, at(old, "a"), "apply 不修改入参");

        // ops 藏在 DataItemDiff 接口后面：只有履约面编码时才取 getOps
        List<Oplog> ops = dd.getOps();
        assertEquals(1, ops.size());
        assertEquals("a", ops.get(0).getPath().get(0));
        assertTrue(Databases.createDataItemDiff(TYPES, old, old).isEmpty());
        assertEquals(1L, at(dd.inverse().apply(next), "a"), "inverse 双向可 apply");
    }

    @Test void dblogIsAnAuditValueWithoutEncodingResponsibility() {
        DBSnapshotPointer p = DBSnapshotPointer.reliable(
                new CheckpointId(3L), new CommitId(7L), "sha-77");
        DBLog log = DBLog.builder().pointer(p).kind(DBLog.Kind.CHECKPOINT)
                .meta(DBLogMeta.checkpoint("release", "dev@krro", "dev")).build();
        assertEquals(DBLog.Kind.CHECKPOINT, log.getKind());
        assertEquals(p, log.getPointer());
        assertEquals("release", log.getMessage());
        assertEquals("dev@krro", log.getEmail());
        assertEquals("dev", log.getUsername());
        assertNotNull(log.getTimestamp());
        // 值对象不可变：Date 防御性拷贝
        log.getTimestamp().setTime(0L);
        assertNotEquals(0L, log.getTimestamp().getTime());
        assertEquals(DBLog.Kind.COMPACT, DBLog.Kind.of(3));
        assertNull(DBLog.Kind.of(99));

        DBLog base = DBLog.builder()
                .pointer(DBSnapshotPointer.reliableCheckpoint(new CheckpointId(3L), "cp-sha"))
                .kind(DBLog.Kind.CHECKPOINT).build();
        assertNull(base.getPointer().getCommit());
        assertTrue(base.getPointer().isCheckpoint());
        assertNull(base.getMessage());

        // 编码责任不在 core：版本 / MAGIC / encode / decode 都不属于 DBLog
        assertFalse(java.util.Arrays.stream(DBLog.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("version")
                        || m.getName().equals("encode")
                        || m.getName().equals("decode")));
        assertFalse(java.util.Arrays.stream(DBLog.class.getDeclaredFields())
                .anyMatch(f -> f.getName().equals("MAGIC")
                        || f.getName().equals("V1_VERSION")));
    }

    /** 用户自己管数据形态：容器基类型只提供计数能力，不提供取值语义。 */
    private static final class Box extends AbstractDataOwnship {
        final java.util.concurrent.atomic.AtomicInteger freed =
                new java.util.concurrent.atomic.AtomicInteger();
        @Override protected void onRelease() { freed.incrementAndGet(); }
    }

    /** IDiff 差分数据同时是所有权凭据：读盘 / 缓存里的复合 diff 载荷。 */
    private static final class OwnedDiff extends AbstractDataOwnship
            implements IDiff<DataItem> {
        final java.util.concurrent.atomic.AtomicInteger freed =
                new java.util.concurrent.atomic.AtomicInteger();
        @Override public DataItem apply(DataItem t) { return t; }
        @Override protected void onRelease() { freed.incrementAndGet(); }
    }

    @Test void dataOwnshipIsRefCountingCapabilityNotAContainer() {
        Box b = new Box();
        // 初值 1 = 数据产生时所有权归创建者（session）
        assertFalse(b.isReleased());
        assertEquals(0, b.freed.get());
        // 接口只有能力方法，没有取值语义：数据形态由用户自己管
        assertEquals(3, IDataOwnship.class.getDeclaredMethods().length);
        assertDoesNotThrow(() -> IDataOwnship.class.getMethod("shared"));
        assertDoesNotThrow(() -> IDataOwnship.class.getMethod("release"));
        assertDoesNotThrow(() -> IDataOwnship.class.getMethod("isReleased"));
        assertFalse(IDataOwnship.class.getTypeParameters().length > 0,
                "不使用 F-bounded / 泛型能力接口");
        // shared() 唯一时机：向 DBManager 提交保存磁盘的同步交接点
        b.shared();
        assertFalse(b.isReleased());
        assertEquals(0, b.freed.get());
        // manager 消费完归还一份：session 仍持有，不释放
        b.release();
        assertFalse(b.isReleased());
        assertEquals(0, b.freed.get());
        // session 在 diff 中丢弃旧值，归零才释放
        b.release();
        assertTrue(b.isReleased());
        assertEquals(1, b.freed.get());
        // 多归还是违约，显式暴露不静默吞掉
        assertThrows(IllegalStateException.class, b::release);
        assertEquals(1, b.freed.get(), "归零后 onRelease 恰好一次");
    }

    @Test void dataOwnshipReleaseIsExactlyOnceUnderConcurrentSharedAndRelease() throws Exception {
        int threads = 16;
        Box b = new Box();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threads);
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                    b.shared();          // 同步交接点并发置位不丢
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
            ts.add(t);
            t.start();
        }
        start.countDown();
        assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS));
        for (Thread t : ts) t.join();
        assertFalse(b.isReleased());
        // 16 份 shared + 初值 1 = 17；并发归还到零恰好一次 onRelease
        List<Thread> rs = new ArrayList<>();
        java.util.concurrent.CountDownLatch rstart = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch rdone = new java.util.concurrent.CountDownLatch(threads + 1);
        for (int i = 0; i <= threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    rstart.await();
                    b.release();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    rdone.countDown();
                }
            });
            rs.add(t);
            t.start();
        }
        rstart.countDown();
        assertTrue(rdone.await(5, java.util.concurrent.TimeUnit.SECONDS));
        for (Thread t : rs) t.join();
        assertTrue(b.isReleased());
        assertEquals(1, b.freed.get(), "并发归零，onRelease 恰好一次");
    }

    @Test void resultClassesAndPointerValueClassesAreWellFormed() {
        CheckpointId cp = new CheckpointId(1L);
        CommitId c = new CommitId(2L);
        assertEquals(cp, new CheckpointId(1L));
        assertEquals(c, new CommitId(2L));
        assertEquals(cp.hashCode(), new CheckpointId(1L).hashCode());
        assertNotEquals(0, cp.compareTo(new CheckpointId(2L)));
        assertNotEquals(0, c.compareTo(new CommitId(3L)));
        assertTrue(cp.isRoot());

        DBSnapshotPointer a = DBSnapshotPointer.reliable(cp, c, "sha");
        DBSnapshotPointer b = DBSnapshotPointer.reliable(cp, c, "sha");
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, DBSnapshotPointer.memory(cp, c), "sha 参与 equals：可靠 ≠ 不可靠");
        assertTrue(a.isReliable());
        assertFalse(DBSnapshotPointer.memory(cp, c).isReliable());
        assertNotEquals(0, a.compareTo(DBSnapshotPointer.memory(cp, c)));
        assertTrue(DBSnapshotPointer.memoryCheckpoint(cp).isCheckpoint());

        // 三态由 Result 容器承载：失败但不带异常是合法态
        assertTrue(Result.success("v").isSuccess());
        assertEquals("v", Result.success("v").getValue().orElse(null));
        Result<Object> noEx = Result.failure(null);
        assertFalse(noEx.isSuccess());
        assertTrue(noEx.isFailure());
        assertFalse(noEx.getValue().isPresent());
        assertNull(noEx.getException());

        Result<DBUpdateResult> no = Result.failure(null);
        assertFalse(no.isSuccess());
        assertNull(no.getException());
        assertFalse(no.getValue().isPresent(), "失败态载荷一律不可观测");
        Result<DBUpdateResult> ok = Result.success(new DBUpdateResult(a));
        assertTrue(ok.isSuccess());
        assertEquals(a, ok.getValue().get().getPointer());
        Result<DBCompactResult> failed = Result.failure(new IllegalStateException("x"));
        assertFalse(failed.isSuccess());
        assertFalse(failed.getValue().isPresent());
        assertTrue(failed.getException() instanceof IllegalStateException);
        assertNull(failed.getValue().orElse(null));
    }

    private static DBNodeStatus node(DBNodeStatus.Kind kind, boolean ok,
                                     DBCorruptReason reason) {
        return new DBNodeStatus(kind, "n", 0L, -1L, ok, reason, ok, ok,
                true, ok, "recovery regression");
    }

    @Test void createSessionReturnsResultAndClassifiesFatalCorruption() {
        Result<DBSession> ok = Databases.createSession(Keyword.intern("recovery.ok"));
        assertTrue(ok.isSuccess(), "正常路径 session 创建 ok");
        opened.add(ok.getValue().get());

        FakeDBManager m = manager();
        Keyword id = Keyword.intern("recovery.fatal");
        m.st(id).failState = true;
        m.report = new DBVerifyReport(id,
                Collections.singletonList(node(DBNodeStatus.Kind.CHECKPOINT, false,
                        DBCorruptReason.BASELINE_CORRUPT)),
                Collections.emptyList(), null);
        try {
            Result<DBSession> r = Databases.createSession(id);
            assertFalse(r.isSuccess());
            assertTrue(r.getException() instanceof DBStorageCorruptException,
                    "Ⅲ 档必须装进固定可判定的异常");
            DBStorageCorruptException e = (DBStorageCorruptException) r.getException();
            assertEquals(DBCorruptReason.BASELINE_CORRUPT, e.getReason());
            assertEquals(id, e.getDbid());
            assertFalse(r.getValue().isPresent());
        } finally {
            m.report = null;
            m.st(id).failState = false;
        }
    }

    @Test void bestRecoveryNeverEntersUserFlowAndStillCreatesSession() {
        FakeDBManager m = manager();
        Keyword id = Keyword.intern("recovery.best");
        DBSnapshotPointer target = DBSnapshotPointer.memoryCheckpoint(new CheckpointId(0L));
        m.st(id).failState = true;
        m.report = new DBVerifyReport(id,
                Collections.singletonList(node(DBNodeStatus.Kind.COMMIT, false,
                        DBCorruptReason.COMMIT_CHAIN_BROKEN)),
                Collections.singletonList(target), target);
        int before = m.recoverCalls;
        try {
            Result<DBSession> r = Databases.createSession(id);
            assertTrue(r.isSuccess(), "Ⅰ 档有最佳恢复：session 创建 ok，不进恢复流程");
            opened.add(r.getValue().get());
            assertEquals(before + 1, m.recoverCalls, "框架内部自动重写 HEAD");
            assertTrue(m.acceptedReasons.contains(DBCorruptReason.COMMIT_CHAIN_BROKEN));
            assertFalse(m.acceptedReasons.contains(DBCorruptReason.LAYOUT_UNSUPPORTED));
        } finally {
            m.report = null;
            m.st(id).failState = false;
        }
    }

    @Test void chainBreakFallsToNearestHealthyAncestorWithoutForcedRecovery() {
        FakeDBManager m = manager();
        Keyword id = Keyword.intern("recovery.chain");
        // okAnchors 按「距离 HEAD 由近到远」排：最近完好祖先 / 基线 / 其他 cp
        DBSnapshotPointer nearest = DBSnapshotPointer.reliable(
                new CheckpointId(0L), new CommitId(9L), "sha-9");
        DBSnapshotPointer baseline = DBSnapshotPointer.memoryCheckpoint(new CheckpointId(0L));
        DBSnapshotPointer other = DBSnapshotPointer.reliableCheckpoint(new CheckpointId(1L), "cp-sha");
        List<DBSnapshotPointer> anchors = new ArrayList<>();
        anchors.add(nearest);
        anchors.add(baseline);
        anchors.add(other);
        m.st(id).failState = true;
        m.report = new DBVerifyReport(id,
                Collections.singletonList(node(DBNodeStatus.Kind.COMMIT, false,
                        DBCorruptReason.COMMIT_CHAIN_BROKEN)),
                anchors, nearest);
        int before = m.recoverCalls;
        try {
            Result<DBSession> r = Databases.createSession(id);
            assertTrue(r.isSuccess(),
                    "历史链断裂有最近完好祖先：bootstrap 落点进去，不进强制恢复流程");
            opened.add(r.getValue().get());
            assertEquals(nearest, m.lastRecoverTarget,
                    "落点必须是距离 HEAD 最近的完好祖先，不是 okAnchors 末位");
            assertEquals(before + 1, m.recoverCalls, "框架内部自动重写一次 HEAD");
        } finally {
            m.report = null;
            m.st(id).failState = false;
        }
    }

    @Test void nonFatalDamageIsReportedButDoesNotStopSessionCreation() {
        FakeDBManager m = manager();
        Keyword id = Keyword.intern("recovery.nonfatal");
        m.report = new DBVerifyReport(id,
                Collections.singletonList(node(DBNodeStatus.Kind.AUDIT, false,
                        DBCorruptReason.AUDIT_DAMAGED)),
                Collections.emptyList(), m.st(id).head);
        try {
            Result<DBVerifyReport> v = Databases.verify(id);
            assertTrue(v.isSuccess(), "全图摘要只读、不阻断加载");
            assertFalse(v.getValue().get().isClean());
            assertEquals(DBCorruptReason.AUDIT_DAMAGED,
                    v.getValue().get().getNodes().get(0).getReason());
            Result<DBSession> r = Databases.createSession(id);
            assertTrue(r.isSuccess(), "Ⅱ 档不强行中断当前流程");
            opened.add(r.getValue().get());
        } finally {
            m.report = null;
        }
    }

    @Test void recoveryContractsAreEnumSetIndependentResultsAndThinException() {
        assertEquals(9, DBCorruptReason.values().length);
        for (DBCorruptReason r : new DBCorruptReason[]{DBCorruptReason.COMMIT_CHAIN_BROKEN,
                DBCorruptReason.PAYLOAD_INVALID, DBCorruptReason.BASELINE_CORRUPT,
                DBCorruptReason.HEAD_UNLOCATABLE, DBCorruptReason.AMBIGUOUS_TOPOLOGY,
                DBCorruptReason.LAYOUT_UNSUPPORTED, DBCorruptReason.AUDIT_DAMAGED,
                DBCorruptReason.ORPHAN_REFERENCE, DBCorruptReason.BLOB_DANGLING}) {
            assertNotNull(DBCorruptReason.valueOf(r.name()));
        }
        // 三个结果载荷独立：恢复 / 清理 / 压缩不共用
        assertNotEquals(DBRecoverResult.class, DBCompactResult.class);
        assertNotEquals(DBPurgeResult.class, DBRecoverResult.class);
        DBStorageCorruptException e = new DBStorageCorruptException(
                Keyword.intern("x"), DBCorruptReason.HEAD_UNLOCATABLE, "head missing");
        assertEquals(DBCorruptReason.HEAD_UNLOCATABLE, e.getReason());
        assertEquals("head missing", e.getClue());
        assertFalse(e.getClass().getDeclaredFields().length > 3, "异常是瘦的，不内嵌全量报告");
    }

    @Test void facadeExposesRecoveryAndSessionProxiesPurge() throws Exception {
        assertTrue(Databases.class.getMethod("verify", Keyword.class)
                .getReturnType() == Result.class);
        assertTrue(Databases.class.getMethod("recover", Keyword.class,
                DBSnapshotPointer.class, java.util.Set.class).getReturnType() == Result.class);
        assertTrue(Databases.class.getMethod("purge", Keyword.class)
                .getReturnType() == Result.class);
        assertTrue(DBSession.class.getMethod("purgeCorrupt")
                .getReturnType() == Result.class);
        FakeDBManager m = manager();
        int before = m.purgeCalls;
        Result<DBSession> r = Databases.createSession(Keyword.intern("recovery.purge"));
        DBSession s = r.getValue().get();
        opened.add(s);
        assertTrue(s.purgeCorrupt().isSuccess());
        assertEquals(before + 1, m.purgeCalls, "purgeCorrupt 委托同一底层能力");
        assertTrue(Databases.purge(Keyword.intern("recovery.purge")).isSuccess());
        assertEquals(before + 2, m.purgeCalls);
    }
}
