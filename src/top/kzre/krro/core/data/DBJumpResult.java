package top.kzre.krro.core.data;

/**
 * 节点跳转（jump）的专属结果：跳转后的 HEAD。不是 git 的 checkout——本系统没有 branch 抽象，也没有为不同 branch 维护不同 HEAD 指针。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}。失败与失效一律由本类表达，不向外抛异常，
 * 底层故障原样作 {@code error} 保留。
 */
public final class DBJumpResult {
    private final boolean success;
    private final DBSnapshotPointer head;
    private final Throwable error;

    private DBJumpResult(boolean success, DBSnapshotPointer head, Throwable error) {
        this.success = success;
        this.head = head;
        this.error = error;
    }

    public static DBJumpResult ok(DBSnapshotPointer head) { return new DBJumpResult(true, head, null); }
    public static DBJumpResult fail(Throwable e) { return new DBJumpResult(false, null, e); }

    public boolean isSuccess() { return success; }
    public DBSnapshotPointer getHead() { return head; }
    public Throwable getError() { return error; }
}
