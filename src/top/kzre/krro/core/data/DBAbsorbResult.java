package top.kzre.krro.core.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <b>{@link DBManager#absorb} 成功载荷</b>：图补全的结果摘要。
 *
 * <p>纯数据类；{@code absorb} 是历史搬运，不 shared / 不 release、不产凭据、
 * 不动 HEAD、不进 1..9 序号。声明视图刷新摘要在此，不在 {@code DBLog} 里。
 *
 * <p><b>S1 结构化摘要</b>：{@link #getPositions()} / {@link #getBytes()} /
 * {@link #getBoundaryKeys()} / {@link #getSkippedBlobs()} 与计数并列补充，
 * 不删 {@link #getLog()} 与 {@link #getDeclaredRefs()}；旧 4 参构造器委托
 * 空值，存量调用方零改动、不伪造能力。
 */
public final class DBAbsorbResult {
    private final long absorbedCount;
    private final long skippedExisting;
    private final Map<DBRefId, DBSnapshotPointer> declaredRefs;
    private final DBLog log;
    private final List<DBSnapshotPointer> positions;
    private final long bytes;
    private final Set<DBSnapshotPointer> boundary;
    private final long skippedBlobs;

    /** 旧 4 参构造器保留：委托空摘要。 */
    public DBAbsorbResult(long absorbedCount, long skippedExisting,
                          Map<DBRefId, DBSnapshotPointer> declaredRefs, DBLog log) {
        this(absorbedCount, skippedExisting, declaredRefs, log,
                Collections.<DBSnapshotPointer>emptyList(), 0L,
                Collections.<DBSnapshotPointer>emptySet(), 0L);
    }

    public DBAbsorbResult(long absorbedCount, long skippedExisting,
                          Map<DBRefId, DBSnapshotPointer> declaredRefs, DBLog log,
                          List<DBSnapshotPointer> positions, long bytes,
                          Set<DBSnapshotPointer> boundary, long skippedBlobs) {
        this.absorbedCount = absorbedCount;
        this.skippedExisting = skippedExisting;
        this.declaredRefs = Collections.unmodifiableMap(new LinkedHashMap<>(
                declaredRefs == null ? Collections.<DBRefId, DBSnapshotPointer>emptyMap() : declaredRefs));
        this.log = log;
        this.positions = Collections.unmodifiableList(new ArrayList<>(
                positions == null ? Collections.<DBSnapshotPointer>emptyList() : positions));
        this.bytes = bytes;
        this.boundary = Collections.unmodifiableSet(new LinkedHashSet<>(
                boundary == null ? Collections.<DBSnapshotPointer>emptySet() : boundary));
        this.skippedBlobs = skippedBlobs;
    }

    public long getAbsorbedCount() { return absorbedCount; }
    /** 已在本地、按 sha 命中而跳过的节点数。 */
    public long getSkippedExisting() { return skippedExisting; }
    public Map<DBRefId, DBSnapshotPointer> getDeclaredRefs() { return declaredRefs; }
    /** 接续审计；不承载旧→新映射，不补写伪造历史日志。 */
    public DBLog getLog() { return log; }
    /** 本次真正并入的节点位置（不含幂等跳过的），按包内拓扑序。 */
    public List<DBSnapshotPointer> getPositions() { return positions; }
    /** 本次写入的节点 + blob 字节数，来自实际载荷，不是估计值。 */
    public long getBytes() { return bytes; }
    /** prerequisites 的拓扑键投影，与 {@link DBFetchPreview#getBoundaryKeys()} 同口径。 */
    public Set<String> getBoundaryKeys() {
        Set<String> out = new LinkedHashSet<>();
        for (DBSnapshotPointer p : boundary) out.add(DBCollabRules.key(p));
        return Collections.unmodifiableSet(out);
    }
    /** 已在本地而跳过的 blob 数。 */
    public long getSkippedBlobs() { return skippedBlobs; }
}
