package top.kzre.krro.core.data;

/**
 * 乐观锁冲突：多个 {@link DBSession} 实例共享同一份 Flyweight 内存态时，
 * 某个实例基于旧 {@link DBSnapshotPointer} 算出的新态在 CAS 提交时已被
 * 别的实例抢先推进。
 *
 * <p>作为 {@code Result.failure(...)} 的异常载荷返回，不向外抛；调用方读到
 * {@code isSuccess() == false} 后经 {@code head()} / {@code state()} 重取
 * 指针再试。定位全部走显式指针，不再用裸 version。
 */
public final class DBOptimisticLockException extends RuntimeException {
    private final DBSnapshotPointer expected;
    private final DBSnapshotPointer actual;

    public DBOptimisticLockException(DBSnapshotPointer expected, DBSnapshotPointer actual) {
        super("DB optimistic lock conflict: expected=" + expected
                + ", actual=" + actual);
        this.expected = expected;
        this.actual = actual;
    }

    public DBSnapshotPointer getExpected() { return expected; }
    public DBSnapshotPointer getActual() { return actual; }
}
