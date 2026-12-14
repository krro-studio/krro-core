package top.kzre.krro.core.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * <b>路径失效判据的内存窗口</b>：不查盘、不反序列化 {@link DataDiff}，
 * 只在内存里记「最近改变路径」，让 {@link DBSession#pathChanged} 从窗口
 * 直接算出结论。
 *
 * <p><b>缓存什么</b>：两层，都是纯内存记账，随 Flyweight 生灭。
 * <ol>
 *   <li><b>窗口记账 {@code steps}</b>（主价值）：本 CHECKPOINT 内、本
 *       Flyweight 生命周期中每一步 commit 的「到达位置 → (父位置, 该步
 *       触及的 op 路径)」。<b>update 时一次 {@link #record} put 即 O(1)
 *       更新</b>，判据沿 parent 链从 HEAD 回溯到观测点，扫链上路径做
 *       双向前缀相交即可，<b>本 API 内不发生任何 IO</b>。</li>
 *   <li><b>结论缓存 {@code verdicts}</b>：{@code (观测点, HEAD, path) →
 *       三态}，命中即 O(1) 返回。它是窗口判据的 memoize，不是另一次
 *       计算；{@link DBPathStatus#UNKNOWN} 不入缓存。</li>
 * </ol>
 *
 * <p><b>窗口 = CHECKPOINT 内的历史，只是内存记账</b>：锚点
 * {@code anchor} 是当前 CHECKPOINT 的基线节点位置；从锚点到 HEAD 的
 * commit 链由 {@code steps} 按 parent 指针串起来，因此天然支持 AOF 逼出来
 * 的分叉（不是线性列表）。能记忆的就判定，记忆不到的
 * （观测点在锚点之前、跨 CHECKPOINT、节点不在窗口内、链断）
 * 一律 {@link DBPathStatus#UNKNOWN}，<b>不退化为向 DBManager 查盘</b>——
 * 「我们能记忆的，不需要 IO」。
 *
 * <p><b>窗口记账也封顶</b>：单条成本极低，所以容量取结论缓存的 4 倍，
 * 按插入顺序淘汰最老步；淘汰会让 parent 链在缺口处断开，判据据此返回
 * {@link DBPathStatus#UNKNOWN}（保守、不猜、不查盘）。这是内部启发式，
 * 实际大小不做契约，与 {@code maxDiffCacheSize} 无关。
 *
 * <p><b>与 {@link DBMemoryState#getTransitions()} 的 DataDiff 缓存不是一个
 * 级别、不连通、不共享上限</b>：后者持有重量级 {@link DataDiff} 值、参与
 * 乐观锁 CAS 与 {@code jump} 三路由，受 {@code maxDiffCacheSize} 限制；
 * 本窗口只存「几个 long + 短 path」，单条成本极低，因此容量可以大得多，
 * 且<b>不与 {@code maxDiffCacheSize} 联动</b>、不进 {@link DBSession}
 * 配置接口。{@link #DEFAULT_CAPACITY} 只是内部启发式，实际大小不做契约。
 *
 * <p><b>不需要失效协议</b>：结论缓存的 key 含观测点与 HEAD 的节点位置，
 * HEAD 一换 key 就不同；窗口记账是 append-only 的<b>关于演化的历史事实</b>，
 * 不是关于当前存储结构的索引，所以自动压缩、{@code clearCommitOnCheckpoint}
 * 都不清空它——基元 7 融并保证合成 DataDiff 与原序列等价（数据不变），
 * 已记下的路径变化依然成立。只有 {@link #reset}（新 CHECKPOINT 起点）
 * 才清空窗口记账；结论缓存作为历史事实保留。
 *
 * <p>key 只用<b>节点位置</b>（{@code checkpoint} + 可空 {@code commit}），
 * sha 不参与——与乐观锁的 {@code samePosition} 口径一致：sha 是安全保证、
 * 不是位置。异步刷盘把内存指针升级成可靠指针<b>不影响</b>窗口命中。
 */
public final class DBPathVerdictCache {

    /** 内部启发式上限；不做契约、不暴露为配置、不与 DataDiff 缓存联动。 */
    public static final int DEFAULT_CAPACITY = 8192;

    private final int capacity;

    /** 当前 CHECKPOINT 基线节点位置；窗口记账的锚点。 */
    private volatile Pos anchor;

    /** append-only：到达位置 → 这一步的父位置与触及路径。 */
    private final ConcurrentHashMap<Pos, Step> steps = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Pos> stepOrder = new ConcurrentLinkedQueue<>();
    private final int windowCapacity;

    /** 结论缓存：命中即返回；UNKNOWN 从不入。 */
    private final ConcurrentHashMap<Key, DBPathStatus> verdicts = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Key> order = new ConcurrentLinkedQueue<>();

    public DBPathVerdictCache() { this(DEFAULT_CAPACITY); }

    public DBPathVerdictCache(int capacity) {
        this.capacity = Math.max(1, capacity);
        this.windowCapacity = this.capacity * 4;
    }

    /** 锚点（当前 CHECKPOINT 基线）；未设置返回 null。 */
    public Pos anchor() { return anchor; }

    /** 窗口记账步数。 */
    public int windowSize() { return steps.size(); }

    /** 结论缓存条目数。 */
    public int size() { return verdicts.size(); }

    /** 新 CHECKPOINT 起点：清空窗口记账；结论是历史事实，保留。 */
    public void reset(DBSnapshotPointer newAnchor) {
        if (newAnchor == null) return;
        anchor = Pos.of(newAnchor);
        steps.clear();
        stepOrder.clear();
    }

    /**
     * <b>update 时一次 put，O(1)</b>：记下这一步从 {@code base} 到
     * {@code reached} 触及的 op 路径。不预计算任何结论——结论由
     * {@link #status} 沿窗口按需算出并 memoize。
     */
    public void record(DBSnapshotPointer base, DBSnapshotPointer reached,
                       List<List<Object>> touchedPaths) {
        if (base == null || reached == null) return;
        List<List<Object>> ps = new ArrayList<>();
        if (touchedPaths != null) {
            for (List<Object> p : touchedPaths) {
                ps.add(Collections.unmodifiableList(new ArrayList<>(p)));
            }
        }
        Pos key = Pos.of(reached);
        if (steps.putIfAbsent(key, new Step(Pos.of(base), Collections.unmodifiableList(ps))) == null) {
            stepOrder.add(key);
        }
        while (steps.size() > windowCapacity) {
            Pos old = stepOrder.poll();
            if (old == null) break;
            steps.remove(old);
        }
    }

    /** 窗口记账上限（内部启发式）；仅供压力/泄漏测试观测，不做契约。 */
    public int windowCapacity() { return windowCapacity; }

    /** 结论缓存命中；未命中返回 null（UNKNOWN 从不入缓存）。 */
    public DBPathStatus get(DBSnapshotPointer from, DBSnapshotPointer to, List<Object> path) {
        return verdicts.get(new Key(from, to, path));
    }

    /** 只缓存可判定结论；UNKNOWN 与 null 静默忽略。 */
    public void put(DBSnapshotPointer from, DBSnapshotPointer to, List<Object> path,
                    DBPathStatus status) {
        if (status == null || status == DBPathStatus.UNKNOWN) return;
        Key k = new Key(from, to, path);
        if (verdicts.putIfAbsent(k, status) == null) order.add(k);
        while (verdicts.size() > capacity) {
            Key old = order.poll();
            if (old == null) break;
            verdicts.remove(old);
        }
    }

    /**
     * <b>窗口判据</b>：先查结论缓存，未命中则沿 parent 链从 {@code to}
     * 回溯到 {@code from}，扫链上各步的触及路径；结果 memoize 后返回。
     * <b>全程纯内存、零 IO</b>，无法判定返回 {@link DBPathStatus#UNKNOWN}。
     */
    public DBPathStatus status(DBSnapshotPointer from, DBSnapshotPointer to,
                               List<Object> path) {
        DBPathStatus cached = get(from, to, path);
        if (cached != null) return cached;
        DBPathStatus s = evaluate(from, to, path);
        put(from, to, path, s);
        return s;
    }

    private DBPathStatus evaluate(DBSnapshotPointer from, DBSnapshotPointer to,
                                  List<Object> path) {
        if (from == null || to == null || path == null || anchor == null) {
            return DBPathStatus.UNKNOWN;
        }
        Pos a = anchor;
        Pos f = Pos.of(from), t = Pos.of(to);
        // 跨 CHECKPOINT：窗口只记当前 CHECKPOINT 内的历史，不查盘
        if (f.checkpoint != a.checkpoint || t.checkpoint != a.checkpoint) {
            return DBPathStatus.UNKNOWN;
        }
        if (f.equals(t)) return DBPathStatus.UNCHANGED;

        boolean changed = false;
        Pos cur = t;
        int guard = steps.size() + 1;
        while (!cur.equals(f) && guard-- > 0) {
            Step st = steps.get(cur);
            if (st == null) return DBPathStatus.UNKNOWN;   // 链断：不在窗口内
            if (intersectsAny(path, st.paths)) changed = true;
            cur = st.parent;
            if (cur.equals(a)) break;                      // 回溯到锚点
        }
        if (!cur.equals(f)) return DBPathStatus.UNKNOWN;   // 观测点不在锚点之后
        return changed ? DBPathStatus.CHANGED : DBPathStatus.UNCHANGED;
    }

    private static boolean intersectsAny(List<Object> path, List<List<Object>> candidates) {
        for (List<Object> d : candidates) if (intersects(path, d)) return true;
        return false;
    }

    /**
     * 双向前缀相交：{@code path} 与某 op 路径在较短长度内逐元素相等即算
     * 触及，覆盖「读了整棵子树」与「祖先被整体替换/删除」；兄弟分支不相交。
     * 元素整数归一 long、浮点归一 double，与封闭标量 tag（Long / Double）
     * 一致，避免调用方写 {@code 0} 而 AOF 读回 {@code 0L} 时误判不相交。
     */
    public static boolean intersects(List<Object> p, List<Object> d) {
        if (p == null || d == null) return false;
        int n = Math.min(p.size(), d.size());
        for (int i = 0; i < n; i++) {
            if (!keyEquals(p.get(i), d.get(i))) return false;
        }
        return true;
    }

    private static boolean keyEquals(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a instanceof Number && b instanceof Number) {
            Number x = (Number) a, y = (Number) b;
            boolean xi = integral(x), yi = integral(y);
            if (xi && yi) return x.longValue() == y.longValue();
            boolean xf = floating(x), yf = floating(y);
            if ((xi || xf) && (yi || yf)) {
                return Double.compare(x.doubleValue(), y.doubleValue()) == 0;
            }
        }
        return a.equals(b);
    }

    private static boolean integral(Number n) {
        return n instanceof Byte || n instanceof Short
                || n instanceof Integer || n instanceof Long;
    }

    private static boolean floating(Number n) {
        return n instanceof Float || n instanceof Double;
    }

    public void clear() {
        anchor = null;
        steps.clear();
        stepOrder.clear();
        verdicts.clear();
        order.clear();
    }

    /** 一步内存记账：父位置 + 该步触及的 op 路径。 */
    private static final class Step {
        private final Pos parent;
        private final List<List<Object>> paths;
        Step(Pos parent, List<List<Object>> paths) {
            this.parent = parent;
            this.paths = paths;
        }
    }

    /** 节点位置：checkpoint + 可空 commit；sha 不参与。 */
    public static final class Pos {
        private final long checkpoint;
        private final Long commit;

        private Pos(long checkpoint, Long commit) {
            this.checkpoint = checkpoint;
            this.commit = commit;
        }

        static Pos of(DBSnapshotPointer p) {
            return new Pos(p.getCheckpoint().getIdNumber(),
                    p.getCommit() == null ? null : p.getCommit().getIdNumber());
        }

        @Override public int hashCode() { return Objects.hash(checkpoint, commit); }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Pos)) return false;
            Pos p = (Pos) o;
            return checkpoint == p.checkpoint && Objects.equals(commit, p.commit);
        }
    }

    /** 结论缓存 key：两个节点位置 + 路径；sha 不参与。 */
    private static final class Key {
        private final Pos from;
        private final Pos to;
        private final List<Object> path;
        private final int hash;

        Key(DBSnapshotPointer from, DBSnapshotPointer to, List<Object> path) {
            this.from = Pos.of(from);
            this.to = Pos.of(to);
            this.path = Collections.unmodifiableList(
                    new ArrayList<>(Objects.requireNonNull(path, "path")));
            this.hash = Objects.hash(this.from, this.to, this.path);
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Key)) return false;
            Key k = (Key) o;
            return from.equals(k.from) && to.equals(k.to) && path.equals(k.path);
        }
    }
}
