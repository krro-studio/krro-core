package top.kzre.krro.core.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * from 指针到 to 指针的迁移序列：按顺序 {@link DataDiff#apply(Object)}
 * 即可从 from 到达 to；逆序 {@link DataDiff#undo(Object)} 即可回退。
 *
 * <p>双向 apply 是 {@code DataDiff} 自带的能力，本类只持有序列与两个端点，
 * 不解释 ops、不持有 checkpoint 根值。
 *
 * <p><b>伴生的轻量路径元数据</b>：{@link #getTouchedPaths()} 是这段迁移里
 * 所有 op 的 {@code path} 展平集合，由 DBManager 从 AOF 记录顺手带上，
 * <b>不携带任何 {@link DataDiff} 值、不需要物化、不需要字节往返</b>。
 * 它专门服务于 {@link DBSession#pathChanged} 的失效判据：判据只读它，
 * 与重量级 {@code steps} 分开，避免"为了问一个路径是否变化而反序列化
 * 整段变换"。{@code null} 表示 DBManager 不提供该段元数据，
 * {@link #pathsKnown()} 为 false，判据返回 {@link DBPathStatus#UNKNOWN}；
 * 空列表是「已知且这段迁移没有 op」。
 */
public final class DBDiffSequence {
    private final DBSnapshotPointer from;
    private final DBSnapshotPointer to;
    private final List<DataDiff<DataItem>> steps;
    private final List<List<Object>> touchedPaths;

    /** 三参构造：不带路径元数据（判据将返回 UNKNOWN）。 */
    public DBDiffSequence(DBSnapshotPointer from, DBSnapshotPointer to,
                          List<DataDiff<DataItem>> steps) {
        this(from, to, steps, null);
    }

    public DBDiffSequence(DBSnapshotPointer from, DBSnapshotPointer to,
                          List<DataDiff<DataItem>> steps,
                          List<List<Object>> touchedPaths) {
        this.from = from;
        this.to = to;
        this.steps = Collections.unmodifiableList(new ArrayList<>(steps));
        if (touchedPaths == null) {
            this.touchedPaths = null;
        } else {
            List<List<Object>> copy = new ArrayList<>(touchedPaths.size());
            for (List<Object> p : touchedPaths) {
                copy.add(Collections.unmodifiableList(new ArrayList<>(p)));
            }
            this.touchedPaths = Collections.unmodifiableList(copy);
        }
    }

    public DBSnapshotPointer getFrom() { return from; }
    public DBSnapshotPointer getTo() { return to; }
    public List<DataDiff<DataItem>> getSteps() { return steps; }
    public int size() { return steps.size(); }
    public boolean isEmpty() { return steps.isEmpty(); }

    /** 路径元数据是否可用；false 时判据只能返回 UNKNOWN。 */
    public boolean pathsKnown() { return touchedPaths != null; }

    /** 这段迁移触及的所有 op 路径（展平）；null 表示未知。 */
    public List<List<Object>> getTouchedPaths() { return touchedPaths; }

    /**
     * 失效判据：这段迁移是否触及 {@code path}。
     * 相交规则是<b>双向前缀相交</b>——{@code path} 与某 op 路径在较短长度内
     * 逐元素相等即算触及，覆盖「读了整棵子树」与「祖先被整体替换/删除」
     * 两种情形；兄弟分支不相交。
     *
     * <p>相交规则与 {@link DBPathVerdictCache#intersects} 共用同一实现：
     * 元素整数归一 long、浮点归一 double，与封闭标量 tag（Long / Double）
     * 一致，避免调用方写 {@code 0} 而 AOF 读回 {@code 0L} 时误判不相交。
     * kind 不参与豁免：{@code :diff} 同样可能改变叶子值。
     */
    public boolean touchesPrefix(List<Object> path) {
        if (touchedPaths == null || path == null) return false;
        for (List<Object> d : touchedPaths) {
            if (intersects(path, d)) return true;
        }
        return false;
    }

    private static boolean intersects(List<Object> p, List<Object> d) {
        return DBPathVerdictCache.intersects(p, d);
    }

    /** 正向迁移；不修改入参。 */
    public DataItem apply(DataItem base) {
        DataItem cur = base;
        for (DataDiff<DataItem> d : steps) cur = d.apply(cur);
        return cur;
    }

    /** 反向回退：严格逆序 undo。 */
    public DataItem undo(DataItem base) {
        DataItem cur = base;
        for (int i = steps.size() - 1; i >= 0; i--) cur = steps.get(i).undo(cur);
        return cur;
    }
}
