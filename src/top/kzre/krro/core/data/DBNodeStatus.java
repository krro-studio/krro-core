package top.kzre.krro.core.data;

/**
 * <b>全图摘要的一行</b>：哪个节点 ok、哪个节点炸了。
 *
 * <p>{@link DBVerifyReport} 由本类逐节点铺开，覆盖 head / 全部 .cp /
 * 全部 .commit / blob 引用 / DBLog / layout。每个节点的
 * {@link #isOk()} 与 {@link #getReason()} 就是「哪些 ok、哪些炸了」两列；
 * ok 时 reason 为 null。
 *
 * <p>纯数据类，不含三态、不含容器、不含操作。{@link #isHeadReachable()}
 * 与 {@link #isAnchor()} 供上层挑 {@code recover} 的 {@code targetPointer}
 * 与供 {@code purgeCorrupt} 做可达性重算；<b>报告不给 suggested anchor</b>，
 * {@code okAnchors} 只是排序全集，不标记「建议」。
 */
public final class DBNodeStatus {

    /** 物理对象类别，与布局里的文件种类对应。 */
    public enum Kind { HEAD, CHECKPOINT, COMMIT, LAYOUT, AUDIT, BLOB, ORIGIN }

    private final Kind kind;
    private final String location;
    private final long checkpointId;
    private final long commitId;
    private final boolean ok;
    private final DBCorruptReason reason;
    private final boolean shaOk;
    private final boolean crcOk;
    private final boolean headReachable;
    private final boolean anchor;
    private final String detail;

    /** {@code commitId} 传 -1 表示不适用（HEAD / CHECKPOINT / 布局类节点）。 */
    public DBNodeStatus(Kind kind, String location, long checkpointId, long commitId,
                        boolean ok, DBCorruptReason reason, boolean shaOk, boolean crcOk,
                        boolean headReachable, boolean anchor, String detail) {
        this.kind = kind;
        this.location = location;
        this.checkpointId = checkpointId;
        this.commitId = commitId;
        this.ok = ok;
        this.reason = reason;
        this.shaOk = shaOk;
        this.crcOk = crcOk;
        this.headReachable = headReachable;
        this.anchor = anchor;
        this.detail = detail;
    }

    public Kind getKind() { return kind; }
    public String getLocation() { return location; }
    public long getCheckpointId() { return checkpointId; }
    public long getCommitId() { return commitId; }
    public boolean isOk() { return ok; }
    public DBCorruptReason getReason() { return reason; }
    public boolean isShaOk() { return shaOk; }
    public boolean isCrcOk() { return crcOk; }
    public boolean isHeadReachable() { return headReachable; }
    public boolean isAnchor() { return anchor; }
    public String getDetail() { return detail; }
}
