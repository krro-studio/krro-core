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

    @SuppressWarnings("unchecked")
    private static Object leaf(Object v) {
        DataItem d = (DataItem) v;
        return d.getData();
    }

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
        DataItem base = mapRoot("k", item(0L), "list",
                DataItem.vector(new ArrayList<>(Arrays.asList(item("x")))));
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
                DataItem.vector(new ArrayList<>(Arrays.asList(item("a"), item("b")))))));
        List<Oplog> ops = Collections.singletonList(
                Oplog.replace(Arrays.asList((Object) 0L, 1L), item("b"), item("c")));
        DataItemDiff d = Databases.wrapDataItemDiff(types, ops);
        DataItem next = d.apply(base);
        assertEquals("c", leaf(at(next.getData(), 0L, 1L)));
        assertEquals("b", leaf(at(d.inverse().apply(next).getData(), 0L, 1L)));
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
