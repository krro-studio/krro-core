package top.kzre.krro.core.data;

/**
 * 用户注册到 Database 的自定义叶子类型处理器。
 *
 * <p>{@link #typeClass()} 返回该处理器负责的实例类型，必须与运行时
 * {@code inst.getClass()} 完全一致；引擎用它作为 data-types 索引的 key。
 * 实例与差分的序列化由实现方负责，引擎只透传 byte[]。
 *
 * @param <T> 该处理器负责的实例类型
 */
public interface IDataType<T> {

    Class<T> typeClass();

    byte[] instanceToBytes(T inst);

    T bytesToInstance(byte[] data);

    byte[] diffToBytes(DataDiff<T> diff);

    DataDiff<T> bytesToDiff(byte[] data);

    /**
     * 计算 old → next 的差分，返回自包含、可逆的 {@link DataDiff}。
     * 实现方须保证 {@code diff.apply(old)} 等于 {@code next}，
     * 且 {@code diff.undo(next)} 等于 {@code old}。
     */
    DataDiff<T> diff(T old, T next);
}
