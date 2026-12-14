package top.kzre.krro.core.data;

/**
 * 查询 from → to 迁移序列的专属结果，载荷为 {@link DBDiffSequence}。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}。失败与失效一律由本类表达，不向外抛异常，
 * 底层故障原样作 {@code error} 保留。日后加字段只改这一份。
 */
public final class DBDiffResult {
    private final boolean success;
    private final DBDiffSequence sequence;
    private final Throwable error;

    private DBDiffResult(boolean success, DBDiffSequence sequence, Throwable error) {
        this.success = success;
        this.sequence = sequence;
        this.error = error;
    }

    public static DBDiffResult ok(DBDiffSequence sequence) { return new DBDiffResult(true, sequence, null); }
    public static DBDiffResult fail(Throwable e) { return new DBDiffResult(false, null, e); }

    public boolean isSuccess() { return success; }
    public DBDiffSequence getSequence() { return sequence; }
    public Throwable getError() { return error; }
}
