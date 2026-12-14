package top.kzre.krro.core.data;

/**
 * spec(id) 查询：DBManager 的专属结果类，顶层唯一定义、无泛型、不返回裸数据。
 *
 * <p>失败与失效一律由本类表达，不向外抛异常；底层故障原样作
 * {@code error} 保留，不静默降级。构造器私有，只走 {@code ok} / {@code fail}。
 * 日后本结果想加字段只改这一份，方法签名与别的结果类一个不动。
 */
public final class DBSpecResult {
    private final boolean success;
    private final DBSpec spec;
    private final Throwable error;

    private DBSpecResult(boolean success, DBSpec spec, Throwable error) {
        this.success = success;
        this.spec = spec;
        this.error = error;
    }

    public static DBSpecResult ok(DBSpec spec) { return new DBSpecResult(true, spec, null); }
    public static DBSpecResult fail(Throwable e) { return new DBSpecResult(false, null, e); }

    public boolean isSuccess() { return success; }
    public DBSpec getSpec() { return spec; }
    public Throwable getError() { return error; }
}
