package top.kzre.krro.core.data;


/**
 * <b>成功载荷的纯数据类</b>：DBCheckpointResult 的成功载荷字段（由 Result 容器承载）。
 *
 * <p>由 {@link top.kzre.krro.core.util.Result} 容器直接承载：API 返回
 * {@code Result<DBCheckpointResult>}，成功态经 {@code getValue()} 取到本类实例，
 * 失败态由 {@code getException()} 表达、载荷不可观测。<b>本类不包容器、
 * 不转发 isSuccess / getError</b>，三态只在容器里有一份。
 */
public final class DBCheckpointResult {
    private final CheckpointId checkpoint;
    private final DBSnapshotPointer head;
    private final DBLog log;

    public DBCheckpointResult(CheckpointId checkpoint, DBSnapshotPointer head, DBLog log) {
        this.checkpoint = checkpoint;
        this.head = head;
        this.log = log;
    }

    public CheckpointId getCheckpoint() { return checkpoint; }
    public DBSnapshotPointer getHead() { return head; }
    public DBLog getLog() { return log; }
}
