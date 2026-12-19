package top.kzre.krro.core.data;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * <b>外部化挂起材料</b>：冲突不是内核能力，而是「原语的缺席」。
 *
 * <p>DB 模块没有询问用户意图的能力；挂起期间 DB 内部零原语调用，图 /
 * Ref / 声明视图 / 日志全不动。本票据只持<b>两个 {@link DataItem} 引用</b>
 * （由 IProxy 懒加载 + diff 共享结构 ⇒ 未改动块是同一对象、零拷贝），
 * 不落盘、不进图、不产生凭据。
 *
 * <p>git 用 index / 工作树承载冲突态，我们用外部化挂起；{@code rerere}
 * 式决议缓存归外部领域层，DB 模块不实现。
 *
 * <p><b>S1 / netByGroup</b>：{@link #getNetByGroup()} 带上按组切分好的
 * 两支净变换（与 {@link DBMergeConflictException} 同一份
 * {@code partition + groupsOf} 口径），领域层不必再自己算一遍。
 *
 * <p><b>S2 / resumeToken</b>：{@link #getResumeToken()} 是同一份挂起材料的
 * <b>纯拓扑键摘要</b>，供外部领域层持久化、会话断开后重入；本票据仍只活在
 * 内存 Result 里，令牌不含 {@link DataItem}、不物化值树、不落盘。
 */
public final class DBSuspendTicket {
    private final Set<List<Object>> clashingPaths;
    private final DataItem localSnapshot;
    private final DataItem remoteSnapshot;
    private final DBSnapshotPointer lca;
    private final DBSnapshotPointer remote;
    private final DBSnapshotPointer lease;
    private final DBGroupedNet netByGroup;
    private final DBResumeToken resumeToken;

    /** 旧 6 参构造器保留：委托 null 摘要。 */
    public DBSuspendTicket(Set<List<Object>> clashingPaths, DataItem localSnapshot,
                           DataItem remoteSnapshot, DBSnapshotPointer lca,
                           DBSnapshotPointer remote, DBSnapshotPointer lease) {
        this(clashingPaths, localSnapshot, remoteSnapshot, lca, remote, lease, null);
    }

    public DBSuspendTicket(Set<List<Object>> clashingPaths, DataItem localSnapshot,
                           DataItem remoteSnapshot, DBSnapshotPointer lca,
                           DBSnapshotPointer remote, DBSnapshotPointer lease,
                           DBGroupedNet netByGroup) {
        this(clashingPaths, localSnapshot, remoteSnapshot, lca, remote, lease,
                netByGroup, null);
    }

    /** S2：8 参构造器带可持久化令牌；旧 6/7 参一律委托 null。 */
    public DBSuspendTicket(Set<List<Object>> clashingPaths, DataItem localSnapshot,
                           DataItem remoteSnapshot, DBSnapshotPointer lca,
                           DBSnapshotPointer remote, DBSnapshotPointer lease,
                           DBGroupedNet netByGroup, DBResumeToken resumeToken) {
        this.clashingPaths = Collections.unmodifiableSet(new LinkedHashSet<>(
                clashingPaths == null ? Collections.<List<Object>>emptySet() : clashingPaths));
        this.localSnapshot = localSnapshot;
        this.remoteSnapshot = remoteSnapshot;
        this.lca = lca;
        this.remote = remote;
        this.lease = lease;
        this.netByGroup = netByGroup;
        this.resumeToken = resumeToken;
    }

    public Set<List<Object>> getClashingPaths() { return clashingPaths; }
    public DataItem getLocalSnapshot() { return localSnapshot; }
    public DataItem getRemoteSnapshot() { return remoteSnapshot; }
    public DBSnapshotPointer getLca() { return lca; }
    /** 新提交必须挂在这条链上，push 快进才成立。 */
    public DBSnapshotPointer getRemote() { return remote; }
    /** 期望远程位置，防 pull→push 之间远程漂移（TOCTOU）。 */
    public DBSnapshotPointer getLease() { return lease; }
    /** 相交组内两支净变换；旧构造器给 null，不伪造能力。 */
    public DBGroupedNet getNetByGroup() { return netByGroup; }
    /** 可持久化的纯拓扑键摘要；旧构造器给 null（S2 之前无重入能力）。 */
    public DBResumeToken getResumeToken() { return resumeToken; }
}
