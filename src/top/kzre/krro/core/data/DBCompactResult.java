package top.kzre.krro.core.data;

/**
 * <b>历史压缩（Compaction）</b>整理的<b>唯一</b>结果类：九个整理方法（四个基元 + 五个 HEAD 遍历便利方法）共用，载荷形态完全一致，不再一种形态一个类。
 *
 * <p>载荷：本次整理影响（丢弃 / 融并 / 失效）的节点数 {@code prunedCount}、
 * 整理后的 HEAD {@code head}、HEAD 溯源到的最近一个被保留的
 * CHECKPOINT {@code keptCheckpoint}，以及本次写下的审计 {@link DBLog}
 * （{@link DBLog.Kind#COMPACT}）。
 *
 * <p><b>共同规则</b>：除非特别说明（遍历 4 / 6 会建立或重建 CHECKPOINT），
 * 整理方法不影响 HEAD 指针所在的 CHECKPOINT 及其所有子分支。若用户指定的
 * 区域精确指向 HEAD 所在 CHECKPOINT 区域，本结果以 {@code error}
 * （{@link DBHeadCheckpointProtectedException}）携带错误信息返回，不抛异常、
 * 不执行整理。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}。失败与失效一律由本类表达，不向外抛异常，
 * 底层故障原样作 {@code error} 保留。
 */
public final class DBCompactResult {
    private final boolean success;
    private final long prunedCount;
    private final DBSnapshotPointer head;
    private final DBSnapshotPointer keptCheckpoint;
    private final DBLog log;
    private final Throwable error;

    private DBCompactResult(boolean success, long prunedCount, DBSnapshotPointer head, DBSnapshotPointer keptCheckpoint, DBLog log, Throwable error) {
        this.success = success;
        this.prunedCount = prunedCount;
        this.head = head;
        this.keptCheckpoint = keptCheckpoint;
        this.log = log;
        this.error = error;
    }

    public static DBCompactResult ok(long prunedCount, DBSnapshotPointer head, DBSnapshotPointer keptCheckpoint, DBLog log) { return new DBCompactResult(true, prunedCount, head, keptCheckpoint, log, null); }
    public static DBCompactResult fail(Throwable e) { return new DBCompactResult(false, 0L, null, null, null, e); }

    public boolean isSuccess() { return success; }
    public long getPrunedCount() { return prunedCount; }
    public DBSnapshotPointer getHead() { return head; }
    public DBSnapshotPointer getKeptCheckpoint() { return keptCheckpoint; }
    public DBLog getLog() { return log; }
    public Throwable getError() { return error; }
}
