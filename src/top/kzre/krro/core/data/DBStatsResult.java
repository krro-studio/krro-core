package top.kzre.krro.core.data;

/**
 * 查询迁移统计数据的专属结果，载荷为 {@link DBStats}，供 Session 决策走 diff 还是走 Checkpoint。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}。失败与失效一律由本类表达，不向外抛异常，
 * 底层故障原样作 {@code error} 保留。日后加字段只改这一份。
 */
public final class DBStatsResult {
    private final boolean success;
    private final DBStats stats;
    private final Throwable error;

    private DBStatsResult(boolean success, DBStats stats, Throwable error) {
        this.success = success;
        this.stats = stats;
        this.error = error;
    }

    public static DBStatsResult ok(DBStats stats) { return new DBStatsResult(true, stats, null); }
    public static DBStatsResult fail(Throwable e) { return new DBStatsResult(false, null, e); }

    public boolean isSuccess() { return success; }
    public DBStats getStats() { return stats; }
    public Throwable getError() { return error; }
}
