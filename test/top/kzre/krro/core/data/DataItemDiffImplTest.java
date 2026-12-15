package top.kzre.krro.core.data;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * core 唯一的结构应用器 {@link DataItemDiffImpl}：impl 侧读写盘所需的反向
 * 求值入口 {@link Databases#wrapDataItemDiff(DataTypeRegistry, List)} 的正确性测试。
 * Clojure 侧只计算 ops，不再有第二份应用器；本套件直接对 Java 实现验
 * 正反向互逆、根路径分派与排序，并与 data-test 的 diff-at 间接对拍。
 */
@Execution(ExecutionMode.SAME_THREAD)
class DataItemDiffImplTest {

    private final DataTypeRegistry types = new DataTypeRegistry(Collections.emptyList());

    @SuppressWarnings("unchecked")
    private static Object at(Object root, Object... path) {
        Object cur = root;
        for (Object k : path) {
            if (k instanceof Number) cur = ((List<Object>) cur).get(((Number) k).intValue());
            else cur = ((Map<Object, Object>) cur).get(k);
        }
        return cur;
    }

    private static DataItem item(Object v) {
        return DataItem.scalar(v);
    }

    /** 容器子项既可能是标量糖（裸值），也可能是 DataItem 叶子；取叶子值。 */
    private static Object leaf(Object v) {
        return v instanceof DataItem ? ((DataItem) v).getData() : v;
    }

    /** 顶层 MAP 项；子项是裸标量糖，不递归包 DataItem。 */
    private static DataItem mapRoot(Object... kv) {
        Map<Object, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return DataItem.map(m);
    }

    @Test
    void wrapReturnsTheSingleJavaApplicatorBehindTheInterface() {
        List<Oplog> ops = Arrays.asList(
                Oplog.insert(Arrays.asList((Object) "a"), item(1L)));
        DataItemDiff d = Databases.wrapDataItemDiff(types, ops);
        assertInstanceOf(DataItemDiffImpl.class, d);
        assertInstanceOf(DataItemDiff.class, d);
        assertInstanceOf(DatabaseDiff.class, d);
        assertEquals(1, d.getOps().size());
        assertFalse(d.isEmpty());
        assertTrue(Databases.wrapDataItemDiff(types, Collections.emptyList()).isEmpty());
        assertInstanceOf(DataItemDiff.class, d.inverse());
    }

    @Test
    void applyAndInverseAreMutuallyInverseOnAContainerRoot() {
        DataItem base = mapRoot("k", 0L, "list",
                new ArrayList<>(Arrays.asList("x")));
        List<Oplog> ops = Arrays.asList(
                Oplog.replace(Arrays.asList((Object) "k"), item(0L), item(7L)),
                Oplog.insert(Arrays.asList((Object) "n"), item("new")));
        DataItemDiff d = Databases.wrapDataItemDiff(types, ops);
        DataItem next = d.apply(base);
        assertEquals(7L, leaf(at(next.getData(), "k")));
        assertEquals("new", leaf(at(next.getData(), "n")));
        // 入参不被修改
        assertEquals(0L, leaf(at(base.getData(), "k")));
        assertNull(at(base.getData(), "n"));
        DataItem back = d.inverse().apply(next);
        assertEquals(0L, leaf(at(back.getData(), "k")));
        assertNull(at(back.getData(), "n"));
    }

    @Test
    void emptyPathReplacesTheWholeRootWithoutWrappingInAMap() {
        DataItem base = item(1L);
        List<Oplog> ops = Collections.singletonList(
                Oplog.replace(Collections.emptyList(), item(1L), item(2L)));
        DataItemDiff d = Databases.wrapDataItemDiff(types, ops);
        DataItem next = d.apply(base);
        assertEquals(DataKind.EDN_SCALAR, next.getKind());
        assertEquals(2L, next.getData());
        assertEquals(1L, d.inverse().apply(next).getData());
    }

    @Test
    void nestedVectorIndexIsAppliedAndUndoRestoresIt() {
        DataItem base = DataItem.vector(new ArrayList<>(Arrays.asList(
                new ArrayList<>(Arrays.asList("a", "b")))));
        List<Oplog> ops = Collections.singletonList(
                Oplog.replace(Arrays.asList((Object) 0L, 1L), item("b"), item("c")));
        DataItemDiff d = Databases.wrapDataItemDiff(types, ops);
        DataItem next = d.apply(base);
        assertEquals("c", leaf(at(next.getData(), 0L, 1L)));
        assertEquals("b", leaf(at(d.inverse().apply(next).getData(), 0L, 1L)));
    }

    @Test
    void scalarSugarKeepsContainerChildrenBare() {
        // 新写入的 op 由 Clojure ->data-item 产出：容器子项是裸标量糖
        Map<Object, Object> m = new LinkedHashMap<>();
        m.put("a", 1L);
        m.put("b", null);
        DataItem base = DataItem.map(m);
        assertTrue(base.getData() instanceof Map);
        assertFalse(((Map<?, ?>) base.getData()).get("a") instanceof DataItem);

        List<Oplog> ops = Arrays.asList(
                Oplog.replace(Arrays.asList((Object) "a"), item(1L), item(9L)),
                Oplog.insert(Arrays.asList((Object) "c"), item("new")));
        DataItemDiff d = Databases.wrapDataItemDiff(types, ops);
        DataItem next = d.apply(base);
        Map<?, ?> back = (Map<?, ?>) next.getData();
        assertEquals(9L, back.get("a"), "替换后仍是裸标量，不包 DataItem");
        assertEquals("new", back.get("c"));
        assertFalse(back.get("a") instanceof DataItem);
        assertFalse(back.get("c") instanceof DataItem);
        assertNull(back.get("b"), "裸 nil 子项保持糖形态");

        DataItem origin = d.inverse().apply(next);
        assertEquals(1L, ((Map<?, ?>) origin.getData()).get("a"));
        assertNull(((Map<?, ?>) origin.getData()).get("c"));
    }

    @Test
    void untouchedSubtreesShareReferencesAndAreNeverRewrapped() {
        Object instanceValue = new Object();
        DataItem instanceLeaf = DataItem.instance(instanceValue);
        List<Object> untouched = new ArrayList<>(Arrays.asList(1L, instanceLeaf));
        Map<Object, Object> root = new LinkedHashMap<>();
        root.put("untouched", untouched);
        root.put("changed", 0L);
        DataItem base = DataItem.map(root);

        List<Oplog> ops = Collections.singletonList(
                Oplog.replace(Collections.singletonList((Object) "changed"),
                        item(0L), item(9L)));
        DataItem next = Databases.wrapDataItemDiff(types, ops).apply(base);
        Map<?, ?> back = (Map<?, ?>) next.getData();

        assertNotSame(root, back, "路径上的容器逐层复制，不改写入参");
        assertSame(untouched, back.get("untouched"),
                "未参与 diff 的子树引用原样共享，不被重建");
        assertSame(instanceLeaf, ((List<?>) back.get("untouched")).get(1),
                "INSTANCE 叶子保持原有 DataItem，不拆也不重新包装");
        assertFalse(back.get("changed") instanceof DataItem, "命中那层是裸标量糖");
        assertEquals(9L, back.get("changed"));
    }

    @Test
    void diffOpWrapsOnlyTheHitLeafAsInstance() {
        Object instanceValue = new Object();
        Object resultValue = new Object();
        DataItem base = mapRoot("leaf", DataItem.instance(instanceValue), "other", 1L);
        DataDiff<Object> dd = new DataDiff<>(t -> resultValue, t -> instanceValue);
        List<Oplog> ops = Collections.singletonList(
                Oplog.diff(Collections.singletonList((Object) "leaf"),
                        clojure.lang.Keyword.intern("any"), dd));

        DataItem next = Databases.wrapDataItemDiff(types, ops).apply(base);
        Object hit = ((Map<?, ?>) next.getData()).get("leaf");
        assertInstanceOf(DataItem.class, hit, "非标量结果只在 DIFF 命中的这层包回 INSTANCE");
        assertEquals(DataKind.INSTANCE, ((DataItem) hit).getKind());
        assertSame(resultValue, ((DataItem) hit).getData());
        assertEquals(1L, ((Map<?, ?>) next.getData()).get("other"),
                "未参与的兄弟子项原样不动");
        assertSame(instanceValue,
                ((DataItem) ((Map<?, ?>) Databases.wrapDataItemDiff(types, ops)
                        .inverse().apply(next).getData()).get("leaf")).getData());
    }

    @Test
    void deepFirstOrderingIsStructuralNotInputOrder() {
        // 浅层 INSERT 先于深层 INSERT，否则浅层会覆盖已建内容
        DataItem base = mapRoot();
        List<Oplog> ops = Arrays.asList(
                Oplog.insert(Arrays.asList((Object) "a", "b"), item(2L)),
                Oplog.insert(Arrays.asList((Object) "a"),
                        DataItem.map(new LinkedHashMap<>())));
        DataItem next = Databases.wrapDataItemDiff(types, ops).apply(base);
        assertEquals(2L, leaf(at(next.getData(), "a", "b")));
    }
}
