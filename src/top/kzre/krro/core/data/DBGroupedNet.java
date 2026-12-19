package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <b>S1 / netByGroup：按组切分好的两支净变换</b>。
 *
 * <p>与 {@link DBMergeConflictException} 的 {@code clashingGroups} /
 * {@code netA} / {@code netB} <b>同一份 {@code partition + groupsOf} 口径</b>：
 * 异常是「判定的完整结果、即交付通道」，票据是「外部化挂起材料」，两者不合并、
 * 不重复计算。领域层拿 {@link DBSuspendTicket#getNetByGroup()} 后不必再自己
 * 调一遍 {@link DBCollabRules#groupsOf} 切组。
 *
 * <p>{@link #getByGroupA()} / {@link #getByGroupB()} 只含<b>相交组</b>的 ops
 * （键集合与 {@link #getClashingGroups()} 一致），供领域层「参考两边用新方式
 * 得出语义块的新状态」；{@link #getNetA()} / {@link #getNetB()} 保留完整两支
 * 净变换，与异常同口径。纯数据类、不可变、不内嵌 {@code Result}、不落盘。
 */
public final class DBGroupedNet {
    private final Set<Keyword> clashingGroups;
    private final List<Oplog> netA;
    private final List<Oplog> netB;
    private final Map<Keyword, List<Oplog>> byGroupA;
    private final Map<Keyword, List<Oplog>> byGroupB;

    public DBGroupedNet(Set<Keyword> clashingGroups, List<Oplog> netA, List<Oplog> netB,
                        Map<Keyword, List<Oplog>> byGroupA,
                        Map<Keyword, List<Oplog>> byGroupB) {
        this.clashingGroups = Collections.unmodifiableSet(new LinkedHashSet<>(
                clashingGroups == null ? Collections.<Keyword>emptySet() : clashingGroups));
        this.netA = Collections.unmodifiableList(new ArrayList<>(
                netA == null ? Collections.<Oplog>emptyList() : netA));
        this.netB = Collections.unmodifiableList(new ArrayList<>(
                netB == null ? Collections.<Oplog>emptyList() : netB));
        this.byGroupA = copyGroups(byGroupA);
        this.byGroupB = copyGroups(byGroupB);
    }

    private static Map<Keyword, List<Oplog>> copyGroups(Map<Keyword, List<Oplog>> src) {
        Map<Keyword, List<Oplog>> out = new LinkedHashMap<>();
        if (src != null) {
            for (Map.Entry<Keyword, List<Oplog>> e : src.entrySet()) {
                out.put(e.getKey(), Collections.unmodifiableList(new ArrayList<>(
                        e.getValue() == null ? Collections.<Oplog>emptyList() : e.getValue())));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    public Set<Keyword> getClashingGroups() { return clashingGroups; }
    /** 当前分支的完整净变换（与 DBMergeConflictException.getNetA 同口径）。 */
    public List<Oplog> getNetA() { return netA; }
    /** 另一支的完整净变换（与 DBMergeConflictException.getNetB 同口径）。 */
    public List<Oplog> getNetB() { return netB; }
    /** 相交组内、当前分支的 ops。 */
    public Map<Keyword, List<Oplog>> getByGroupA() { return byGroupA; }
    /** 相交组内、另一支的 ops。 */
    public Map<Keyword, List<Oplog>> getByGroupB() { return byGroupB; }
}
