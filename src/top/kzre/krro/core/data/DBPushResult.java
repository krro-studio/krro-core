package top.kzre.krro.core.data;

/**
 * <b>协作门面 {@code push} 载荷</b>：反向快进与 lease 漂移的结论，
 * 以及 S3-a 闭环后「真的投递了什么」的结构化结果。
 *
 * <p>非快进拒绝、不引入 force；lease 是期望远程位置（git
 * {@code --force-with-lease} 的租约语义），远程已漂移即拒绝，不覆盖他人工作。
 *
 * <p><b>S3-a</b>：{@code deliveredNodes} / {@code bytes} 取自
 * {@link DBRemote#upload} 返回的 {@link DBAbsorbResult}（服务器侧
 * {@code DBServer.receive} 的 absorb 结果），{@code refFrom} / {@code refTo}
 * 是远程 ref 的旧位置与新位置；对应 git {@code push --porcelain} 的
 * {@code a..b} 输出。旧 3 参构造器委托空值，存量调用零改动；拒绝路径
 * 一律给空值，<b>不伪造「已投递」</b>。
 */
public final class DBPushResult {
    private final DBFlowVerdict outcome;
    private final String reason;
    private final DBSnapshotPointer remote;
    private final long deliveredNodes;
    private final long bytes;
    private final DBSnapshotPointer refFrom;
    private final DBSnapshotPointer refTo;

    public DBPushResult(DBFlowVerdict outcome, String reason, DBSnapshotPointer remote) {
        this(outcome, reason, remote, 0L, 0L, null, null);
    }

    public DBPushResult(DBFlowVerdict outcome, String reason, DBSnapshotPointer remote,
                        long deliveredNodes, long bytes,
                        DBSnapshotPointer refFrom, DBSnapshotPointer refTo) {
        this.outcome = outcome;
        this.reason = reason;
        this.remote = remote;
        this.deliveredNodes = deliveredNodes;
        this.bytes = bytes;
        this.refFrom = refFrom;
        this.refTo = refTo;
    }

    public DBFlowVerdict getOutcome() { return outcome; }
    /** LEASE_STALE / NON_FAST_FORWARD；成功为 null。 */
    public String getReason() { return reason; }
    public DBSnapshotPointer getRemote() { return remote; }
    /** 服务器实际并入的节点数；成功路径才非空。 */
    public long getDeliveredNodes() { return deliveredNodes; }
    /** 服务器实际写入的节点 + blob 字节；成功路径才非空。 */
    public long getBytes() { return bytes; }
    /** 远程 ref 的旧位置（= 判据时的 remotePos）。 */
    public DBSnapshotPointer getRefFrom() { return refFrom; }
    /** 远程 ref 的新位置（= 本地 HEAD / want）。 */
    public DBSnapshotPointer getRefTo() { return refTo; }
}
