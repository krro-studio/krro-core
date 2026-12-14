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
 */
public final class DBDiffSequence {
    private final DBSnapshotPointer from;
    private final DBSnapshotPointer to;
    private final List<DataDiff<DataItem>> steps;

    public DBDiffSequence(DBSnapshotPointer from, DBSnapshotPointer to,
                          List<DataDiff<DataItem>> steps) {
        this.from = from;
        this.to = to;
        this.steps = Collections.unmodifiableList(new ArrayList<>(steps));
    }

    public DBSnapshotPointer getFrom() { return from; }
    public DBSnapshotPointer getTo() { return to; }
    public List<DataDiff<DataItem>> getSteps() { return steps; }
    public int size() { return steps.size(); }
    public boolean isEmpty() { return steps.isEmpty(); }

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
