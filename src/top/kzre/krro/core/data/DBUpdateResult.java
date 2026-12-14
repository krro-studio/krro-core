package top.kzre.krro.core.data;

/**
 * {@link DBSession#commit(DataItem)} 的专属结果：成功只带新 {@link DBSnapshotPointer}（供下一次操作作指针定位），失败带 {@code error}；不递回 ops / transform / metadata 等 AOF 形态。
 *
 * <p>顶层唯一定义、{@code DB} 前缀、无泛型、不返回裸数据；构造器私有只走
 * {@code ok} / {@code fail}。失败与失效一律由本类表达，不向外抛异常，
 * 底层故障原样作 {@code error} 保留。日后加字段只改这一份。
 */
public final class DBUpdateResult {
    private final boolean success;
    private final DBSnapshotPointer pointer;
    private final Throwable error;

    private DBUpdateResult(boolean success, DBSnapshotPointer pointer, Throwable error) {
        this.success = success;
        this.pointer = pointer;
        this.error = error;
    }

    public static DBUpdateResult ok(DBSnapshotPointer pointer) { return new DBUpdateResult(true, pointer, null); }
    public static DBUpdateResult fail(Throwable e) { return new DBUpdateResult(false, null, e); }

    public boolean isSuccess() { return success; }
    public DBSnapshotPointer getPointer() { return pointer; }
    public Throwable getError() { return error; }
}
