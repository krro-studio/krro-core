package top.kzre.krro.core.data;

import clojure.lang.Keyword;
import clojure.lang.Symbol;

import java.net.URI;
import java.util.*;

/**
 * <b>krro-core 唯一的结构应用器</b>：把一段 {@link Oplog} 序列包装为
 * {@link DataItemDiff}，并同时实现 {@link DatabaseDiff} 契约标记。
 * 这是 {@link Databases#wrapDataItemDiff(DataTypeRegistry, List)} 的返回类型，也是
 * Clojure 逻辑内核求出 ops 后交付给求值链的唯一实现。
 *
 * <p><b>为什么只有这一份</b>：{@code Oplog} 是 core 的封闭 Java 值类型，
 * {@code path} 是 {@code List<Object>}、{@code old/new} 是 {@link DataItem}、
 * {@link Oplog.Kind#DIFF} 直接持有 {@link DataDiff} 内存对象；而 Clojure 的
 * PersistentMap / PersistentVector 本身就实现 {@link Map} / {@link List}，
 * 值树形态无需任何语言间转换。结构应用所需信息全在 Java 侧，因此
 * {@code data.clj} 只负责<b>计算</b>结构差分（{@code diff-at} 产出 ops），
 * 不再 reify 两份 apply / inverse，也不再有 {@code wrap-value} 的容器转换。
 * 一个类、一个方向标志表达正向与反向，不重写第二遍。
 *
 * <p><b>两个接口一个实现</b>：{@link DatabaseDiff} 是数据库根级变换的
 * 契约标记，{@link DataItemDiff} 是通用契约；本类同时实现二者，
 * {@code forward} 表达应用方向，{@link #inverse()} 返回翻转方向的同类实例。
 * 门面 {@code createDatabaseDiff} 的 {@code instanceof DatabaseDiff} 校验
 * 因此成立，而 {@code createDataItemDiff} / {@code wrap} 仍只声明通用契约
 * ——静态类型区分不因共享实现类而失效。impl 侧读盘恢复求值能力也只经
 * {@link Databases#wrapDataItemDiff}，不碰裸列表跨桥求值。
 *
 * <p><b>与值树模型的同构口径</b>：
 * <ul>
 *   <li>值树：裸标量叶子、{@link DataItem} 的 INSTANCE 叶子、裸
 *       {@link Map} / {@link List} 容器；顶层应用结果由 {@code toTopItem}
 *       用 {@link DataKind#MAP} / {@link DataKind#VECTOR} /
 *       {@link DataKind#EDN_SCALAR} 标注为带形态标记的数据项。</li>
 *   <li><b>不修改入参、不递归包装</b>：base 根与 op 载荷各经
 *       {@code toValue} 归一<b>一层</b>（DataItem → 合法值，INSTANCE 叶子
 *       保留标记），随后路径上的容器由 {@code assocIn} 逐层复制，
 *       <b>其余子树引用原样共享、形态一概不动</b>；只有 DIFF 命中的那片
 *       叶子由 {@code wrapLeaf} 补回 INSTANCE 标记。整个应用是
 *       O(路径长度 × 分支数)，不是 O(N) 全树转换。</li>
 *   <li>ops 按 {@code OP_COMPARE} 全序排序后应用：深度升序 →
 *       DELETE(0) / REPLACE·DIFF(1) / INSERT(2) → DELETE 组按 path 降序、
 *       其余按 path 升序。反向执行走同一排序的严格逆序，保证互逆。</li>
 *   <li>path 为空表示整棵树根替换：显式分派，不委托 {@code assoc-in}
 *       家族（后者对空 path 会以 nil 为键再包一层 map）。根路径 DELETE /
 *       反向 INSERT 无定义，明确报错。</li>
 *   <li>DIFF 走 {@code Databases.realize} 后 {@code DataDiff.apply/undo}，
 *       不做字节往返；{@code typeKey} 只为落盘标识，内存执行不读取。</li>
 * </ul>
 *
 * <p>nil 是合法 EDN 标量；标量 tag 集与 {@code DBCodecV1} 一致
 * （Boolean / Number / String / Keyword / Symbol / Character / UUID /
 * Date / URI）。<b>标量糖</b>：裸标量在容器子项里原样保留，不包
 * {@link DataItem#scalar(Object)} 这类包装，减少构造与 GC 压力；只有
 * 非标量叶子（类型化实例 / 代理）包回 {@link DataKind#INSTANCE}，
 * 以及顶层结果（path 根）必须是一个带形态标记的 {@link DataItem}。
 */
final class DataItemDiffImpl implements DatabaseDiff, DataItemDiff {

    private final DataTypeRegistry types;
    private final List<Oplog> ops;
    private final boolean forward;

    /** 由 {@link Databases#wrapDataItemDiff} 调用；正向应用。 */
    DataItemDiffImpl(DataTypeRegistry types, List<Oplog> ops) { this(types, ops, true); }

    private DataItemDiffImpl(DataTypeRegistry types, List<Oplog> ops, boolean forward) {
        this.types = types;   // 结构应用不读取类型集；保留以便日后 DIFF 按类型集分派
        Objects.requireNonNull(ops, "ops");
        List<Oplog> copy = new ArrayList<>(ops);
        for (Oplog op : copy) Objects.requireNonNull(op, "op");
        this.ops = Collections.unmodifiableList(copy);
        this.forward = forward;
    }

    /** 保留的类型集（当前不参与结构应用）。同包可见，不进契约。 */
    DataTypeRegistry getTypes() { return types; }

    @Override public List<Oplog> getOps() { return ops; }
    @Override public boolean isEmpty() { return ops.isEmpty(); }

    /** 反向变换：翻转应用方向，仍是同一类、仍是接口表达。 */
    @Override public DataItemDiff inverse() { return new DataItemDiffImpl(types, ops, !forward); }

    @Override
    public DataItem apply(DataItem base) {
        Objects.requireNonNull(base, "base");
        List<Oplog> sorted = new ArrayList<>(ops);
        sorted.sort(OP_COMPARE);
        if (!forward) Collections.reverse(sorted);
        Object tree = toValue(base);
        for (Oplog op : sorted) tree = applyOp(tree, op, forward);
        return toTopItem(tree);
    }

    // ─────────────────────── 值树形态归一（只在 path 根一层） ───────────────────────

    /**
     * 把一个带形态标记的 {@link DataItem} 归一成<b>合法值</b>：裸标量糖、
     * 裸容器糖，或 {@link DataKind#INSTANCE} 叶子（保留 {@code DataItem}）。
     *
     * <p><b>只处理这一层，绝不递归</b>：{@code ->data-item} 只包装 path 根，
     * 其子项本来就是合法值形态（裸标量 / 裸 Map·List / INSTANCE 叶子）。
     * 因此对 base 根与 op 载荷各做一次即可；未参与 diff 的子树连碰都不碰，
     * 引用原样共享。这既省掉 O(N) 的全树复制，也不把不参与 diff 的部分
     * 重新包装一遍。
     */
    private static Object toValue(Object v) {
        if (v == null) return null;
        if (v instanceof DataItem) {
            DataItem it = (DataItem) v;
            switch (it.getKind()) {
                case EDN_SCALAR:
                case MAP:
                case VECTOR: return it.getData();   // 标量糖 / 容器糖
                case INSTANCE: return it;           // 实例叶子必须保留标记
                default: throw new IllegalStateException("Unknown DataKind: " + it.getKind());
            }
        }
        return v;   // 已是合法值（裸标量、裸容器）
    }

    /** 单个叶子值归一：非标量的裸实例包成 {@link DataKind#INSTANCE}，标量糖原样。 */
    private static Object wrapLeaf(Object v) {
        if (v == null || v instanceof DataItem || isScalar(v)) return v;
        return DataItem.instance(v);
    }

    /** 顶层签名固定为 DataItem：这是「path 根」的不得不包装——容器项由
     *  MAP / VECTOR 标注，标量由 EDN_SCALAR 标注。内部子项走糖形态。 */
    private static DataItem toTopItem(Object wrapped) {
        if (wrapped instanceof Map) return DataItem.map(wrapped);
        if (wrapped instanceof List) return DataItem.vector(wrapped);
        if (wrapped instanceof DataItem) return (DataItem) wrapped;
        return DataItem.scalar(wrapped);
    }

    private static boolean isScalar(Object v) {
        return v == null || v instanceof Boolean || v instanceof Number
                || v instanceof String || v instanceof Keyword || v instanceof Symbol
                || v instanceof Character || v instanceof UUID || v instanceof Date
                || v instanceof URI;
    }

    // ─────────────────────── op 应用 ───────────────────────

    private static Object applyOp(Object data, Oplog op, boolean fwd) {
        List<Object> p = op.getPath();
        boolean root = p == null || p.isEmpty();
        switch (op.getKind()) {
            case INSERT:
                return fwd ? setAt(data, p, toValue(op.getNewItem()))
                           : delAt(data, p, root, op);
            case DELETE:
                return fwd ? delAt(data, p, root, op)
                           : setAt(data, p, toValue(op.getOldItem()));
            case REPLACE:
                return setAt(data, p, toValue(fwd ? op.getNewItem() : op.getOldItem()));
            case DIFF:
                return updAt(data, p, root, op, fwd);
            default:
                throw new IllegalStateException("Unknown Oplog.Kind: " + op.getKind());
        }
    }

    private static Object setAt(Object data, List<Object> p, Object value) {
        if (p == null || p.isEmpty()) return value;
        return assocIn(data, p, 0, value);
    }

    private static Object delAt(Object data, List<Object> p, boolean root, Oplog op) {
        if (root) throw new IllegalStateException("根路径不允许 DELETE / 反向 INSERT: " + op);
        return dissocIn(data, p);
    }

    private static Object updAt(Object data, List<Object> p, boolean root,
                                Oplog op, boolean fwd) {
        Object target = root ? data : getIn(data, p);
        // 值树里 INSTANCE 叶子是 DataItem；取它的载荷交给 realize / DataDiff，
        // 结果只在这一层包回 INSTANCE 叶子，不再全树递归包装。
        Object leaf = target instanceof DataItem ? ((DataItem) target).getData() : target;
        @SuppressWarnings("unchecked")
        DataDiff<Object> dd = (DataDiff<Object>) op.getDiff();
        if (dd == null) throw new IllegalStateException("DIFF op 缺 DataDiff 载荷");
        Object realized = Databases.realize(leaf);
        Object result = fwd ? dd.apply(realized) : dd.undo(realized);
        return setAt(data, p, wrapLeaf(result));
    }

    @SuppressWarnings("unchecked")
    private static Object assocIn(Object data, List<Object> p, int i, Object value) {
        if (i == p.size()) return value;
        Object k = p.get(i);
        if (data instanceof Map) {
            Map<Object, Object> m = new LinkedHashMap<>((Map<Object, Object>) data);
            m.put(k, assocIn(m.get(k), p, i + 1, value));
            return m;
        }
        if (data instanceof List) {
            List<Object> l = new ArrayList<>((List<Object>) data);
            int idx = index(k, l.size(), true);
            while (l.size() <= idx) l.add(null);       // INSERT 允许在尾部扩展
            l.set(idx, assocIn(l.get(idx), p, i + 1, value));
            return l;
        }
        if (data == null || data instanceof DataItem || isScalar(data)) {
            throw new IllegalStateException("assoc-in 路径落到非容器值: " + p);
        }
        throw new IllegalStateException("assoc-in 遇到非法值形态: " + data.getClass());
    }

    @SuppressWarnings("unchecked")
    private static Object dissocIn(Object data, List<Object> p) {
        List<Object> pp = p.subList(0, p.size() - 1);
        Object k = p.get(p.size() - 1);
        Object parent = pp.isEmpty() ? data : getIn(data, pp);
        Object changed;
        if (parent instanceof List) {
            List<Object> l = new ArrayList<>((List<Object>) parent);
            int idx = index(k, l.size(), false);
            if (idx >= l.size()) throw new IllegalStateException("dissoc-in 下标越界: " + p);
            l.remove(idx);
            changed = l;
        } else if (parent instanceof Map) {
            Map<Object, Object> m = new LinkedHashMap<>((Map<Object, Object>) parent);
            m.remove(k);
            changed = m;
        } else {
            throw new IllegalStateException("dissoc-in 父节点不是容器: " + p);
        }
        return pp.isEmpty() ? changed : assocIn(data, pp, 0, changed);
    }

    private static Object getIn(Object data, List<Object> p) {
        Object cur = data;
        for (Object k : p) {
            if (cur instanceof Map) {
                cur = ((Map<?, ?>) cur).get(k);
            } else if (cur instanceof List) {
                int idx = index(k, ((List<?>) cur).size(), false);
                cur = idx < ((List<?>) cur).size() ? ((List<?>) cur).get(idx) : null;
            } else {
                throw new IllegalStateException("get-in 路径落到非容器值: " + p);
            }
        }
        return cur;
    }

    /** vector 键是封闭整数标量；归一到 int，不接受非整数键。 */
    private static int index(Object k, int size, boolean allowAppend) {
        if (!(k instanceof Number)) {
            throw new IllegalStateException("vector 路径键不是整数: " + k);
        }
        long n = ((Number) k).longValue();
        if (n < 0 || n > Integer.MAX_VALUE || (!allowAppend && n >= size)) {
            throw new IllegalStateException("vector 路径下标非法: " + n);
        }
        return (int) n;
    }

    // ─────────────────────── op-compare（与 data.clj 同构） ───────────────────────

    private static final Comparator<Oplog> OP_COMPARE = (a, b) -> {
        List<Object> pa = a.getPath() == null ? Collections.emptyList() : a.getPath();
        List<Object> pb = b.getPath() == null ? Collections.emptyList() : b.getPath();
        int d = Integer.compare(pa.size(), pb.size());         // 深度升序
        if (d != 0) return d;
        int ca = category(a), cb = category(b);
        int c = Integer.compare(ca, cb);
        if (c != 0) return c;
        int p = cmpPath(pa, pb);
        return ca == 0 ? -p : p;                              // DELETE 组反转 index 序
    };

    private static int category(Oplog op) {
        switch (op.getKind()) {
            case DELETE: return 0;
            case INSERT: return 2;
            default: return 1;                                // REPLACE / DIFF
        }
    }

    private static int cmpPath(List<Object> p, List<Object> q) {
        int n = Math.min(p.size(), q.size());
        for (int i = 0; i < n; i++) {
            int c = cmpKey(p.get(i), q.get(i));
            if (c != 0) return c;
        }
        return Integer.compare(p.size(), q.size());
    }

    /** number? 用数值比较，混合类型键退化成字符串比较，不抛 ClassCastException。 */
    private static int cmpKey(Object x, Object y) {
        if (x instanceof Number && y instanceof Number) {
            return Double.compare(((Number) x).doubleValue(), ((Number) y).doubleValue());
        }
        return String.valueOf(x).compareTo(String.valueOf(y));
    }
}
