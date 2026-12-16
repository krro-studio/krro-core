package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import clojure.lang.Keyword;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static top.kzre.krro.core.data.DBTestSupport.*;

/**
 * <b>所有权流转的端到端测试</b>：走真实 {@code DBSessionImpl.commit} →
 * {@code DBFlyweight.compareAndSet} → {@code FakeDBManager.commit} 的同步交接链，
 * 验的是「释放安全」而不是计数契约。
 *
 * <p>{@code DatabasesTest} 里已有 4 个单元测试覆盖 {@link IDataOwnship} 的计数语义、
 * 并发归零、{@link DataOwnship} 身份去重与账本差集；那些是手工编排的演算。
 * 本类补的是模型闭合处：<b>shared() 在 CAS 前</b>、manager finally 归还、
 * CAS 差集释放、close 全量归还，四者在同一条真实提交流里是否恰好凑成
 * 「归零一次、不早放、不复活、不泄漏」。
 *
 * <p>凭据用一个 {@link AbstractDataOwnship} 子类，载荷经
 * {@code DataItem.instance(o)} 放进值树——这是约定里「用户自己装进容器注册」
 * 的形态，桩的 diffAt / applyOps 会把它原样带进 Oplog 顶层载荷。
 *
 * <p>纯 Java 夹具，不加载 Clojure 求值内核（见 {@link DBTestSupport#install()}）。
 */
@Execution(ExecutionMode.SAME_THREAD)
class DBOwnershipFlowTest {

    private final List<DBSession> opened = new ArrayList<>();

    @BeforeAll static void setUp() { install(); }

    private synchronized void track(DBSession s) { opened.add(s); }

    private DBSession open() {
        DBSession s = session(dbid("ownership-flow"));
        track(s);
        s.setAutoPrune(false);
        return s;
    }

    @AfterEach void tearDown() {
        for (DBSession s : opened) s.close();
        opened.clear();
        assertEquals(0, Databases.activeFlyweightCount(), "用例结束后不应残留 Flyweight");
    }

    /** 非托管资源的替身：onRelease 次数就是「释放是否恰好一次」的判据。 */
    private static final class Owned extends AbstractDataOwnship {
        final AtomicInteger freed = new AtomicInteger();
        @Override protected void onRelease() { freed.incrementAndGet(); }
    }

    private static DataItem inst(Owned o) { return DataItem.instance(o); }

    /**
     * 正常提交链：1 → shared 2 → manager 归还 1 → CAS 差集释放 1→0。
     * 重点验 shared() 必须在 CAS 前，否则差集释放会先归零、再被交接复活。
     */
    @Test void commitSharesOnceAndReleasesExactlyOnceWhenDiffDropsTheInstance() {
        DBSession s = open();
        Owned o = new Owned();

        Result<DBUpdateResult> r1 = s.commit(map("x", inst(o)));
        assertTrue(r1.isSuccess());
        assertFalse(o.isReleased(), "manager 归还后 session 仍持有");
        assertEquals(0, o.freed.get(), "只交接不释放");

        // 删除 :x：DELETE op 的 oldItem 带着同一凭据，进 CAS 差集释放
        Result<DBUpdateResult> r2 = s.commit(emptyMap());
        assertTrue(r2.isSuccess());
        assertTrue(o.isReleased(), "diff 丢弃 + manager 归还 = 归零");
        assertEquals(1, o.freed.get(), "onRelease 恰好一次，无归零后复活");
    }

    /** 同一凭据出现在多个 path：身份去重保证 shared / release 各只一次。 */
    @Test void identicalCredentialInSeveralPathsIsSharedAndReleasedOnce() {
        DBSession s = open();
        Owned o = new Owned();
        DataItem leaf = inst(o);

        assertTrue(s.commit(map("a", leaf, "b", leaf)).isSuccess());
        assertFalse(o.isReleased());
        assertEquals(0, o.freed.get());

        assertTrue(s.commit(emptyMap()).isSuccess());
        assertTrue(o.isReleased());
        assertEquals(1, o.freed.get(), "两条 INSERT / 两条 DELETE 仍只归零一次");
    }

    /**
     * manager 写盘失败：finally 仍归还它那份，session 那份不动；
     * 失败带内交给下一次 commit，之后正常提交仍能安全归零。
     */
    @Test void failedManagerCommitStillReturnsItsShareWithoutLeakOrEarlyRelease() {
        DBSession s = open();
        St st = manager().st(idOf(s));
        Owned o = new Owned();

        st.failCommit = true;
        assertTrue(s.commit(map("x", inst(o))).isSuccess(), "内存态照旧领先权威盘");
        assertFalse(o.isReleased(), "finally 归还的只是 manager 那份");
        assertEquals(0, o.freed.get());

        // 带内消费失败：不推进内存态，凭据仍在 session 账本里
        Result<DBUpdateResult> blocked = s.commit(emptyMap());
        assertFalse(blocked.isSuccess());
        assertNotNull(blocked.getException());
        assertFalse(o.isReleased());
        assertEquals(0, o.freed.get());

        st.failCommit = false;
        assertTrue(s.commit(emptyMap()).isSuccess());
        assertTrue(o.isReleased());
        assertEquals(1, o.freed.get(), "失败路径没有泄漏，也没有多归还");
    }

    /** 最后一个 Session 实例关闭：账本全量归还，不依赖 diff 发生。 */
    @Test void closingLastSessionReleasesTheWholeLedger() {
        DBSession s = open();
        Owned o = new Owned();

        assertTrue(s.commit(map("x", inst(o))).isSuccess());
        assertFalse(o.isReleased());
        assertEquals(0, o.freed.get());

        s.close();                       // @AfterEach 再 close 一次是幂等的
        assertTrue(o.isReleased(), "dispose 归还整份账本");
        assertEquals(1, o.freed.get());
    }

    /** CAS 失败：撤销刚分裂的那份，账本没换、零释放、不误伤成功的那次。 */
    @Test void casFailureUndoesTheSharedSplitWithoutReleasing() throws Exception {
        Keyword id = dbid("ownership-cas");
        int threads = 8;
        Owned o = new Owned();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> fs = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int n = i;
                fs.add(pool.submit(() -> {
                    DBSession s = session(id);
                    track(s);
                    s.setAutoPrune(false);
                    // 起跑前都取同一个 base：这样只有一个线程 CAS 成功，
                    // 其余必然走到 compareAndSet 失败分支（而非 samePosition 早拒），
                    // 才会经历 sharedAll → 撤销 releaseAll 的完整路径。
                    DBSnapshotPointer base = s.state().getPointer();
                    start.await();
                    Result<DBUpdateResult> r = s.commit(base,
                            map("k", (long) n, "x", inst(o)), DBLogMeta.empty());
                    return r.isSuccess() ? 1 : 0;
                }));
            }
            start.countDown();
            int ok = 0;
            for (Future<Integer> f : fs) ok += f.get(30, TimeUnit.SECONDS);
            assertTrue(ok >= 1, "至少一次提交成功");
            assertFalse(o.isReleased(), "CAS 失败分支撤销 shared，不误释放");
            assertEquals(0, o.freed.get(), "成功那次只交接，凭据仍由 session 持有");
        } finally {
            pool.shutdownNow();
        }
    }
}
