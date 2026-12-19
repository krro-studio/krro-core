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
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static top.kzre.krro.core.data.DBTestSupport.*;

/**
 * <b>C 段合并</b>的 Java 契约测试：净变换入口、三个固定异常的结构化上下文、
 * 独立载荷数据类、以及 {@link DBSessionImpl} 的代理转发与 HEAD 刷新。
 *
 * <p>纯 Java 夹具，不加载 Clojure 求值内核；图上冲突的实际演算由自检脚本的
 * 同构模拟与 impl 侧 Kotlin 集成测试钉死。
 */
@Execution(ExecutionMode.SAME_THREAD)
class DBMergeTest {

    private final List<DBSession> opened = new ArrayList<>();

    @BeforeAll static void setUp() { install(); }

    private DBSession open() {
        DBSession s = session(dbid("merge"));
        opened.add(s);
        return s;
    }

    @AfterEach void tearDown() {
        for (DBSession s : opened) s.close();
        opened.clear();
        assertEquals(0, Databases.activeFlyweightCount(), "用例结束后不应残留 Flyweight");
    }

    private static List<Object> p(Object... ks) { return Arrays.asList(ks); }

    private static Oplog repl(Object path, Object oldV, Object newV) {
        return Oplog.replace(p(path), DataItem.scalar(oldV), DataItem.scalar(newV));
    }

    private static DataItem start(Object... kv) {
        return DataItem.map(clojure.lang.RT.map(kv));
    }

    private static DataTypeRegistry noTypes() {
        return new DataTypeRegistry(Collections.<IDataType<?>>emptyList());
    }

    /** Oplog 是身份对象、不覆写 equals：按 (kind, path, old, new) 比较内容。 */
    private static List<String> sig(List<Oplog> ops) {
        List<String> out = new ArrayList<>();
        for (Oplog op : ops) {
            out.add(op.getKind() + ":" + op.getPath() + ":"
                    + (op.getOldItem() == null ? "-" : op.getOldItem().getData()) + ":"
                    + (op.getNewItem() == null ? "-" : op.getNewItem().getData()));
        }
        return out;
    }

    @Test
    void netIsTheFoldAlgebraWithoutWindowChecks() {
        // net 与 fold 共用代数核心：同 path 后者覆盖、祖先剪枝、op-compare 序
        DataItem st = start("a", clojure.lang.RT.map("x", 1L, "y", 2L));
        List<Oplog> seg = Arrays.asList(
                Oplog.replace(p("a", "x"), DataItem.scalar(1L), DataItem.scalar(7L)),
                Oplog.replace(p("a"), DataItem.map(clojure.lang.RT.map("x", 1L, "y", 2L)),
                        DataItem.scalar(20L)));
        List<Oplog> out = OplogFold.net(seg, noTypes(), st);
        assertEquals(sig(OplogFold.fold(seg, noTypes(), st)), sig(out),
                "net 复用 fold 代数核心");
        assertEquals(1, out.size(), "祖先覆盖剪枝后只剩一条净 op");
        assertEquals(p("a"), out.get(0).getPath());
        assertEquals(20L, out.get(0).getNewItem().getData());
        // 输入不被修改
        assertEquals(2, seg.size());
    }

    @Test
    void conflictCarriesStructuredContext() {
        Keyword mesh = Keyword.intern("mesh");
        DBMergeConflictException e = new DBMergeConflictException(
                Collections.singleton(mesh),
                Arrays.asList(repl("mesh", 1, 2)),
                Arrays.asList(repl("mesh", 1, 3)),
                DBSnapshotPointer.memory(new CheckpointId(1), new CommitId(1)),
                DBSnapshotPointer.memory(new CheckpointId(1), new CommitId(2)),
                DBSnapshotPointer.memory(new CheckpointId(1), null));
        assertTrue(e.getMessage().contains("相交语义块"));
        assertEquals(Collections.singleton(mesh), e.getClashingGroups());
        assertEquals(1, e.getNetA().size());
        assertEquals(3, e.getNetB().get(0).getNewItem().getData());
        assertNotNull(e.getCurrent());
        assertNotNull(e.getOther());
        assertTrue(e.getLca().isCheckpoint());
        // 上下文不可变
        assertThrows(UnsupportedOperationException.class,
                () -> e.getNetA().clear());
    }

    @Test
    void threeMergeExceptionsAreRuntimeNotIOFailures() {
        // 三个固定异常走 RuntimeException 系 + Result.failure 带内交付，
        // 与 DBFoldNonLinearException / DBStorageCorruptException /
        // DBHeadCheckpointProtectedException 平级，不进 I/O 故障体系
        for (Class<?> c : Arrays.<Class<?>>asList(DBMergeConflictException.class,
                DBMergeUnresolvableException.class, DBMergeFastForwardException.class)) {
            assertTrue(RuntimeException.class.isAssignableFrom(c));
            assertFalse(DBOptimisticLockException.class.isAssignableFrom(c));
            assertFalse(DBStorageCorruptException.class.isAssignableFrom(c));
            assertFalse(DBHeadCheckpointProtectedException.class.isAssignableFrom(c));
            assertFalse(DBFoldNonLinearException.class.isAssignableFrom(c));
        }
        for (RuntimeException ex : Arrays.<RuntimeException>asList(
                new DBMergeConflictException(Collections.<Keyword>emptySet(),
                        Collections.<Oplog>emptyList(), Collections.<Oplog>emptyList(),
                        null, null, null),
                new DBMergeUnresolvableException("x"),
                new DBMergeFastForwardException("x"))) {
            Result<DBMergeResult> r = Result.<DBMergeResult>failure(ex);
            assertFalse(r.isSuccess());
            assertSame(ex, r.getException());
            assertFalse(r.getValue().isPresent());
        }
    }

    @Test
    void mergeResultIsAnIndependentPayload() {
        DBSnapshotPointer a = DBSnapshotPointer.memory(new CheckpointId(1), new CommitId(3));
        DBSnapshotPointer b = DBSnapshotPointer.memory(new CheckpointId(1), new CommitId(2));
        Set<Keyword> groups = new LinkedHashSet<>(Arrays.asList(
                Keyword.intern("mesh"), Keyword.intern("rig")));
        DBLog log = DBLog.builder().pointer(a).kind(DBLog.Kind.COMPACT)
                .meta(DBLogMeta.empty()).build();
        DBMergeResult r = new DBMergeResult(a, b, b, groups, log);
        assertSame(a, r.getNewCommit());
        assertSame(b, r.getCurrent());
        assertSame(b, r.getOther());
        assertEquals(groups, r.getParticipatingGroups());
        assertSame(log, r.getLog());
        assertEquals(DBLog.Kind.COMPACT, r.getLog().getKind(),
                "合并的两支由一条 COMPACT 日志承载");
        assertThrows(UnsupportedOperationException.class,
                () -> r.getParticipatingGroups().clear());
    }

    @Test
    void sessionMergeForwardsToManagerWithoutExtraOwnershipPath() {
        DBSession s = open();
        Keyword id = idOf(s);
        St st = manager().st(id);
        int before = st.mergeBranchCalls.get();
        DBSnapshotPointer other = DBSnapshotPointer.memory(new CheckpointId(7), new CommitId(9));
        Result<DBMergeResult> r = s.merge(other, DBLogMeta.empty());
        assertTrue(r.isSuccess(), "代理转发应成功");
        assertEquals(before + 1, st.mergeBranchCalls.get(), "只转发一次，无第二条提交路径");
        DBMergeResult v = r.getValue().get();
        assertSame(other, v.getOther());
        assertEquals(DBLog.Kind.COMPACT, v.getLog().getKind());
        assertEquals(st.head, v.getNewCommit());
        // 成功结果与当前 HEAD 同位置 ⇒ 刷新是空操作，不产生额外 jump
        assertTrue(s.log().isSuccess(), "会话仍可用");
    }
}
