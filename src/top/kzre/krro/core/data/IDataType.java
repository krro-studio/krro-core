package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 用户注册到 Database 的自定义叶子类型处理器。
 *
 * <p>{@link #typeClass()} 返回该处理器负责的实例类型，必须与运行时
 * {@code inst.getClass()} 完全一致；引擎用它作为 data-types 索引的 key。
 * {@link #typeKey()} 是序列化时写入 AOF 的类型标识，读盘回放时按该标识
 * 找回处理器，不把类名字符串或 Class 对象写进值域。
 *
 * <p>实例与差分的持久化编码由实现方负责，走 {@link OutputStream} /
 * {@link InputStream} 而不是一次性物化的 byte[]：调用方可以在自己的物理流上
 * 连续写入或按需读取，大值不必整体进内存。
 *
 * <p><b>调用边界</b>：这四个 write/read 方法仅在落盘与读盘的序列化边界被调用。
 * 内存里的 {@code :diff} op 直接持有 {@link DataDiff} 对象，应用时走
 * {@code DataDiff.apply} / {@code DataDiff.undo}，不做序列化往返。
 * 实现方不得关闭传入的流，流的生命周期由调用方（AOF 记录写/读）管理。
 *
 * @param <T> 该处理器负责的实例类型
 */
public interface IDataType<T> {

    /**
     * 类型标识约定，序列化时候写入管理；在注册集合内须唯一且稳定。
     */
    Keyword typeKey();

    Class<T> typeClass();

    /** 把实例写入流；不关闭流，不物化整块 byte[]。 */
    void writeInstance(OutputStream out, T inst) throws IOException;

    /** 从流读回实例；不关闭流。 */
    T readInstance(InputStream in) throws IOException;

    /** 把差分写入流；不关闭流。 */
    void writeDiff(OutputStream out, DataDiff<T> diff) throws IOException;

    /** 从流还原差分（含两个互逆 IDiff）；不关闭流。 */
    DataDiff<T> readDiff(InputStream in) throws IOException;

    /**
     * 计算 old → next 的差分，返回自包含、可逆的 {@link DataDiff}。
     * 实现方须保证 {@code diff.apply(old)} 等于 {@code next}，
     * 且 {@code diff.undo(next)} 等于 {@code old}。
     */
    DataDiff<T> diff(T old, T next);


}
