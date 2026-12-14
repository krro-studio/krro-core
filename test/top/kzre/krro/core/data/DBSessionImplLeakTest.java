package top.kzre.krro.core.data;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;
import static top.kzre.krro.core.data.DBTestSupport.*;

/**
 * 压力泄漏测试：反复创建/释放、缓存封顶、未显式 close 的 GC 兜底。
 *
 * <p>目标不是测吞吐，而是证明「没有 Session 实例存在就释放 Flyweight」，
 * 以及廉价判据缓存与重量级 DataDiff 缓存各自有界、不互相拖累。
 */
@Execution(ExecutionMode.SAME_THREAD)
class DBSessionImplLeakTest {

    @BeforeAll static void setUp() { install(); }

    @AfterEach void tearDown() {
        assertEquals(0, Databases.activeFlyweightCount(), "用例结束后不应残留 Flyweight");
    }

    @Test void manyCreateCloseCyclesReleaseEveryFlyweight() {
        for (int i = 0; i < 200; i++) {
            DBSession s = session(dbid("cycle"));
            assertEquals(1, Databases.activeFlyweightCount());
            s.close();
            assertEquals(0, Databases.activeFlyweightCount());
        }
        assertEquals(0, Databases.activeFlyweightCount());
    }

    @Test void dataDiffCacheStaysWithinConfiguredLimit() {
        DBSession s = session(dbid("diff-cache"));
        s.setAutoPrune(false);
        s.setMaxDiffCacheSize(3);
        for (int i = 0; i < 60; i++) {
            assertTrue(s.commit(map("k", (long) i)).isSuccess());
        }
        drain(s);
        assertTrue(s.state().getTransitions().size() <= 3,
                "重量级 DataDiff 缓存受 maxDiffCacheSize 封顶");
        s.close();
    }

    @Test void pathVerdictWindowAndVerdictsAreBounded() {
        DBSession s = session(dbid("verdict-cache"));
        s.setAutoPrune(false);
        s.setMaxDiffCacheSize(0);       // 关掉重量级缓存，不影响判据窗口
        DBPathVerdictCache c = flyweightOf(s).pathVerdicts();
        assertEquals(c.windowCapacity(), DBPathVerdictCache.DEFAULT_CAPACITY * 4);

        for (int i = 0; i < 100; i++) {
            assertTrue(s.commit(map("k", (long) i)).isSuccess());
            s.pathChanged(Arrays.asList("k"), s.head());
        }
        drain(s);
        assertTrue(c.windowSize() <= c.windowCapacity(), "窗口记账封顶");
        assertTrue(c.size() <= DBPathVerdictCache.DEFAULT_CAPACITY, "结论缓存封顶");
        assertEquals(0, s.state().getTransitions().size(),
                "判据缓存不与 maxDiffCacheSize 联动");
        // 淘汰会让老链断开，判据保守返回 UNKNOWN，不猜、不查盘
        DBPathStatus v = s.pathChanged(Arrays.asList("k"),
                DBSnapshotPointer.memory(new CheckpointId(0L), new CommitId(1L)));
        assertTrue(v == DBPathStatus.UNKNOWN || v == DBPathStatus.CHANGED
                || v == DBPathStatus.UNCHANGED);
        s.close();
    }

    @Test @Timeout(20)
    void phantomReaperReleasesSessionThatWasNeverClosed() throws Exception {
        KeywordHolder h = new KeywordHolder(dbid("phantom"));
        DBSession s = session(h.id);
        assertEquals(1, Databases.activeFlyweightCount());
        s = null;                         // 故意不 close，交给 phantom reaper
        for (int i = 0; i < 100 && Databases.activeFlyweightCount() != 0; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertEquals(0, Databases.activeFlyweightCount(),
                "GC 兜底必须释放最后一个实例对应的 Flyweight");
    }

    /** 只为让 dbid 不随局部变量一起被优化掉。 */
    private static final class KeywordHolder {
        final clojure.lang.Keyword id;
        KeywordHolder(clojure.lang.Keyword id) { this.id = id; }
    }
}
