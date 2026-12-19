package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * <b>图冲突</b>：两条净变换的组集合相交。
 *
 * <p><b>这是恢复层"瘦异常"之外的唯一胖异常</b>，定位不同：恢复层异常是
 * 早退通知 + 第一处线索（详细报告额外 {@code verify} 重查）；本异常是
 * <b>判定的完整结果</b>，且我们没有 index / 工作树两层可承载冲突态，
 * 异常即交付通道。结构化上下文供上层领域识别层（编辑权限、工作流约定、
 * 可适配 resolve）决定放行 / 产出修复 ops 重试 / 整体放弃。
 *
 * <p>不产半成品权威态：命中即 {@code Result.failure}，不写任何节点。
 */
public class DBMergeConflictException extends RuntimeException {
    private final Set<Keyword> clashingGroups;
    private final List<Oplog> netA;
    private final List<Oplog> netB;
    private final DBSnapshotPointer current;
    private final DBSnapshotPointer other;
    private final DBSnapshotPointer lca;

    public DBMergeConflictException(Set<Keyword> clashingGroups,
                                    List<Oplog> netA, List<Oplog> netB,
                                    DBSnapshotPointer current,
                                    DBSnapshotPointer other,
                                    DBSnapshotPointer lca) {
        super("合并图冲突: 相交语义块 " + clashingGroups);
        this.clashingGroups = Collections.unmodifiableSet(
                new LinkedHashSet<>(clashingGroups == null
                        ? Collections.<Keyword>emptySet() : clashingGroups));
        this.netA = Collections.unmodifiableList(new java.util.ArrayList<>(
                netA == null ? Collections.<Oplog>emptyList() : netA));
        this.netB = Collections.unmodifiableList(new java.util.ArrayList<>(
                netB == null ? Collections.<Oplog>emptyList() : netB));
        this.current = current;
        this.other = other;
        this.lca = lca;
    }

    public Set<Keyword> getClashingGroups() { return clashingGroups; }

    /** 当前身份分支的净变换（按 op-compare 序）。 */
    public List<Oplog> getNetA() { return netA; }

    /** 另一支的净变换（按 op-compare 序）。 */
    public List<Oplog> getNetB() { return netB; }

    public DBSnapshotPointer getCurrent() { return current; }

    public DBSnapshotPointer getOther() { return other; }

    public DBSnapshotPointer getLca() { return lca; }
}
