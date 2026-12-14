package top.kzre.krro.core.data;

/**
 * COMMIT 操作的专属结果：带 SHA 的可靠 {@link DBSnapshotPointer} 与本次写下的审计 {@link DBLog}（{@link DBLog.Kind#COMMIT}）。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}。失败与失效一律由本类表达，不向外抛异常，
 * 底层故障原样作 {@code error} 保留。
 */
public final class DBCommitResult {
    private final boolean success;
    private final DBSnapshotPointer pointer;
    private final DBLog log;
    private final Throwable error;

    private DBCommitResult(boolean success, DBSnapshotPointer pointer, DBLog log, Throwable error) {
        this.success = success;
        this.pointer = pointer;
        this.log = log;
        this.error = error;
    }

    public static DBCommitResult ok(DBSnapshotPointer pointer, DBLog log) { return new DBCommitResult(true, pointer, log, null); }
    public static DBCommitResult fail(Throwable e) { return new DBCommitResult(false, null, null, e); }

    public boolean isSuccess() { return success; }
    public DBSnapshotPointer getPointer() { return pointer; }
    public DBLog getLog() { return log; }
    public Throwable getError() { return error; }
}
