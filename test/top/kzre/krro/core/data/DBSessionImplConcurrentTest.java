package top.kzre.krro.core.data;

import clojure.lang.Keyword;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static top.kzre.krro.core.data.DBTestSupport.*;

/** 多句柄实例并发测试：Flyweight 共享、乐观锁、判据窗口在并发下的行为。 */
@Execution(ExecutionMode.SAME_THREAD)
class DBSessionImplConcurrentTest {

    private final List<DBSession> opened = new ArrayList<>();

    @BeforeAll static void setUp() { install(); }

    @AfterEach void tearDown() {
        for (DBSession s : opened) s.close();
        opened.clear();
        assertEquals(0, Databases.activeFlyweightCount());
    }

    private synchronized void track(DBSession s) { opened.add(s); }

    /** 同一时刻起跑，收集所有线程的异常，不允许静默吞掉。 */
    private <T> List<T> parallel(int n, Callable<T> body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> fs = new ArrayList<>();
        try {
            for (int i = 0; i < n; i++) {
                fs.add(pool.submit(() -> {
                    start.await();
                    return body.call();
                }));
            }
            start.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : fs) out.add(f.get(30, TimeUnit.SECONDS));
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void concurrentCommitsHaveNoLostUpdates() throws Exception {
        Keyword id = dbid("concurrent-commit");
        int threads = 8, rounds = 10;
        List<Integer> oks = parallel(threads, () -> {
            DBSession s = session(id);
            track(s);
            s.setAutoPrune(false);
            int ok = 0;
            for (int i = 0; i < rounds; i++) {
                DBSnapshotPointer base = s.state().getPointer();
                DBUpdateResult r = s.commit(base, map("k", (long) i), DBLogMeta.empty());
                if (r.isSuccess()) { ok++; assertNotNull(r.getPointer()); }
                else {
                    Throwable e = r.getError();
                    assertTrue(e == null || e instanceof DBOptimisticLockException,
                            "失败只允许 noChange 或乐观锁冲突，实际: " + e);
                }
            }
            drain(s);
            return ok;
        });
        int total = 0;
        for (int v : oks) total += v;
        St st = manager().st(id);
        assertEquals(total, st.commitCalls.get(), "成功数与履约面写入数一致");
        assertEquals(total, st.commits.size(), "无丢失更新");
        assertEquals(1, Databases.activeFlyweightCount(), "同 id 只一份 Flyweight");
    }

    @Test void configurationIsSharedUnderConcurrentWrites() throws Exception {
        Keyword id = dbid("concurrent-config");
        DBSession a = session(id);
        track(a);
        List<Integer> ignored = parallel(6, () -> {
            DBSession s = session(id);
            track(s);
            s.setMaxDiffCacheSize(7);
            s.setAutoPrune(false);
            s.setCacheLinearDiff(false);
            s.setClearCommitOnCheckpoint(true);
            return 0;
        });
        assertEquals(6, ignored.size());
        assertEquals(7, a.getMaxDiffCacheSize());
        assertFalse(a.isAutoPrune());
        assertFalse(a.isCacheLinearDiff());
        assertTrue(a.isClearCommitOnCheckpoint());
        assertEquals(1, Databases.activeFlyweightCount());
    }

    @Test void concurrentPathChangedNeverThrows() throws Exception {
        Keyword id = dbid("concurrent-verdict");
        DBSession s = session(id);
        track(s);
        s.setAutoPrune(false);
        assertTrue(s.commit(map("a", 1L)).isSuccess());
        DBSnapshotPointer p0 = s.head();
        drain(s);
        EnumSet<DBPathStatus> allowed =
                EnumSet.of(DBPathStatus.UNCHANGED, DBPathStatus.CHANGED, DBPathStatus.UNKNOWN);

        List<Integer> counts = parallel(6, () -> {
            int n = 0;
            for (int i = 0; i < 20; i++) {
                DBPathStatus v = s.pathChanged(Arrays.asList("a"), p0);
                assertTrue(allowed.contains(v), "判据只允许三态");
                n++;
            }
            return n;
        });
        for (int n : counts) assertEquals(20, n);
        assertEquals(0, manager().st(id).diffCalls.get(), "并发判据仍不查盘");
    }

    @Test void concurrentCreateSessionOnSameIdSharesOneFlyweight() throws Exception {
        Keyword id = dbid("concurrent-create");
        List<DBSnapshotPointer> heads = parallel(12, () -> {
            DBSession s = session(id);
            track(s);
            return s.head();
        });
        assertEquals(1, Databases.activeFlyweightCount());
        for (DBSnapshotPointer h : heads) assertEquals(heads.get(0), h);
        assertTrue(manager().st(id).stateCalls.get() >= 1, "首个 Flyweight 必做创建即加载");
        for (DBSession s : new ArrayList<>(opened)) s.close();
        opened.clear();
        assertEquals(0, Databases.activeFlyweightCount(), "最后一个实例关闭即释放");
    }
}
