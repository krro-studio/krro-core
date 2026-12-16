package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * <b>路径折叠代数</b>：把一段线性连续 COMMIT 的 {@link Oplog} 序列折成一组
 * 净 ops，使 {@code apply(fold(ops)) ≡ apply(ops)} 且<b>反向（undo）同样
 * 等价</b>。core 内的纯函数：无 IO、无状态、不递归值树、不进实例内部。
 *
 * <p><b>路径折叠不需要类型同意，实例折叠才需要</b>。同一 path 上的变换
 * 构成全序，后者覆盖前者；这正是「数据可 diff」的等价式——若它不成立，
 * diff 本身就不可能成立。{@link IDataType#foldable()} 只回答「本叶子内部
 * 的两次差分能否复合成一次差分」，不回答 path 能否覆盖。因此含不可折叠
 * 实例时照样覆盖消去，只是幸存的同 path DIFF 序列保留完整、不复合。
 *
 * <p><b>输入须按应用顺序</b>：各 COMMIT 组内按 {@link #opCompare()} 排序、
 * 组间按 COMMIT 先后拼接。调用方（{@code Compactor.mergeCommits} /
 * {@code foldHistory}）负责这一步；本类不重排跨组时序。
 *
 * <p><b>规则顺序</b>：
 * <ol>
 *   <li><b>祖先覆盖冲突判定</b>：{@code p} 的 INSERT / DELETE / REPLACE
 *       出现时，若 {@code p.*} 已有净状态（后代 ops 在时间上早于这次整体
 *       覆盖），这段<b>本层拒绝折叠</b>而不是剪掉它们。剪掉会让折叠后单组
 *       ops 的排序把后代 op 排到祖先覆盖之后（正向错），而留下又拿不到
 *       段起始的 old 载荷（反向错）——见下方保守边界；</li>
 *   <li><b>存在性翻转点</b>：翻转点之前的同 path 操作全部消去，最终净
 *       op 只取「段起始存在性 + 最后一次存在性」；段起始的 old 载荷由
 *       第一次操作给出，保证反向应用回到段起始而不是中间某一步；</li>
 *   <li><b>同 path 净操作</b>：留最后一次覆盖，后者覆盖前者；</li>
 *   <li><b>幸存 DIFF 序列</b>：按 {@link IDataType#foldable()} 两两复合，
 *       不可折叠则保留完整差分序列（<b>不退成整体 REPLACE</b>——实例是
 *       大块瓦片 / 3D 分块，整体替换反而写放大）；</li>
 *   <li><b>输出序</b>：按 {@link #opCompare()} 稳定排序，同输入产同序、
 *       融合节点 sha 可复现。</li>
 * </ol>
 *
 * <p><b>所有权</b>：本类不调用 {@link IDataOwnship#shared()} /
 * {@link IDataOwnship#release()}，不新开凭据交接点。类型复合若产出新载荷，
 * 由类型自己用 {@link DataDiff#create(IDiff, IDiff, java.util.Collection)}
 * 携带底层凭据；消去 / 保留的载荷仍由 {@link DataOwnship#credentialsOf}
 * 沿 Oplog 顶层载荷收集。折叠是历史重写，不新增 manager 侧释放点。
 *
 * <p><b>保守边界（第一层已知限制，属「复杂在优化」的后续项）</b>：四类
 * 组合本类抛 {@link UnsupportedSegmentException} 而不是产出不等价结果：
 * <ul>
 *   <li><b>祖先覆盖冲突</b>：后代 ops 早于祖先整体覆盖。剪掉它们则折叠后
 *       op-compare 把后代排到祖先之后、正向不等价；留下它们则净 REPLACE
 *       的 old 只能取祖先 op 自己记录的 old（覆盖发生时的值），不是段起始
 *       值，反向回不到段起始。<b>严格双向等价要求净 REPLACE 的 old 是段
 *       起始值</b>，而不求值拿不到它——真正的祖先剪枝需要补上段起始值树
 *       （{@code from} 位置的 CHECKPOINT 基线可直接给），留作后续优化。</li>
 *   <li><b>INSERT 之后接 DIFF</b>：op-compare 里 INSERT 的 category 晚于
 *       DIFF，单组 ops 排序会打乱依赖。</li>
 *   <li><b>段起始只有 DIFF 提供的实例、随后又来覆盖型 op</b>：DIFF 不携带
 *       old 载荷，不求值补不回来。</li>
 *   <li><b>净恒等段曾隐式创建容器</b>：段起始与段末都不存在的 path 被消去，
 *       但 INSERT 在缺失键下会新建父容器，{@code dissoc-in-tree} 只删最后
 *       一层、不回收空父容器。两种情形都丢这个空壳：严格后代仍有净 op
 *       （后代从空基线重建祖先容器）、或本 path 是深层路径（自身 INSERT
 *       曾隐式建出父容器，如 {@code ['b',0]} 的 INSERT+DELETE 留下
 *       {@code {'b': []}}）。</li>
 * </ul>
 * 这不是拒绝折叠语义，只是这几段本层不折叠；<b>接受即双向等价</b>，由
 * JUnit 的形态断言与自检脚本的同构模拟共同钉死。
 */
public final class OplogFold {

    private OplogFold() {}

    /** 本层无法在不求值的前提下给出等价净变换的段；调用方转普通 error。 */
    public static final class UnsupportedSegmentException extends RuntimeException {
        public UnsupportedSegmentException(String message) { super(message); }
    }

    /** 与 Clojure 求值内核 {@code op-compare} 同口径的路径级排序。 */
    public static Comparator<Oplog> opCompare() {
        return (a, b) -> {
            List<Object> pa = path(a), pb = path(b);
            int d = Integer.compare(pa.size(), pb.size());
            if (d != 0) return d;
            int ca = category(a), cb = category(b);
            int c = Integer.compare(ca, cb);
            if (c != 0) return c;
            int r = cmpPath(pa, pb);
            return ca == 0 ? -r : r;
        };
    }

    /**
     * 折叠一段按应用顺序排列的 ops。返回不可变列表；输入不被修改。
     *
     * @throws UnsupportedSegmentException 段内有本层不折叠的组合
     */
    public static List<Oplog> fold(List<Oplog> ops, DataTypeRegistry types) {
        Map<PathKey, Net> nets = new LinkedHashMap<>();
        if (ops != null) {
            for (Oplog op : ops) {
                if (op == null) continue;
                List<Object> p = path(op);
                PathKey key = new PathKey(p);
                if (covering(op)) {
                    // 祖先覆盖冲突：后代 ops 早于这次整体写，剪掉会破坏双向等价
                    for (PathKey k : nets.keySet()) {
                        if (strictDescendant(k.p, p)) {
                            throw new UnsupportedSegmentException(
                                    "后代 ops 早于祖先整体覆盖，本层不折叠: " + p);
                        }
                    }
                    Net net = nets.get(key);
                    if (net == null) {
                        net = new Net(key);
                        nets.put(key, net);
                    }
                    if (!net.seen) {
                        net.seen = true;
                        net.existing = op.getKind() != Oplog.Kind.INSERT;
                        net.startOld = op.getOldItem();
                    }
                    net.lastKind = op.getKind();
                    net.lastNew = op.getNewItem();
                    net.diffs.clear();
                } else if (op.getKind() == Oplog.Kind.DIFF) {
                    Net net = nets.get(key);
                    if (net == null) {
                        net = new Net(key);
                        net.seen = true;
                        // DIFF 作用于段起始处已有的实例叶子，但 DIFF 不携带 old 载荷
                        net.existing = true;
                        nets.put(key, net);
                    }
                    net.diffs.add(op);
                }
            }
        }
        List<Oplog> out = new ArrayList<>();
        for (Net net : nets.values()) {
            Oplog cover = coverOp(net);
            if (cover == null && net.seen && !net.existing) {
                // 段起始不存在 → … → 段末不存在的净恒等：INSERT 隐式创建的
                // 容器可能被丢，且反向应用会留下空壳，双向不等价。两种情形：
                //  (a) 严格后代仍有净 op —— 后代 INSERT 从空基线重建祖先容器；
                //  (b) 本 path 是深层路径 —— 自身的 INSERT 曾隐式建出父容器，
                //      消去后父容器不再被创建（如 ['b',0] INSERT+DELETE 留
                //      下 {'b': []}）。
                boolean implicitParent = net.key.p.size() > 1;
                if (!implicitParent) {
                    for (PathKey other : nets.keySet()) {
                        if (strictDescendant(other.p, net.key.p)) {
                            implicitParent = true;
                            break;
                        }
                    }
                }
                if (implicitParent) {
                    throw new UnsupportedSegmentException(
                            "净恒等段曾隐式创建容器，本层不折叠: " + net.key.p);
                }
            }
            if (net.lastKind != null && net.existing && net.startOld == null) {
                throw new UnsupportedSegmentException(
                        "折叠段起始实例由 DIFF 提供、无 old 载荷，随后又发生覆盖: " + net.key.p);
            }
            // DIFF 序列只能与「无覆盖型 op」或「REPLACE 覆盖」共存：
            // REPLACE 与 DIFF 同 category、同 path，稳定排序保持应用顺序；
            // INSERT 的 category 晚于 DIFF，DELETE 则不留起点，都无法等价折叠。
            if (!net.diffs.isEmpty() && net.lastKind != null
                    && net.lastKind != Oplog.Kind.REPLACE) {
                throw new UnsupportedSegmentException(
                        "折叠段含 INSERT / DELETE 之后接 DIFF，单组 ops 排序会破坏依赖: " + net.key.p);
            }
            if (cover != null) out.add(cover);
            out.addAll(foldDiffs(net.diffs, types, net.key.p));
        }
        out.sort(opCompare());          // TimSort 稳定：同 path 的净序列保持应用顺序
        return Collections.unmodifiableList(out);
    }

    /** 一个 path 的净状态：段起始存在性 + 最后一次覆盖 + 幸存的 DIFF 序列。 */
    private static final class Net {
        final PathKey key;
        boolean seen;
        boolean existing;
        DataItem startOld;
        Oplog.Kind lastKind;
        DataItem lastNew;
        final List<Oplog> diffs = new ArrayList<>();

        Net(PathKey key) { this.key = key; }
    }

    /** 净覆盖型 op；null = 段起始与段末都不存在（净变换恒等）或只有 DIFF 序列。 */
    private static Oplog coverOp(Net net) {
        List<Object> p = net.key.p;
        if (net.lastKind == null) return null;
        if (net.lastKind == Oplog.Kind.DELETE) {
            return net.existing ? Oplog.delete(p, net.startOld) : null;
        }
        DataItem nv = net.lastNew;
        if (nv == null) {
            throw new IllegalStateException("INSERT / REPLACE 缺 newItem 载荷: " + p);
        }
        return net.existing
                ? Oplog.replace(p, net.startOld, nv)
                : Oplog.insert(p, nv);
    }

    /** 幸存 DIFF 序列：命中注册类型且可折叠才复合，否则保留完整差分序列。 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static List<Oplog> foldDiffs(List<Oplog> diffs, DataTypeRegistry types,
                                         List<Object> p) {
        if (diffs.isEmpty()) return Collections.emptyList();
        Keyword tk = diffs.get(0).getTypeKey();
        boolean uniform = tk != null;
        if (uniform) {
            for (Oplog d : diffs) {
                if (!tk.equals(d.getTypeKey())) { uniform = false; break; }
            }
        }
        if (uniform && diffs.size() > 1 && types != null) {
            IDataType dt = types.getType(tk);
            if (dt != null && dt.foldable()) {
                DataDiff acc = diffs.get(0).getDiff();
                for (int i = 1; i < diffs.size(); i++) {
                    acc = (DataDiff) dt.fold(acc, diffs.get(i).getDiff());
                }
                if (acc == null || acc.isEmpty()) return Collections.emptyList();
                return Collections.singletonList(Oplog.diff(p, tk, acc));
            }
        }
        return new ArrayList<>(diffs);
    }

    private static List<Object> path(Oplog op) {
        List<Object> p = op.getPath();
        return p == null ? Collections.emptyList() : p;
    }

    private static boolean covering(Oplog op) {
        switch (op.getKind()) {
            case INSERT:
            case DELETE:
            case REPLACE:
                return true;
            default:
                return false;
        }
    }

    private static int category(Oplog op) {
        switch (op.getKind()) {
            case DELETE: return 0;
            case INSERT: return 2;
            default: return 1;
        }
    }

    /** 数值按 double 比、其余按 str 比，与 Clojure 内核 cmp-key 一致。 */
    private static int cmpKey(Object x, Object y) {
        if (x instanceof Number && y instanceof Number) {
            return Double.compare(((Number) x).doubleValue(), ((Number) y).doubleValue());
        }
        return String.valueOf(x).compareTo(String.valueOf(y));
    }

    private static int cmpPath(List<Object> p, List<Object> q) {
        int n = Math.min(p.size(), q.size());
        for (int i = 0; i < n; i++) {
            int c = cmpKey(p.get(i), q.get(i));
            if (c != 0) return c;
        }
        return Integer.compare(p.size(), q.size());
    }

    private static boolean sameKey(Object a, Object b) {
        if (a instanceof Number && b instanceof Number) {
            return Double.compare(((Number) a).doubleValue(), ((Number) b).doubleValue()) == 0;
        }
        return Objects.equals(a, b);
    }

    private static boolean samePath(List<Object> a, List<Object> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!sameKey(a.get(i), b.get(i))) return false;
        }
        return true;
    }

    /** desc 是否以 anc 为严格前缀（严格后代，不含自身）。 */
    private static boolean strictDescendant(List<Object> desc, List<Object> anc) {
        if (desc.size() <= anc.size()) return false;
        for (int i = 0; i < anc.size(); i++) {
            if (!sameKey(desc.get(i), anc.get(i))) return false;
        }
        return true;
    }

    /** 与 sameKey 同判据的 path 键；数值 (long 1) / 1.0 归一到同一份。 */
    private static final class PathKey {
        final List<Object> p;
        private final int hash;

        PathKey(List<Object> p) {
            this.p = p;
            int h = 1;
            for (Object x : p) h = 31 * h + keyHash(x);
            this.hash = h;
        }

        private static int keyHash(Object x) {
            if (x instanceof Number) {
                long bits = Double.doubleToLongBits(((Number) x).doubleValue());
                return (int) (bits ^ (bits >>> 32));
            }
            return String.valueOf(x).hashCode();
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object o) {
            return o instanceof PathKey && samePath(p, ((PathKey) o).p);
        }
    }
}
