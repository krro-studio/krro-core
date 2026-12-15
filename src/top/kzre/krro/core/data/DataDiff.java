package top.kzre.krro.core.data;

import java.util.Objects;

/**
 * 一对互逆变换：正向 apply 与反向 undo，自包含、可被序列化为 byte[]。
 *
 * <p>对应原 Clojure {@code (defrecord DataDiff [apply undo])}：
 * 两个字段现在都是 {@link IDiff}，本类额外提供 apply/undo 便捷方法，
 * 求值内核与应用器只需调用 {@code .apply} / {@code .undo}。
 *
 * @param <T> 被变换的实例类型
 */
public final class DataDiff<T> {

    private final IDiff<T> applyDiff;
    private final IDiff<T> undoDiff;

    private DataDiff(IDiff<T> applyDiff, IDiff<T> undoDiff) {
        this.applyDiff = applyDiff;
        this.undoDiff = undoDiff;
    }

    public static <V> DataDiff<V> create(IDiff<V> applyDiff, IDiff<V> undoDiff) {
        return new DataDiff<>(
                Objects.requireNonNull(applyDiff, "applyDiff"),
                Objects.requireNonNull(undoDiff, "undoDiff"));
    }

    public static <T> DataDiff<T> empty() {
        return new DataDiff<>(null, null);
    }

    public boolean isEmpty(){
        return applyDiff == null && undoDiff == null;
    }

    public IDiff<T> applyDiff() {
        return applyDiff;
    }

    public IDiff<T> undoDiff() {
        return undoDiff;
    }

    /** 正向变换，等价于 {@code applyDiff().apply(t)}。 */
    public T apply(T t) {
        return applyDiff.apply(t);
    }

    /** 反向变换，等价于 {@code undoDiff().apply(t)}。 */
    public T undo(T t) {
        return undoDiff.apply(t);
    }
}
