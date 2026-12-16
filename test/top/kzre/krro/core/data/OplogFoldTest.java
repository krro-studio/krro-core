package top.kzre.krro.core.data;

import top.kzre.krro.core.data.DBTestSupport.Owned;

import clojure.lang.Keyword;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <b>路径折叠代数</b>（{@link OplogFold}）的封闭模型测试：只测 Java 契约，
 * 不加载 Clojure 求值内核 ns。等价性的正向 / 反向演算另由自检脚本的
 * 同构模拟钉死；这里验净 ops 形态、类型能力、输出序、保守边界与凭据面。
 */
@Execution(ExecutionMode.SAME_THREAD)
class OplogFoldTest {

    private static final Keyword TK = Keyword.intern("junit.foldable");

    private static List<Object> p(Object... ks) { return Arrays.asList(ks); }

    private static DataItem s(Object v) { return DataItem.scalar(v); }

    private static DataTypeRegistry noTypes() {
        return new DataTypeRegistry(Collections.<IDataType<?>>emptyList());
    }

    private static DataTypeRegistry foldableTypes() {
        return new DataTypeRegistry(Collections.<IDataType<?>>singletonList(new FoldableType()));
    }

    private static DataDiff<Object> shift(int by) {
        return DataDiff.<Object>create(t -> ((Number) t).intValue() + by,
                                     t -> ((Number) t).intValue() - by);
    }

    private static List<String> sig(List<Oplog> ops) {
        List<String> out = new ArrayList<>();
        for (Oplog op : ops) {
            out.add(op.getKind() + ":" + op.getPath() + ":"
                    + (op.getOldItem() == null ? "-" : op.getOldItem().getData()) + ":"
                    + (op.getNewItem() == null ? "-" : op.getNewItem().getData()));
        }
        return out;
    }

    /** 可折叠的两态能力：复合正向 apply、复合反向 undo。 */
    private static final class FoldableType implements IDataType<Object> {
        @Override public Keyword typeKey() { return TK; }
        @Override public Class<Object> typeClass() { return Object.class; }
        @Override public void writeInstance(OutputStream out, Object inst) throws IOException {
            throw new UnsupportedOperationException("JUnit 桩不写盘");
        }
        @Override public Object readInstance(InputStream in) throws IOException {
            throw new UnsupportedOperationException("JUnit 桩不读盘");
        }
        @Override public void writeDiff(OutputStream out, DataDiff<Object> diff) throws IOException {
            throw new UnsupportedOperationException("JUnit 桩不写盘");
        }
        @Override public DataDiff<Object> readDiff(InputStream in) throws IOException {
            throw new UnsupportedOperationException("JUnit 桩不读盘");
        }
        @Override public DataDiff<Object> diff(Object old, Object next) {
            return DataDiff.empty();
        }
        @Override public boolean foldable() { return true; }
        @Override public DataDiff<Object> fold(DataDiff<Object> a, DataDiff<Object> b) {
            return DataDiff.<Object>create(t -> b.apply(a.apply(t)),
                                           t -> a.undo(b.undo(t)));
        }
    }

    @Test
    void coveringOpsCollapseToNetReplaceWithStartOld() {
        List<Oplog> ops = Arrays.asList(
                Oplog.replace(p("a"), s(1), s(2)),
                Oplog.replace(p("a"), s(2), s(3)),
                Oplog.replace(p("a"), s(3), s(9)));
        List<Oplog> out = OplogFold.fold(ops, noTypes());
        assertEquals(1, out.size());
        assertEquals(Oplog.Kind.REPLACE, out.get(0).getKind());
        // old 必须是段起始值，不是最后一次替换的 old；否则反向应用回不到段起始
        assertEquals(1, out.get(0).getOldItem().getData());
        assertEquals(9, out.get(0).getNewItem().getData());
        assertEquals(3, ops.size(), "不得修改入参");
    }

    @Test
    void ancestorCoverConflictIsRejectedAndLaterDescendantsAreFine() {
        // 后代 ops 早于祖先整体覆盖：剪掉会破坏双向等价，本层明确拒绝
        assertThrows(OplogFold.UnsupportedSegmentException.class,
                () -> OplogFold.fold(Arrays.asList(
                        Oplog.replace(p("a", "x"), s(1), s(2)),
                        Oplog.insert(p("a", "y"), s(3)),
                        Oplog.replace(p("a"), s(10), s(20)),
                        Oplog.insert(p("a", "z"), s(4))), noTypes()));
        // 祖先覆盖在先、后代在后：op-compare 天然保持应用顺序，可折叠
        List<Oplog> out = OplogFold.fold(Arrays.asList(
                Oplog.replace(p("a"), s(10), s(20)),
                Oplog.insert(p("a", "z"), s(4))), noTypes());
        assertEquals(Arrays.asList("REPLACE:[a]:10:20", "INSERT:[a, z]:-:4"), sig(out));
    }

    @Test
    void existenceFlipKeepsOnlyLastSegment() {
        // 不存在 → 存在 → 不存在：净变换恒等，零条 op
        assertTrue(OplogFold.fold(Arrays.asList(
                Oplog.insert(p("a"), s(7)),
                Oplog.delete(p("a"), s(7))), noTypes()).isEmpty());
        // 存在 → 不存在 → 存在：净 REPLACE，old 取段起始值
        List<Oplog> out = OplogFold.fold(Arrays.asList(
                Oplog.delete(p("a"), s(1)),
                Oplog.insert(p("a"), s(8))), noTypes());
        assertEquals(1, out.size());
        assertEquals(Oplog.Kind.REPLACE, out.get(0).getKind());
        assertEquals(1, out.get(0).getOldItem().getData());
        assertEquals(8, out.get(0).getNewItem().getData());
    }

    @Test
    void foldableTypeCompositesDiffs() {
        List<Oplog> ops = Arrays.asList(
                Oplog.diff(p("a"), TK, shift(1)),
                Oplog.diff(p("a"), TK, shift(2)));
        List<Oplog> out = OplogFold.fold(ops, foldableTypes());
        assertEquals(1, out.size());
        assertEquals(Oplog.Kind.DIFF, out.get(0).getKind());
        // getDiff() 返回 DataDiff<?>：apply / undo 的形参是 capture-of-?，
        // 收不下 int。夹具的差分载荷是 Integer 语义，显式转型到具体泛型。
        @SuppressWarnings("unchecked")
        DataDiff<Integer> dd = (DataDiff<Integer>) out.get(0).getDiff();
        assertEquals(3, (int) dd.apply(0));
        assertEquals(0, (int) dd.undo(3), "双向等价：undo 不能丢");
    }

    @Test
    void nonFoldableTypeKeepsFullDiffSequence() {
        List<Oplog> ops = Arrays.asList(
                Oplog.diff(p("a"), TK, shift(1)),
                Oplog.diff(p("a"), TK, shift(2)),
                Oplog.diff(p("a"), TK, shift(3)));
        // 注册表未命中该 typeKey：默认不可折叠，保留完整差分序列、不退成 REPLACE
        List<Oplog> out = OplogFold.fold(ops, noTypes());
        assertEquals(3, out.size());
        for (Oplog op : out) assertEquals(Oplog.Kind.DIFF, op.getKind());
        assertEquals(sig(ops), sig(out));
    }

    @Test
    void outputIsStableOpCompareOrder() {
        // 只验输出序：多 path / 多 category / 含同 path 覆盖消去，
        // 且不构造「后代早于祖先整体覆盖」这类保守边界段。
        List<Oplog> ops = Arrays.asList(
                Oplog.insert(p("b", 2L), s(1)),
                Oplog.delete(p("a", 1L), s(2)),
                Oplog.replace(p("a", 0L), s(3), s(4)),
                Oplog.replace(p("a", 0L), s(4), s(6)),
                Oplog.insert(p("c"), s(5)));
        List<Oplog> first = OplogFold.fold(ops, noTypes());
        List<Oplog> sorted = new ArrayList<>(first);
        sorted.sort(OplogFold.opCompare());
        assertEquals(sig(sorted), sig(first), "输出已是 op-compare 序");
        assertEquals(sig(first), sig(OplogFold.fold(ops, noTypes())), "同输入产同序");
    }

    @Test
    void unsupportedSegmentIsRejectedNotApproximated() {
        // INSERT 之后接 DIFF：op-compare 的 category 会打乱依赖
        assertThrows(OplogFold.UnsupportedSegmentException.class,
                () -> OplogFold.fold(Arrays.asList(
                        Oplog.insert(p("a"), s(1)),
                        Oplog.diff(p("a"), TK, shift(1))), foldableTypes()));
        // 段起始由 DIFF 提供、随后又来覆盖型 op：缺 old 载荷
        assertThrows(OplogFold.UnsupportedSegmentException.class,
                () -> OplogFold.fold(Arrays.asList(
                        Oplog.diff(p("a"), TK, shift(1)),
                        Oplog.replace(p("a"), s(1), s(2))), foldableTypes()));
        // 祖先覆盖冲突：后代 ops 早于祖先整体覆盖
        assertThrows(OplogFold.UnsupportedSegmentException.class,
                () -> OplogFold.fold(Arrays.asList(
                        Oplog.insert(p("a", "x"), s(1)),
                        Oplog.replace(p("a"), s(10), s(20))), noTypes()));
        // 净恒等段的严格后代仍有净 INSERT：折叠会让后代从空基线重建容器
        assertThrows(OplogFold.UnsupportedSegmentException.class,
                () -> OplogFold.fold(Arrays.asList(
                        Oplog.insert(p("a"), s(3)),
                        Oplog.delete(p("a"), s(3)),
                        Oplog.insert(p("a", "y"), s(2))), noTypes()));
        // 深层 path 净恒等但自身 INSERT 曾隐式建出父容器
        assertThrows(OplogFold.UnsupportedSegmentException.class,
                () -> OplogFold.fold(Arrays.asList(
                        Oplog.insert(p("b", 0L), s(3)),
                        Oplog.delete(p("b", 0L), s(3))), noTypes()));
    }

    @Test
    void credentialsAreCollectableFromFoldedOps() {
        Owned o1 = new Owned(), o2 = new Owned(), o3 = new Owned();
        List<Oplog> ops = Arrays.asList(
                Oplog.replace(p("a"), DataItem.instance(o1), DataItem.instance(o2)),
                Oplog.replace(p("a"), DataItem.instance(o2), DataItem.instance(o3)),
                Oplog.replace(p("b"), DataItem.instance(o3), DataItem.instance(o3)));
        List<Oplog> out = OplogFold.fold(ops, noTypes());
        Set<IDataOwnship> creds = DataOwnship.credentialsOf(out);
        // 净 REPLACE 的 old 取段起始值，o1 必须保留（undo 才回得到段起始）；
        // 中间载荷 o2 被消去；同一凭据 o3 两个 path 只算一份（身份去重）。
        assertTrue(creds.contains(o1));
        assertFalse(creds.contains(o2));
        assertTrue(creds.contains(o3));
        assertEquals(2, creds.size());
        // 折叠器本身不做 shared / release，凭据仍由调用方在交接点处理
        assertEquals(0, o1.freed.get());
        assertEquals(0, o2.freed.get());
        assertEquals(0, o3.freed.get());
    }
}
