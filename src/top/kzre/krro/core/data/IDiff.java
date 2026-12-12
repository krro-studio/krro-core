package top.kzre.krro.core.data;

/**
 * 一个自包含的变换：把 T 变为新的 T。
 *
 * <p>实现方必须保证不修改入参 t，并且与配对的另一个 IDiff 互逆
 * （apply 正向、undo 反向，见 {@link DataDiff}）。
 *
 * @param <T> 被变换的实例类型，通常是某个 {@link IDataType} 负责的类型
 */
@FunctionalInterface
public interface IDiff<T> {
    T apply(T t);
}
