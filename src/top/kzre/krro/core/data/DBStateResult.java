package top.kzre.krro.core.data;

/**
 * 查询当前权威状态的专属结果：DBManager 内部已从 Checkpoint 应用所有 Commit，交付 {@code state} 与 {@code head} 指针。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}。失败与失效一律由本类表达，不向外抛异常，
 * 底层故障原样作 {@code error} 保留。日后加字段只改这一份。
 */
public final class DBStateResult {
    private final boolean success;
    private final DataItem state;
    private final DBSnapshotPointer head;
    private final Throwable error;

    private DBStateResult(boolean success, DataItem state, DBSnapshotPointer head, Throwable error) {
        this.success = success;
        this.state = state;
        this.head = head;
        this.error = error;
    }

    public static DBStateResult ok(DataItem state, DBSnapshotPointer head) { return new DBStateResult(true, state, head, null); }
    public static DBStateResult fail(Throwable e) { return new DBStateResult(false, null, null, e); }

    public boolean isSuccess() { return success; }
    public DataItem getState() { return state; }
    public DBSnapshotPointer getHead() { return head; }
    public Throwable getError() { return error; }
}
