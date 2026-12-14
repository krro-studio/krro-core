package top.kzre.krro.core.data;

/**
 * HEAD 指针移动的专属结果：移动后的 HEAD 与本次写下的审计 {@link DBLog}（{@link DBLog.Kind#HEAD}）。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}。失败与失效一律由本类表达，不向外抛异常，
 * 底层故障原样作 {@code error} 保留。
 */
public final class DBHeadResult {
    private final boolean success;
    private final DBSnapshotPointer head;
    private final DBLog log;
    private final Throwable error;

    private DBHeadResult(boolean success, DBSnapshotPointer head, DBLog log, Throwable error) {
        this.success = success;
        this.head = head;
        this.log = log;
        this.error = error;
    }

    public static DBHeadResult ok(DBSnapshotPointer head, DBLog log) { return new DBHeadResult(true, head, log, null); }
    public static DBHeadResult fail(Throwable e) { return new DBHeadResult(false, null, null, e); }

    public boolean isSuccess() { return success; }
    public DBSnapshotPointer getHead() { return head; }
    public DBLog getLog() { return log; }
    public Throwable getError() { return error; }
}
