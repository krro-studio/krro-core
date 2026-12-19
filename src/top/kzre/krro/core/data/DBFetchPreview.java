package top.kzre.krro.core.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <b>「将取什么」的 dry-run 预览（S0 / G7）</b>：进 {@link DBPlanResult} 新字段。
 *
 * <p>对应 git {@code fetch --dry-run} / {@code ls-remote} 给调用方的信息：
 * 不是只给一个 verdict，而是把协商出的祖先闭包差集、节点 / blob 规模、
 * 基线是否包含、声明视图摊开。<b>纯数据类、不内嵌 {@code Result}</b>。
 *
 * <p><b>诚实边界（S0）</b>：
 * <ul>
 *   <li>{@link #getBytesUpper()} 是<b>上界估计</b>（节点数 × 记录上限 +
 *       blob 数 × 载荷上限），不是精确字节数，调用方不得当精确值用；
 *       S1 起另有 {@link #getBytesExact()} 服务器侧精确值，两者口径不同；</li>
 *   <li>{@link #getBoundaryKeys()} 自 S1 起由会话级 {@link DBFetchPlan} 的
 *       {@code getBoundary()} 精确给出；S0 恒空是历史口径，
 *       {@link #empty()} 仍给空集（旧构造器兼容）；</li>
 *   <li>{@link #getDepth()} 只是把 {@link DBFetchSpec#getDepth()} 回显，
 *       S0 不按它截断 COMMIT 链。</li>
 * </ul>
 */
public final class DBFetchPreview {

    private final List<String> missingKeys;
    private final Set<String> boundaryKeys;
    private final int nodeCount;
    private final int blobCount;
    private final long bytesUpper;
    private final boolean cpIncluded;
    private final Integer depth;
    private final Map<DBRefId, DBSnapshotPointer> declared;
    private final long bytesExact;

    /** 旧 8 参构造器保留：委托 0 精确字节，存量调用方零改动。 */
    public DBFetchPreview(List<String> missingKeys, Set<String> boundaryKeys,
                          int nodeCount, int blobCount, long bytesUpper,
                          boolean cpIncluded, Integer depth,
                          Map<DBRefId, DBSnapshotPointer> declared) {
        this(missingKeys, boundaryKeys, nodeCount, blobCount, bytesUpper,
                cpIncluded, depth, declared, 0L);
    }

    public DBFetchPreview(List<String> missingKeys, Set<String> boundaryKeys,
                          int nodeCount, int blobCount, long bytesUpper,
                          boolean cpIncluded, Integer depth,
                          Map<DBRefId, DBSnapshotPointer> declared,
                          long bytesExact) {
        this.missingKeys = Collections.unmodifiableList(new ArrayList<>(
                missingKeys == null ? Collections.<String>emptyList() : missingKeys));
        this.boundaryKeys = Collections.unmodifiableSet(new LinkedHashSet<>(
                boundaryKeys == null ? Collections.<String>emptySet() : boundaryKeys));
        this.nodeCount = nodeCount;
        this.blobCount = blobCount;
        this.bytesUpper = bytesUpper;
        this.cpIncluded = cpIncluded;
        this.depth = depth;
        this.declared = Collections.unmodifiableMap(new LinkedHashMap<>(
                declared == null ? Collections.<DBRefId, DBSnapshotPointer>emptyMap() : declared));
        this.bytesExact = bytesExact;
    }

    /** 空预览：旧 4 参 {@code DBPlanResult} 构造器委托它，存量测试网零改动。 */
    public static DBFetchPreview empty() {
        return new DBFetchPreview(null, null, 0, 0, 0L, false, null, null, 0L);
    }

    /** 协商出的祖先闭包差集，按拓扑键；首项可能是基线 CHECKPOINT。 */
    public List<String> getMissingKeys() { return missingKeys; }
    /** 命中 have 的边界键；S1 由 DBFetchPlan.getBoundary() 精确给出。 */
    public Set<String> getBoundaryKeys() { return boundaryKeys; }
    public int getNodeCount() { return nodeCount; }
    public int getBlobCount() { return blobCount; }
    /** 上界估计，非精确值。 */
    public long getBytesUpper() { return bytesUpper; }
    /** 本次是否将取基线 CHECKPOINT 节点（空库拉取为真）。 */
    public boolean isCpIncluded() { return cpIncluded; }
    /** 规格深度的回显；S0 不据此截断。 */
    public Integer getDepth() { return depth; }
    /** 对端声明视图的预览范围，受 {@link DBFetchSpec#isSingleRef()} 影响。 */
    public Map<DBRefId, DBSnapshotPointer> getDeclared() { return declared; }
    /**
     * S1：服务器侧按实际读到的节点 / blob 字节算出的<b>精确字节数</b>，
     * 由会话级 {@link DBFetchPlan#getBytesExact()} 透传；不是本地下载量，
     * 也与 {@link #getBytesUpper()} 的上界估计口径不同。旧构造器给 0。
     */
    public long getBytesExact() { return bytesExact; }
}
