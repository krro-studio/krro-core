package top.kzre.krro.core.data;

import clojure.lang.Keyword;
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
 * 以及 DBManager 作为手动整理契约的公开可用性。
 */
@Execution(ExecutionMode.SAME_THREAD)
class DatabasesTest {

    private final List<DBSession> opened = new ArrayList<>();

    @BeforeAll static void setUp() { install(); }

    @AfterEach void tearDown() {
        for (DBSession s : opened) s.close();
        opened.clear();
    }

    @Test void installWritesOnceAndGetAlwaysReturnsThatInstance() {
        DBManager m = Databases.get();
        assertInstanceOf(FakeDBManager.class, m);
        assertSame(m, Databases.get(), "缓存优先，不重复走 SPI");
        assertThrows(IllegalStateException.class,
                () -> Databases.install(new FakeDBManager()),
                "重复 install 明确报错，不静默替换");
    }

    @Test void getIsPublicAndUsableForManualCompaction() {
        Keyword id = dbid("manual");
        DBSession s = session(id);
        opened.add(s);
        s.setAutoPrune(false);
        assertTrue(s.commit(map("a", 1L)).isSuccess());
        drain(s);

        DBManager m = Databases.get();              // 公开入口：手动整理是 OK 的契约
        DBCompactResult r = m.mergeCommits(id, s.head(), s.head());
        assertTrue(r.isSuccess());
        assertNotNull(r.getLog());
        assertEquals(DBLog.Kind.COMPACT, r.getLog().getKind());
        assertTrue(manager().st(id).mergeCalls.get() >= 1);
        // 压缩不动判据窗口：窗口是关于演化的历史事实
        assertEquals(DBPathStatus.UNCHANGED, s.pathChanged(Collections.singletonList("a"), s.head()));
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

    @Test void diffSpecIsBinaryAndInjectedThroughRT() {
        DataItem old = map("a", 1L), next = map("a", 2L);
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

    @Test void dblogV1SpecEncodesPointerKindAndAuditFields() {
        DBSnapshotPointer p = DBSnapshotPointer.reliable(
                new CheckpointId(3L), new CommitId(7L), "sha-77");
        DBLog log = DBLog.V1.builder().pointer(p).kind(DBLog.Kind.CHECKPOINT)
                .meta(DBLogMeta.checkpoint("release", "dev@krro", "dev")).build();
        assertEquals(1, log.version());
        assertArrayEquals(DBLog.MAGIC, "KRDB".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        DBLogResult ok = DBLog.decode(log.encode());
        assertTrue(ok.isSuccess());
        DBLog restored = ok.getLog();
        assertEquals(DBLog.Kind.CHECKPOINT, restored.getKind());
        assertEquals(p, restored.getPointer());
        assertEquals("release", restored.getMessage());
        assertEquals("dev@krro", restored.getEmail());
        assertEquals("dev", restored.getUsername());
        assertNotNull(restored.getTimestamp());

        // CHECKPOINT 类日志通常就是基线指针：commit 字段编成 -1
        DBLog base = DBLog.V1.builder()
                .pointer(DBSnapshotPointer.reliableCheckpoint(new CheckpointId(3L), "cp-sha"))
                .kind(DBLog.Kind.CHECKPOINT).build();
        DBLogResult br = DBLog.decode(base.encode());
        assertTrue(br.isSuccess());
        assertNull(br.getLog().getPointer().getCommit());
        assertTrue(br.getLog().getPointer().isCheckpoint());

        DBLogResult corrupt = DBLog.decode(new byte[4]);
        assertFalse(corrupt.isSuccess(), "损坏块以 error 表达，不抛异常");
        assertNotNull(corrupt.getError());
        assertFalse(DBLog.decode(null).isSuccess());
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

        DBUpdateResult no = DBUpdateResult.noChange();
        assertFalse(no.isSuccess());
        assertNull(no.getError());
        assertTrue(DBUpdateResult.ok(a).isSuccess());
        assertFalse(DBUpdateResult.fail(new IllegalStateException("x")).isSuccess());
        assertTrue(DBCompactResult.fail(new IllegalStateException("x")).getError()
                instanceof IllegalStateException);
    }
}
