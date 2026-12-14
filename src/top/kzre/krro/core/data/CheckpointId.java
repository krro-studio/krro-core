package top.kzre.krro.core.data;

/**
 * Checkpoint 的 id：数据由「某一个 Checkpoint + 从它开始的 Commit 序列」
 * 导出，本类标识序列的起点（一份完整基线）。
 *
 * <p><b>origin 是 Checkpoint 之间的边</b>：记录该 Checkpoint <b>从哪次快照
 * 状态固化而来</b>。{@code origin.getCheckpoint()} 是父 Checkpoint，
 * {@code origin.getCommit()} 是父基线上固化时所在的位置（null = 父基线
 * 本身，见 {@link DBSnapshotPointer#isCheckpoint()}）。由此所有 Checkpoint
 * 连成一条溯源链 / 溯源树，<b>历史先后顺序不会丢失</b>：即便历史压缩把
 * 中间的子树挖掉、树林分离，留下的 Checkpoint 仍带 origin，可以回溯到
 * 更早的基线。
 *
 * <p>{@code origin == null} 表示<b>根 Checkpoint</b>：由初始 seed 固化，
 * 没有更前的来源。单参构造器即根；双参构造器用于从既有状态归档出的
 * Checkpoint。注意这不是「多一次空提交」——来源状态由指针表达，基线本身
 * 不是 Commit 节点。
 *
 * <p><b>身份只认 idNumber</b>：{@code equals} / {@code hashCode} /
 * {@code compareTo} 一律只用 {@link #getIdNumber()}，origin 是描述性来源、
 * 不参与身份比较。否则同一个 Checkpoint 经 DBManager 解码回来，
 * origin 字段若有细微差异就会让 {@link DBSnapshotPointer} 的相等性崩掉。
 * idNumber 是稳定 id，不是索引；先后顺序由 origin 链表达，不由数值大小
 * 隐含保证。{@code compareTo} 仍是全序（草稿里恒返回 0 会让 TreeMap /
 * 排序全失效），只用于排序，不用于判定历史先后。
 */
public final class CheckpointId implements Comparable<CheckpointId> {
    private final long idNumber;
    /** 该 Checkpoint 从哪次快照状态固化；null = 根 Checkpoint（无更前来源）。 */
    private final DBSnapshotPointer origin;

    /** 根 Checkpoint：由初始 seed 固化，无来源指针。 */
    public CheckpointId(long idNumber) { this(idNumber, null); }

    /** 从 {@code origin} 指向的快照状态固化出的 Checkpoint。 */
    public CheckpointId(long idNumber, DBSnapshotPointer origin) {
        this.idNumber = idNumber;
        this.origin = origin;
    }

    public long getIdNumber() { return idNumber; }
    public DBSnapshotPointer getOrigin() { return origin; }
    /** 是否为根 Checkpoint（无来源、由初始 seed 固化）。 */
    public boolean isRoot() { return origin == null; }
    /** 父 Checkpoint；根返回 null。 */
    public CheckpointId parentCheckpoint() { return origin == null ? null : origin.getCheckpoint(); }

    @Override
    public int compareTo(CheckpointId o) {
        return Long.compare(idNumber, o.idNumber);
    }

    @Override
    public boolean equals(Object obj) {
        return this == obj || (obj instanceof CheckpointId
                && idNumber == ((CheckpointId) obj).idNumber);
    }

    @Override
    public int hashCode() { return Long.valueOf(idNumber).hashCode(); }

    @Override
    public String toString() {
        return "checkpoint-" + idNumber + (origin == null ? "(root)" : "");
    }
}
