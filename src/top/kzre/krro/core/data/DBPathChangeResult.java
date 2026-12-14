package top.kzre.krro.core.data;

/**
 * {@link DBSession#pathChanged} 的专属结果：成功带 {@link DBPathStatus}
 * 三态与 {@code steps}（与 {@code pathStats} 同一口径的迁移步数，供调用方
 * 决断「重新物化还是换个观测点」）；{@code UNKNOWN} 时 steps 为 -1 表示
 * 未知，不冒充 0。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}。失败与失效一律由本类表达，不向外抛异常，
 * 底层故障原样作 {@code error} 保留。{@code UNKNOWN} 是正常答案，不进 error。
 */
public final class DBPathChangeResult {
    private final boolean success;
    private final DBPathStatus status;
    private final int steps;
    private final Throwable error;

    private DBPathChangeResult(boolean success, DBPathStatus status, int steps, Throwable error) {
        this.success = success;
        this.status = status;
        this.steps = steps;
        this.error = error;
    }

    public static DBPathChangeResult ok(DBPathStatus status, int steps) {
        return new DBPathChangeResult(true, status, steps, null);
    }
    public static DBPathChangeResult fail(Throwable error) {
        return new DBPathChangeResult(false, null, -1, error);
    }

    public boolean isSuccess() { return success; }
    public DBPathStatus getStatus() { return status; }
    public int getSteps() { return steps; }
    public Throwable getError() { return error; }
}
