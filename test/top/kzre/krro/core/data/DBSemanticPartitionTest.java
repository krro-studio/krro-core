package top.kzre.krro.core.data;

import clojure.lang.Keyword;
import clojure.lang.RT;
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

/**
 * <b>B 段语义分割引擎</b>的封闭模型测试：只测 Java 契约，不加载 Clojure
 * 求值内核。验引擎按值树计算、划分性质（不重叠 + 覆盖全部路径）、纯函数、
 * 静态路径模式退化特例、无引擎整体一组、LCA 基准共用划分、违约拒绝。
 *
 * <p>引擎只做分组；合并的图上冲突与领域识别层属于 C 段，本类不测合并。
 */
@Execution(ExecutionMode.SAME_THREAD)
class DBSemanticPartitionTest {

    private static final Keyword MESH = Keyword.intern("mesh");
    private static final Keyword RIG = Keyword.intern("rig");
    private static final Keyword ANIM = Keyword.intern("anim");
    private static final Keyword WHOLE = Keyword.intern("whole-object");

    private static List<Object> p(Object... ks) { return Arrays.asList(ks); }

    private static Set<List<Object>> prefixes(List<Object>... ps) {
        Set<List<Object>> s = new LinkedHashSet<>();
        s.addAll(Arrays.asList(ps));
        return s;
    }

    /** 3D 场景值树：实例/IProxy 是裸叶子，分组只到路径前缀、不进实例内部。 */
    private static DataItem scene() {
        return DataItem.map(RT.map(
                "mesh", RT.map("verts", "V", "topo", "T", "uv", "U"),
                "rig", RT.map("bones", "B", "weights", "W"),
                "anim", RT.map("clips", "C", "tracks", "K")));
    }

    /** 按职能分三组（项目工作流约定）。引擎认识整个 DB 的路径空间。 */
    private static DBSemanticEngine byRole() {
        return valueTree -> {
            // IPersistentMap 接口没有 keySet()（那是 APersistentMap / java.util.Map
            // 实现层的便利方法）；与 DBSemanticPartition.walk 一致走 IMapEntry 遍历。
            Set<Object> roots = new LinkedHashSet<>();
            for (Object e : (clojure.lang.IPersistentMap) valueTree.getData()) {
                roots.add(((clojure.lang.IMapEntry) e).getKey());
            }
            assertEquals(new LinkedHashSet<>(Arrays.asList("mesh", "rig", "anim")), roots,
                    "引擎吃整棵顶层值树，不是几个类型");
            return new DBSemanticPartition(Arrays.asList(
                    new DBSemanticBlock(MESH, prefixes(p("mesh"))),
                    new DBSemanticBlock(RIG, prefixes(p("rig"))),
                    new DBSemanticBlock(ANIM, prefixes(p("anim")))));
        };
    }

    /** 按对象分：一人一对象，全部一组，安全优先。 */
    private static DBSemanticEngine byObject() {
        return valueTree -> new DBSemanticPartition(Collections.singletonList(
                new DBSemanticBlock(WHOLE, prefixes(Collections.<Object>emptyList()))));
    }

    /** 静态路径模式：按值树计算的退化特例，忽略值树内容。 */
    private static final DBSemanticEngine STATIC = valueTree -> byRole().partition(valueTree);

    @SafeVarargs
    private static List<Oplog> ops(List<Object>... paths) {
        List<Oplog> out = new ArrayList<>();
        for (List<Object> path : paths) {
            out.add(Oplog.replace(path, DataItem.scalar("old"), DataItem.scalar("new")));
        }
        return out;
    }

    private static Set<Keyword> touched(DBSemanticPartition part, List<Oplog> ops) {
        Set<Keyword> ids = new LinkedHashSet<>();
        for (Oplog op : ops) ids.add(part.groupOf(op.getPath()));
        return ids;
    }

    @Test
    void partitionIsDisjointAndCoversAllPaths() {
        DataItem tree = scene();
        DBSemanticPartition part = byRole().partition(tree);
        assertTrue(part.validate(tree), "划分必须不重叠且覆盖全部路径");
        assertEquals(new LinkedHashSet<>(Arrays.asList(MESH, RIG, ANIM)), part.groupIds());
        assertEquals(MESH, part.groupOf(p("mesh", "topo")));
        assertEquals(RIG, part.groupOf(p("rig", "weights")));
        assertEquals(ANIM, part.groupOf(p("anim", "clips")));
        // 图上冲突判据：不相交组可并行，相交组冲突
        assertTrue(Collections.disjoint(touched(part, ops(p("mesh", "topo"))),
                                        touched(part, ops(p("rig", "weights")))));
        assertEquals(touched(part, ops(p("mesh", "topo"))), touched(part, ops(p("mesh", "uv"))),
                "同组相交 ⇒ 图冲突");
    }

    @Test
    void engineIsPureFunctionAndDoesNotMutateValueTree() {
        DataItem tree = scene();
        String before = RT.printString(tree.getData());
        DBSemanticEngine eng = byRole();
        assertEquals(eng.partition(tree), eng.partition(tree), "同一值树必得同一划分");
        assertEquals(eng.partition(tree).getBlocks(), eng.partition(tree).getBlocks());
        assertEquals(before, RT.printString(tree.getData()), "引擎不改入参");
    }

    @Test
    void staticPathPatternIsDegenerateCase() {
        DataItem tree = scene();
        assertEquals(byRole().partition(tree), STATIC.partition(tree),
                "静态路径模式只是按值树计算的退化特例");
        assertTrue(STATIC.partition(tree).validate(tree));
    }

    @Test
    void byObjectIsSingleGroup() {
        DataItem tree = scene();
        DBSemanticPartition part = byObject().partition(tree);
        assertTrue(part.validate(tree));
        assertEquals(Collections.singleton(WHOLE), part.groupIds());
        assertEquals(WHOLE, part.groupOf(p("anim", "tracks")), "空前缀覆盖全部路径");
        assertEquals(touched(part, ops(p("mesh", "topo"))), touched(part, ops(p("rig", "weights"))),
                "一组时两分支必然同组，退化为全冲突");
    }

    @Test
    void noEngineSpecIsWholeGroup() {
        DataTypeRegistry types = new DataTypeRegistry(Collections.<IDataType<?>>emptyList());
        // 3 参构造器保留：现存 Clojure (DBSpec. ...) / Kotlin DBSpec(...) 零改动
        DBSpec spec = new DBSpec(Keyword.intern("junit.scene"), types, scene());
        assertSame(DBSemanticEngine.WHOLE, spec.getEngine());
        DBSemanticPartition part = spec.getEngine().partition(spec.getSeed());
        assertTrue(part.validate(spec.getSeed()));
        assertEquals(Collections.singleton(DBSemanticEngine.WHOLE_GROUP), part.groupIds());

        DBSpec withEngine = new DBSpec(Keyword.intern("junit.scene2"), types, scene(), byRole());
        assertEquals(byRole().partition(scene()), withEngine.getEngine().partition(scene()));
        assertThrows(IllegalArgumentException.class,
                () -> new DBSpec(Keyword.intern("bad"), types, scene(), null),
                "引擎不得为 null");
    }

    @Test
    void lcaBaselinePartitionIsSharedByBothBranches() {
        DataItem lca = scene();
        DataItem branchA = DataItem.map(RT.map(
                "mesh", RT.map("verts", "V", "topo", "T2", "uv", "U"),
                "rig", RT.map("bones", "B", "weights", "W"),
                "anim", RT.map("clips", "C", "tracks", "K")));
        DataItem branchB = DataItem.map(RT.map(
                "mesh", RT.map("verts", "V", "topo", "T", "uv", "U"),
                "rig", RT.map("bones", "B", "weights", "W2"),
                "anim", RT.map("clips", "C", "tracks", "K")));
        assertNotEquals(RT.printString(branchA.getData()), RT.printString(branchB.getData()));
        DBSemanticPartition part = byRole().partition(lca);
        assertTrue(part.validate(branchA) && part.validate(branchB),
                "两分支值树不同，仍共用 LCA 基准上的一份划分");
        assertEquals(MESH, part.groupOf(p("mesh", "topo")));
        assertEquals(RIG, part.groupOf(p("rig", "weights")));
    }

    @Test
    void invalidPartitionIsRejected() {
        DataItem tree = scene();
        // 重叠：两条前缀都覆盖 [mesh, topo]
        DBSemanticPartition overlap = new DBSemanticPartition(Arrays.asList(
                new DBSemanticBlock(MESH, prefixes(p("mesh"))),
                new DBSemanticBlock(RIG, prefixes(p("mesh", "topo"), p("rig"))),
                new DBSemanticBlock(ANIM, prefixes(p("anim")))));
        assertFalse(overlap.validate(tree));
        assertThrows(IllegalArgumentException.class, () -> overlap.groupOf(p("mesh", "topo")));

        // 覆盖不全：缺 [anim] 整组
        DBSemanticPartition gap = new DBSemanticPartition(Arrays.asList(
                new DBSemanticBlock(MESH, prefixes(p("mesh"))),
                new DBSemanticBlock(RIG, prefixes(p("rig")))));
        assertFalse(gap.validate(tree));
        assertThrows(IllegalArgumentException.class, () -> gap.groupOf(p("anim", "clips")));

        // 引擎抛异常也属违约，由调用方转普通 error，不猜不补分组
        DBSemanticEngine broken = valueTree -> { throw new IllegalStateException("bad engine"); };
        assertThrows(IllegalStateException.class, () -> broken.partition(tree));
    }
}
