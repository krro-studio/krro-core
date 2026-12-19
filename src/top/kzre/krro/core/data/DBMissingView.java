package top.kzre.krro.core.data;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * <b>S1 / {@code missing(dbid)} 的纯读诊断结果</b>：对应 git
 * {@code rev-list --missing=print} / {@code fsck --connectivity-only} 那一层
 * 「本地缺什么」的拓扑视图。
 *
 * <p><b>纯拓扑层、纯读</b>：全部按 {@link DBCollabRules#key} 的拓扑键给出，
 * 不读 blob 字节、不落盘、不产凭据、不进 1..9 序号。blob 级诊断需要
 * promisor 惰性取，<b>留 S3，不伪造</b>。
 *
 * <ul>
 *   <li>{@link #getHeadReachable()}：当前 HEAD 的祖先链拓扑键（含自身与基线）；</li>
 *   <li>{@link #getDanglingParents()}：本地 COMMIT 节点指向、但本地拓扑里
 *       不存在的父节点键；</li>
 *   <li>{@link #getDeclaredGaps()}：声明视图里指向、但本地拓扑里不存在的
 *       位置键。</li>
 * </ul>
 */
public final class DBMissingView {
    private final Set<String> danglingParents;
    private final Set<String> headReachable;
    private final Set<String> declaredGaps;

    public DBMissingView(Set<String> danglingParents, Set<String> headReachable,
                         Set<String> declaredGaps) {
        this.danglingParents = Collections.unmodifiableSet(new LinkedHashSet<>(
                danglingParents == null ? Collections.<String>emptySet() : danglingParents));
        this.headReachable = Collections.unmodifiableSet(new LinkedHashSet<>(
                headReachable == null ? Collections.<String>emptySet() : headReachable));
        this.declaredGaps = Collections.unmodifiableSet(new LinkedHashSet<>(
                declaredGaps == null ? Collections.<String>emptySet() : declaredGaps));
    }

    public Set<String> getDanglingParents() { return danglingParents; }
    public Set<String> getHeadReachable() { return headReachable; }
    public Set<String> getDeclaredGaps() { return declaredGaps; }
}
