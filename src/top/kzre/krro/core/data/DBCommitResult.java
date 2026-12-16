package top.kzre.krro.core.data;


/**
 * <b>成功载荷的纯数据类</b>：DBCommitResult 的成功载荷字段（由 Result 容器承载）。
 *
 * <p>由 {@link top.kzre.krro.core.util.Result} 容器直接承载：API 返回
 * {@code Result<DBCommitResult>}，成功态经 {@code getValue()} 取到本类实例，
 * 失败态由 {@code getException()} 表达、载荷不可观测。<b>本类不包容器、
 * 不转发 isSuccess / getError</b>，三态只在容器里有一份。
 */
public final class DBCommitResult {
    private final DBSnapshotPointer pointer;
    private final DBLog log;

    public DBCommitResult(DBSnapshotPointer pointer, DBLog log) {
        this.pointer = pointer;
        this.log = log;
    }

    public DBSnapshotPointer getPointer() { return pointer; }
    public DBLog getLog() { return log; }
}
