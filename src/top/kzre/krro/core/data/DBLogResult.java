package top.kzre.krro.core.data;

/**
 * {@link DBLog#decode(byte[])} 的专属结果类：解析成功带 {@link DBLog}，
 * 损坏 / 版本不符 / 尾部多余字节带 {@code error}。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}，失败不向外抛异常，底层故障原样作 {@code error}。
 */
public final class DBLogResult {
    private final boolean success;
    private final DBLog log;
    private final Throwable error;

    private DBLogResult(boolean success, DBLog log, Throwable error) {
        this.success = success;
        this.log = log;
        this.error = error;
    }

    public static DBLogResult ok(DBLog log) { return new DBLogResult(true, log, null); }
    public static DBLogResult fail(Throwable e) { return new DBLogResult(false, null, e); }

    public boolean isSuccess() { return success; }
    public DBLog getLog() { return log; }
    public Throwable getError() { return error; }
}
