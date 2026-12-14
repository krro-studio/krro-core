package top.kzre.krro.core.data;

/**
 * 整个数据库状态历史查询的专属结果，载荷为 {@link DBHistoryForest}
 * （Checkpoint / Commit / DataDiff 形成的树林，多根、互不连通，不是单棵树）。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}。失败与失效一律由本类表达，不向外抛异常，
 * 底层故障原样作 {@code error} 保留。日后加字段只改这一份。
 */
public final class DBHistoryResult {
    private final boolean success;
    private final DBHistoryForest forest;
    private final Throwable error;

    private DBHistoryResult(boolean success, DBHistoryForest forest, Throwable error) {
        this.success = success;
        this.forest = forest;
        this.error = error;
    }

    public static DBHistoryResult ok(DBHistoryForest forest) { return new DBHistoryResult(true, forest, null); }
    public static DBHistoryResult fail(Throwable e) { return new DBHistoryResult(false, null, e); }

    public boolean isSuccess() { return success; }
    public DBHistoryForest getForest() { return forest; }
    public Throwable getError() { return error; }
}
