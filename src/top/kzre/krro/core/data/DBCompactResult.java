package top.kzre.krro.core.data;


/**
 * <b>成功载荷的纯数据类</b>：DBCompactResult 的成功载荷字段（由 Result 容器承载）。
 *
 * <p>由 {@link top.kzre.krro.core.util.Result} 容器直接承载：API 返回
 * {@code Result<DBCompactResult>}，成功态经 {@code getValue()} 取到本类实例，
 * 失败态由 {@code getException()} 表达、载荷不可观测。<b>本类不包容器、
 * 不转发 isSuccess / getError</b>，三态只在容器里有一份。
 *
 * <p><b>九个整理方法共用本载荷</b>；共同规则 2 的保护拒绝由
 * {@code Result.failure(new DBHeadCheckpointProtectedException(...))} 携带，
 * 不抛异常、不执行整理。
 */
public final class DBCompactResult {
    private final long prunedCount;
    private final DBSnapshotPointer head;
    private final DBSnapshotPointer keptCheckpoint;
    private final DBLog log;

    public DBCompactResult(long prunedCount, DBSnapshotPointer head, DBSnapshotPointer keptCheckpoint, DBLog log) {
        this.prunedCount = prunedCount;
        this.head = head;
        this.keptCheckpoint = keptCheckpoint;
        this.log = log;
    }

    public long getPrunedCount() { return prunedCount; }
    public DBSnapshotPointer getHead() { return head; }
    public DBSnapshotPointer getKeptCheckpoint() { return keptCheckpoint; }
    public DBLog getLog() { return log; }
}
