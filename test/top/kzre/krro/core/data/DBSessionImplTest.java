package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import clojure.lang.Keyword;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static top.kzre.krro.core.data.DBTestSupport.*;

/**
 * 正确性测试：DBSession 固定实现的契约行为。
 *
 * <p>纯 Java 夹具，不加载 Clojure 逻辑内核；每个用例用唯一 dbid，
 * 保证 Flyweight 与假 DBManager 的状态互不串味。
 */
@Execution(ExecutionMode.SAME_THREAD)
class DBSessionImplTest {

    private final List<DBSession> opened = new ArrayList<>();

    @BeforeAll static void setUp() { install(); }

    private DBSession open() {
        DBSession s = session(dbid("correctness"));
        opened.add(s);
        return s;
    }

    private St st(DBSession s) { return manager().st(idOf(s)); }

    @AfterEach void tearDown() {
        for (DBSession s : opened) s.close();
        opened.clear();
        assertEquals(0, Databases.activeFlyweightCount(), "用例结束后不应残留 Flyweight");
    }

    @Test void createSessionLoadsAuthoritativeState() {
        DBSession s = open();
        St st = st(s);
        assertEquals(st.head, s.head());
        assertSame(st.current, s.state().getCurrent());
        assertEquals(st.head, s.state().getPointer());
        assertEquals(1, st.stateCalls.get(), "创建即加载，只查一次权威态");
    }

    @Test void commitComputesDiffInsideSessionAndAdvancesState() {
        DBSession s = open();
        St st = st(s);
        s.setAutoPrune(false);

        Result<DBUpdateResult> r = s.commit(map("a", 1L, "b", 1L));
        assertTrue(r.isSuccess());
        assertNotNull(r.getValue().get().getPointer());
        assertFalse(r.getValue().get().getPointer().isReliable(), "返回的是待刷盘升级的内存指针");
        assertEquals(1L, at(s.state().getCurrent(), "a"));
        assertEquals(1L, at(s.state().getCurrent(), "b"));
        drain(s);
        assertEquals(1, st.commitCalls.get(), "一次提交对应一条 提交记录");
        assertNotNull(st.lastMeta);
        assertNotNull(st.lastLog);
        assertEquals(DBLog.Kind.COMMIT, st.lastLog.getKind());
        assertEquals(1, st(s).commits.size());
    }

    @Test void noChangeIsFailureButNotAnException() {
        DBSession s = open();
        St st = st(s);
        s.setAutoPrune(false);
        DataItem d = map("a", 1L);
        assertTrue(s.commit(d).isSuccess());
        drain(s);
        DBSnapshotPointer head = s.head();
        DBMemoryState before = s.state();
        int commits = st.commits.size();
        DBLogMeta metaBefore = st.lastMeta;
        int calls = st.commitCalls.get();

        Result<DBUpdateResult> r = s.commit(d);
        assertFalse(r.isSuccess(), "ops 为空 = 无变化，不提交");
        assertNull(r.getException(), "失败但不是异常");
        assertFalse(r.getValue().isPresent());
        assertEquals(head, s.head());
        assertEquals(before.getPointer(), s.state().getPointer());
        assertSame(before.getCurrent(), s.state().getCurrent());
        assertEquals(commits, st.commits.size(), "不产生 Commit");
        assertEquals(calls, st.commitCalls.get(), "不进入履约面");
        assertSame(metaBefore, st.lastMeta, "不写审计元信息");
    }

    @Test void staleBaseIsOptimisticLockFailure() {
        DBSession s = open();
        s.setAutoPrune(false);
        DBSnapshotPointer base = s.head();
        assertTrue(s.commit(map("a", 1L)).isSuccess());
        drain(s);
        Result<DBUpdateResult> r = s.commit(base, map("a", 2L), DBLogMeta.empty());
        assertFalse(r.isSuccess());
        assertInstanceOf(DBOptimisticLockException.class, r.getException());
    }

    @Test void configurationPairsAreSharedByAllInstancesOfOneId() {
        Keyword id = dbid("config");
        DBSession a = session(id), b = session(id);
        opened.add(a); opened.add(b);
        assertNotSame(a, b, "createSession 每次一个实例");
        assertEquals(100, a.getMaxDiffCacheSize());
        assertTrue(a.isAutoPrune());
        assertTrue(a.isCacheLinearDiff());

        a.setMaxDiffCacheSize(3);
        a.setAutoPrune(false);
        a.setCacheLinearDiff(false);
        assertEquals(3, b.getMaxDiffCacheSize());
        assertFalse(b.isAutoPrune());
        assertFalse(b.isCacheLinearDiff());
        a.close();
        assertEquals(3, b.getMaxDiffCacheSize(), "配置随 Flyweight，不随实例释放");
        assertEquals(1, Databases.activeFlyweightCount());
    }

    @Test void pathChangedUsesInMemoryWindowWithZeroIO() {
        DBSession s = open();
        St st = st(s);
        s.setAutoPrune(false);
        assertTrue(s.commit(map("a", 1L, "b", 1L)).isSuccess());
        DBSnapshotPointer p0 = s.head();
        assertTrue(s.commit(map("a", 2L, "b", 1L)).isSuccess());
        drain(s);
        int diffCalls = st.diffCalls.get();

        assertEquals(DBPathStatus.CHANGED, s.pathChanged(Arrays.asList("a"), p0));
        assertEquals(DBPathStatus.CHANGED, s.pathChanged(Arrays.asList("a", "deep"), p0),
                "读更深路径：祖先被变换也算触及");
        assertEquals(DBPathStatus.UNCHANGED, s.pathChanged(Arrays.asList("b"), p0),
                "兄弟分支不相交");
        assertEquals(DBPathStatus.UNCHANGED, s.pathChanged(Arrays.asList("a"), s.head()),
                "观测点就是 HEAD");
        assertEquals(DBPathStatus.UNKNOWN,
                s.pathChanged(Arrays.asList("a"),
                        DBSnapshotPointer.reliableCheckpoint(new CheckpointId(7L), "other")),
                "跨 CHECKPOINT 由窗口返回 UNKNOWN");
        assertEquals(diffCalls, st.diffCalls.get(), "判据内不得查 DBManager.diff");
    }

    @Test void checkpointNeedsMessageAndMovesHeadToBaseline() {
        DBSession s = open();
        St st = st(s);
        s.setAutoPrune(false);
        assertTrue(s.commit(map("a", 1L)).isSuccess());
        drain(s);
        DBSnapshotPointer base = s.head();

        assertFalse(s.checkpoint(null).isSuccess());
        Result<DBCheckpointResult> missing = s.checkpoint(DBLogMeta.empty());
        assertFalse(missing.isSuccess());
        assertInstanceOf(IllegalArgumentException.class, missing.getException());
        assertEquals(0, st.checkpointCalls.get(), "准入在 Session 内拒绝，不进履约面");

        Result<DBCheckpointResult> r = s.checkpoint(DBLogMeta.checkpoint("release", "dev@krro", "dev"));
        assertTrue(r.isSuccess());
        assertNotNull(r.getValue().get().getCheckpoint());
        assertNotNull(r.getValue().get().getLog());
        assertEquals(DBLog.Kind.CHECKPOINT, r.getValue().get().getLog().getKind());
        assertEquals("release", r.getValue().get().getLog().getMessage());
        assertTrue(s.head().isCheckpoint(), "新 HEAD = CHECKPOINT + 无 COMMIT");
        assertNull(s.head().getCommit());
        assertEquals(s.head(), r.getValue().get().getHead());
        assertNotEquals(base, s.head(), "checkpoint 会改变头指针");
        assertEquals(base, st.checkpoint.getOrigin(), "新 CheckpointId 的 origin 即 base");
        assertEquals(base, s.log().getValue().get().getForest().getCheckpointOrigins().get(st.checkpoint));
    }

    @Test void jumpUsesHeldDiffAndUndoRedoStepAcrossTheForest() {
        DBSession s = open();
        St st = st(s);
        s.setAutoPrune(false);
        DBSnapshotPointer base = s.head();
        assertTrue(s.commit(map("a", 1L)).isSuccess());
        drain(s);
        DBSnapshotPointer p1 = s.head();
        int diffCalls = st.diffCalls.get();

        assertTrue(s.jump(base).isSuccess(), "手里持有回到 base 的 diff");
        assertEquals(base, s.head());
        assertEquals(diffCalls, st.diffCalls.get(), "路由 1 不查盘");
        assertTrue(s.jump(p1).isSuccess());
        assertEquals(1L, at(s.state().getCurrent(), "a"));

        assertTrue(s.undo().isSuccess(), "退一步回到 base 所在节点");
        assertEquals(base.getCommit(), s.head().getCommit(), "节点位置相同，sha 可不同");
        assertTrue(s.redo().isSuccess(), "沿最近产生的 diff 链路前进一步");
        assertEquals(p1, s.head());
        assertEquals(1L, at(s.state().getCurrent(), "a"));
    }

    @Test void logReturnsHistoryForest() {
        DBSession s = open();
        St st = st(s);
        s.setAutoPrune(false);
        assertTrue(s.commit(map("a", 1L)).isSuccess());
        drain(s);
        Result<DBHistoryResult> r = s.log();
        assertTrue(r.isSuccess());
        DBHistoryForest f = r.getValue().get().getForest();
        assertNotNull(f);
        assertEquals(1, f.getNodes().size());
        assertFalse(f.getCheckpoints().isEmpty());
        assertEquals(st.head, f.getHead());
    }

    @Test void closeIsIdempotentAndReleasesFlyweight() {
        Keyword id = dbid("close");
        DBSession s = session(id);
        opened.add(s);
        assertEquals(1, Databases.activeFlyweightCount());
        s.close();
        s.close();
        assertEquals(0, Databases.activeFlyweightCount());
    }
}
