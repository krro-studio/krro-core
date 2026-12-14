package top.kzre.krro.core.data;

/**
 * define：DBManager 的专属结果类，顶层唯一定义、无泛型、不返回裸数据。
 *
 * <p>失败与失效一律由本类表达，不向外抛异常；底层故障原样作
 * {@code error} 保留，不静默降级。构造器私有，只走 {@code ok} / {@code fail}。
 * 日后本结果想加字段只改这一份，方法签名与别的结果类一个不动。
 */
public final class DBDefineResult {
    private final boolean success;
    private final Throwable error;

    private DBDefineResult(boolean success, Throwable error) {
        this.success = success;
        this.error = error;
    }

    public static DBDefineResult ok() { return new DBDefineResult(true, null); }
    public static DBDefineResult fail(Throwable e) { return new DBDefineResult(false, e); }

    public boolean isSuccess() { return success; }
    public Throwable getError() { return error; }
}
