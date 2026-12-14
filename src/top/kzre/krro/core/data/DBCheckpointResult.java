package top.kzre.krro.core.data;

/**
 * CHECKPOINT 操作的专属结果：新 CheckpointId、归档后的 HEAD（本方法会改头指针）与本次写下的审计 {@link DBLog}（{@link DBLog.Kind#CHECKPOINT}）。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}。失败与失效一律由本类表达，不向外抛异常，
 * 底层故障原样作 {@code error} 保留。
 */
public final class DBCheckpointResult {
    private final boolean success;
    private final CheckpointId checkpoint;
    private final DBSnapshotPointer head;
    private final DBLog log;
    private final Throwable error;

    private DBCheckpointResult(boolean success, CheckpointId checkpoint, DBSnapshotPointer head, DBLog log, Throwable error) {
        this.success = success;
        this.checkpoint = checkpoint;
        this.head = head;
        this.log = log;
        this.error = error;
    }

    public static DBCheckpointResult ok(CheckpointId checkpoint, DBSnapshotPointer head, DBLog log) { return new DBCheckpointResult(true, checkpoint, head, log, null); }
    public static DBCheckpointResult fail(Throwable e) { return new DBCheckpointResult(false, null, null, null, e); }

    public boolean isSuccess() { return success; }
    public CheckpointId getCheckpoint() { return checkpoint; }
    public DBSnapshotPointer getHead() { return head; }
    public DBLog getLog() { return log; }
    public Throwable getError() { return error; }
}
