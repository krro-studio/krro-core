package top.kzre.krro.core.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * <b>会话级无状态协商结果（S1 / G4）</b>：把「协商出了什么」从实现里的
 * 可变字段提升为显式值对象，对应 git {@code upload-pack} 把 negotiation
 * state 放在会话而非仓库里。
 *
 * <p>两次 {@code negotiatePlan} 各得独立 plan，各自 {@code fetch} 用自己
 * 的 plan —— <b>交错协商不串味</b>；{@link #getBoundary()} 精确随包，
 * 不再由全局 {@code boundary} 字段在组包时碰巧读到别次协商的值。
 * {@link DBBundle#getPrerequisites()} 即由本字段投影而来，
 * {@link DBBundle#getDeclaredRefs()} 由 {@link #getDeclared()} 全量给出。
 *
 * <p><b>纯数据类</b>：不可变、不内嵌 {@code Result}、不持有句柄、不写盘、
 * 不产凭据、不进 {@link DBManager} / {@link DBSession} 方法面。
 * {@link #getBytesExact()} 是服务器侧读自己节点字节算出的<b>精确字节数</b>
 * （不是本地下载量，也不是 {@link DBFetchPreview#getBytesUpper()} 那种上界
 * 估计）；S1-a 先落值对象，S1-b 再把它接进预览字段。
 */
public final class DBFetchPlan {

    private final DBSnapshotPointer want;
    private final List<DBSnapshotPointer> missing;
    private final Set<DBSnapshotPointer> boundary;
    private final Map<DBRefId, DBSnapshotPointer> declared;
    private final DBFetchSpec spec;
    private final long bytesExact;

    public DBFetchPlan(DBSnapshotPointer want, List<DBSnapshotPointer> missing,
                       Set<DBSnapshotPointer> boundary,
                       Map<DBRefId, DBSnapshotPointer> declared,
                       DBFetchSpec spec, long bytesExact) {
        // 旧签名（按 missing 组包）投影出的最小 plan 没有目标位置：允许 null，
        // 正常协商路径由 negotiatePlan 解析身份后一定给出 want。
        this.want = want;
        this.missing = Collections.unmodifiableList(new ArrayList<>(
                missing == null ? Collections.<DBSnapshotPointer>emptyList() : missing));
        this.boundary = Collections.unmodifiableSet(new LinkedHashSet<>(
                boundary == null ? Collections.<DBSnapshotPointer>emptySet() : boundary));
        this.declared = Collections.unmodifiableMap(new LinkedHashMap<>(
                declared == null ? Collections.<DBRefId, DBSnapshotPointer>emptyMap() : declared));
        this.spec = Objects.requireNonNull(spec, "spec");
        this.bytesExact = bytesExact;
    }

    /** 本次协商的目标位置（由 {@link DBFetchSpec#getWant()} 选择后解析）。 */
    public DBSnapshotPointer getWant() { return want; }
    /** 祖先闭包差集，按拓扑序（基线 → want）；只交付 want 的祖先、不拉旁支。 */
    public List<DBSnapshotPointer> getMissing() { return missing; }
    /** 命中 have 的 COMMIT，即 {@code DBBundle.prerequisites} 的精确来源。 */
    public Set<DBSnapshotPointer> getBoundary() { return boundary; }
    /** 声明视图快照：全量 {@code published()}，不受 singleRef 影响。 */
    public Map<DBRefId, DBSnapshotPointer> getDeclared() { return declared; }
    /** 产生本次协商的规格，供组包 / 预览回显。 */
    public DBFetchSpec getSpec() { return spec; }
    /** 服务器侧精确字节数；非上界估计。 */
    public long getBytesExact() { return bytesExact; }
}
