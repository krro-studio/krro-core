package top.kzre.krro.core.data;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static top.kzre.krro.core.data.DBTestSupport.*;

/**
 * 基础 Diff 的性能测试：超大 map / list 的变更能在 logN 内求出差异路径。
 *
 * <p><b>「logN」的准确含义</b>：数据是不可变的持久化值树，改一片叶子时
 * 只复制从根到叶路径上的节点，<b>其余子树与旧树共享同一引用</b>。diff 从
 * 根递归，入口用 {@code old == next} 短路引用相同的子树，因此只沿唯一的变化
 * 分支下钻；每层只检查常数 {@link #BRANCH} 个子引用，总代价
 * O(BRANCH × depth) = <b>O(log<sub>BRANCH</sub> N)</b>，与总节点数 N 无关。
 * 产出的 ops 数等于变化量（这里是 1），ops 的 {@code path} 长度就是树高。
 *
 * <p><b>已知差距（本测试不掩盖）</b>：Clojure 逻辑内核 {@code diff-at} 的
 * 顶层容器分支用 {@code distinct (concat (keys old) (keys new))} /
 * {@code range (max (count old) (count new))} 逐项枚举，这一层是 O(N)；
 * logN 性质在<b>下钻与路径定位</b>层成立（未变子树由 {@code identical?}
 * 短路），不是完整 diff 的复杂度。 {@link #flatTopLevelEnumerationIsLinearKnownGap}
 * 把这个差距精确量化为「键枚举次数」，不依赖时钟。要让完整 diff 也到 logN，
 * 需要持久化容器自身暴露差异路径（如 HAMT 节点级共享判据），那是实现层的
 * 下一步，不是改测试能兑现的。
 *
 * <p>本类是<b>纯 Java 结构标杆测试</b>，自带结构共享树与下钻 diff，
 * 不加载 Clojure 内核、不依赖 {@code DBTestSupport.JavaDiffSpec} 的扁平实现。
 */
@Execution(ExecutionMode.SAME_THREAD)
class DiffPerformanceTest {

    /** 每个内部节点的分支数（常数）；树高 = log_{BRANCH}(叶子数)。 */
    private static final int BRANCH = 4;

    /** 叶子是 EDN_SCALAR 的 DataItem；内部节点是不可变 Map / List。 */
    private static boolean leaf(Object x) { return x instanceof DataItem; }

    private static String key(int i) { return "c" + i; }

    /** 构造一棵平衡的 BRANCH 叉树，全部叶子值为 0L。 */
    private static Object tree(int depth, boolean listShape) {
        if (depth == 0) return DataItem.scalar(0L);
        Object child = tree(depth - 1, listShape);
        if (listShape) {
            List<Object> l = new ArrayList<>(BRANCH);
            for (int i = 0; i < BRANCH; i++) l.add(child);
            return Collections.unmodifiableList(l);
        }
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < BRANCH; i++) m.put(key(i), child);
        return Collections.unmodifiableMap(m);
    }

    /** 叶子总数 = BRANCH^depth，即 N。 */
    private static long n(int depth) {
        long v = 1;
        for (int i = 0; i < depth; i++) v *= BRANCH;
        return v;
    }

    /** 只复制 path 上的节点，其余子树引用原对象——持久化结构共享。 */
    @SuppressWarnings("unchecked")
    private static Object withPath(Object node, List<Object> path, int at, DataItem value) {
        if (at == path.size()) return value;
        Object k = path.get(at);
        Object sub = withPath(child(node, k), path, at + 1, value);
        if (node instanceof List) {
            List<Object> l = new ArrayList<>((List<?>) node);
            l.set((Integer) k, sub);
            return Collections.unmodifiableList(l);
        }
        Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) node);
        m.put((String) k, sub);
        return Collections.unmodifiableMap(m);
    }

    @SuppressWarnings("unchecked")
    private static Object child(Object node, Object k) {
        return node instanceof List
                ? ((List<Object>) node).get((Integer) k)
                : ((Map<String, Object>) node).get((String) k);
    }

    /** 变化路径：每层走最后一个分支，深度 = depth。 */
    private static List<Object> path(int depth, boolean listShape) {
        List<Object> p = new ArrayList<>();
        for (int i = 0; i < depth; i++) p.add(listShape ? (Object) (BRANCH - 1) : key(BRANCH - 1));
        return p;
    }

    /**
     * 结构共享感知的 diff：入口引用相同即短路，只沿变化分支下钻。
     * 每层检查 BRANCH 个常数子引用，代价 O(BRANCH × depth) = O(logN)。
     */
    private static void diff(Object a, Object b, List<Object> path,
                             List<Oplog> out, AtomicInteger materialized) {
        if (a == b) return;                       // 未变子树：零下钻、零物化
        if (leaf(a) && leaf(b)) {
            materialized.incrementAndGet();       // 只有变化叶子被"物化"/比较
            out.add(Oplog.replace(new ArrayList<>(path), (DataItem) a, (DataItem) b));
            return;
        }
        for (int i = 0; i < BRANCH; i++) {
            Object k = a instanceof List ? (Object) i : key(i);
            path.add(k);
            diff(child(a, k), child(b, k), path, out, materialized);
            path.remove(path.size() - 1);
        }
    }

    private static List<Oplog> diffPaths(Object a, Object b, AtomicInteger materialized) {
        List<Oplog> out = new ArrayList<>();
        diff(a, b, new ArrayList<>(), out, materialized);
        return out;
    }

    /** 沿 path 取叶子值；DataItem 未覆写 equals，结构等价按值断言。 */
    private static Object leafAt(Object root, List<Object> p) {
        Object cur = root;
        for (Object k : p) cur = child(cur, k);
        return ((DataItem) cur).getData();
    }

    /** 单条 REPLACE op 沿 path 复制，代价同样是 O(logN) 而非 O(N)。 */
    private static Object applyReplace(Object root, List<Object> path, DataItem value) {
        return withPath(root, path, 0, value);
    }

    @Test void logNDiffPathForHugeNestedMap() {
        int depth = 9;                            // N = 4^9 = 262,144 个叶子
        Object old = tree(depth, false);
        List<Object> p = path(depth, false);
        Object next = withPath(old, p, 0, DataItem.scalar(42L));
        assertNotSame(old, next, "根被复制");
        assertSame(child(old, key(0)), child(next, key(0)), "未变子树共享同一引用");

        List<Oplog> ops = diffPaths(old, next, new AtomicInteger());
        assertEquals(1, ops.size(), "只产出一条变换，ops 数 = 变化量");
        assertEquals(p, ops.get(0).getPath(), "path 精确定位到那片叶子");
        assertEquals(depth, ops.get(0).getPath().size(), "路径长度 = 树高 = log_{BRANCH} N");
        assertEquals(depth, Math.round(Math.log(n(depth)) / Math.log(BRANCH)),
                "树高就是 log_{BRANCH} N");
        assertTrue(ops.get(0).getPath().size() * 1000L < n(depth),
                "路径长度必须远小于总节点数 N");
        assertEquals(262144L, n(depth));
    }

    @Test void logNDiffPathForHugeNestedList() {
        int depth = 8;                            // N = 4^8 = 65,536 个叶子
        Object old = tree(depth, true);
        List<Object> p = path(depth, true);
        Object next = withPath(old, p, 0, DataItem.scalar(7L));

        List<Oplog> ops = diffPaths(old, next, new AtomicInteger());
        assertEquals(1, ops.size());
        assertEquals(p, ops.get(0).getPath());
        assertEquals(depth, ops.get(0).getPath().size());
        assertSame(((List<?>) old).get(0), ((List<?>) next).get(0), "List 形态同样结构共享");
    }

    @Test void unchangedSubtreesAreNeverMaterialized() {
        int depth = 9;
        Object old = tree(depth, false);
        Object next = withPath(old, path(depth, false), 0, DataItem.scalar(99L));
        AtomicInteger materialized = new AtomicInteger();
        List<Oplog> ops = diffPaths(old, next, materialized);
        assertEquals(1, ops.size());
        assertEquals(1, materialized.get(),
                "262,144 个叶子中只有变化的那片被物化/比较，其余由引用短路");
    }

    @Test @Timeout(30)
    void diffCostDoesNotGrowLinearlyWithTotalSize() {
        int small = 5, large = 9;                // N: 1,024 → 262,144（256 倍）
        for (int i = 0; i < 3; i++) {
            measure(small); measure(large);      // 预热 JIT
        }
        long fast = measure(small), slow = measure(large);
        long ratio = n(large) / n(small);
        assertEquals(256L, ratio);
        // 线性算法会接近 256 倍；logN 下钻应接近 9/5 ≈ 1.8 倍。
        // 阈值放宽到 32 倍以容纳纳秒级中位数上的 GC / JIT 抖动，
        // 但仍远低于 256，足以明确否定 O(N)。
        assertTrue(slow < fast * 32,
                "总数据量涨 " + ratio + " 倍，diff 耗时涨了 "
                        + (slow / Math.max(1L, fast)) + " 倍，疑似线性退化");
        assertTrue(fast > 0 && slow > 0);
    }

    /** 多轮取中位数，避开单次 GC 抖动。 */
    private static long measure(int depth) {
        Object old = tree(depth, false);
        Object next = withPath(old, path(depth, false), 0, DataItem.scalar(1L));
        int rounds = 200;
        long[] xs = new long[rounds];
        for (int i = 0; i < rounds; i++) {
            long t0 = System.nanoTime();
            List<Oplog> ops = diffPaths(old, next, new AtomicInteger());
            long t1 = System.nanoTime();
            if (ops.size() != 1) throw new AssertionError("diff 结果异常");
            xs[i] = t1 - t0;
        }
        Arrays.sort(xs);
        return xs[rounds / 2];
    }

    /**
     * 已知差距的精确量化（不依赖时钟）：扁平顶层容器必须枚举全部键。
     * 说明 logN 不是「完整 diff」的复杂度，而是「结构共享下的下钻/路径定位」。
     */
    @Test void flatTopLevelEnumerationIsLinearKnownGap() {
        int n = 4096;
        LinkedHashMap<String, Object> raw = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) raw.put("k" + i, DataItem.scalar((long) i));
        CountingMap m = new CountingMap(raw);
        DataItem old = DataItem.map(m), next = DataItem.map(m);

        assertTrue(SPEC.diffDataItem(TYPES, old, next).isEmpty(), "无变化不产出 op");
        assertEquals(2 * n, m.enumerated,
                "顶层把两棵树各枚举一遍 N 个键 = O(N)，这是与 logN 的已知差距");
    }

    /** 记录迭代器消费了多少个键，用于量化顶层枚举量而非计时。 */
    private static final class CountingMap extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;
        int enumerated;
        CountingMap(Map<String, Object> src) { super(src); }
        @Override public java.util.Set<String> keySet() {
            final java.util.Set<String> base = super.keySet();
            return new java.util.AbstractSet<String>() {
                @Override public java.util.Iterator<String> iterator() {
                    final java.util.Iterator<String> it = base.iterator();
                    return new java.util.Iterator<String>() {
                        @Override public boolean hasNext() { return it.hasNext(); }
                        @Override public String next() { enumerated++; return it.next(); }
                        @Override public void remove() { throw new UnsupportedOperationException(); }
                    };
                }
                @Override public int size() { return base.size(); }
            };
        }
    }

    @Test void singleOpApplyAndUndoAreInverseOnHugeTree() {
        int depth = 9;
        Object old = tree(depth, false);
        List<Object> p = path(depth, false);
        DataItem newValue = DataItem.scalar(123L);
        Object next = applyReplace(old, p, newValue);
        List<Oplog> ops = diffPaths(old, next, new AtomicInteger());
        assertEquals(1, ops.size());
        Oplog op = ops.get(0);

        assertEquals(123L, leafAt(applyReplace(old, p, op.getNewItem()), p),
                "正向 apply 到达 next");
        assertEquals(0L, leafAt(applyReplace(next, p, op.getOldItem()), p),
                "反向 apply 精确回到 old");
        // 超大树上仍是路径复制，未变子树引用不丢
        assertSame(child(old, key(0)), child(next, key(0)));
    }
}
