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
 * {@link #typeKey()} 是序列化时写入提交记录的类型标识，读盘回放时按该标识
 * 找回处理器，不把类名字符串或 Class 对象写进值域。
 *
 * <p>实例与差分的持久化编码由实现方负责，走 {@link OutputStream} /
 * {@link InputStream} 而不是一次性物化的 byte[]：调用方可以在自己的物理流上
 * 连续写入或按需读取，大值不必整体进内存。
 *
 * <p><b>调用边界</b>：这四个 write/read 方法仅在落盘与读盘的序列化边界被调用。
 * 内存里的 {@code :diff} op 直接持有 {@link DataDiff} 对象，应用时走
 * {@code DataDiff.apply} / {@code DataDiff.undo}，不做序列化往返。
 * 实现方不得关闭传入的流，流的生命周期由调用方（提交记录写/读）管理。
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
     *
     * <p><b>无变化用 {@link DataDiff#empty()} 显式返回</b>，不要造一条
     * 载荷为空的 op：求值内核据此产出零条 {@code Oplog/diff}，既不写盘
     * 也不触发提交。非空差分走 {@link DataDiff#create}。
     */
    DataDiff<T> diff(T old, T next);

    /**
     * <b>实例折叠能力：两态、默认关闭</b>。回答「本叶子内部的两次差分
     * 能否复合成一次差分」，<b>不回答 path 能否覆盖</b>——路径折叠由
     * {@link OplogFold} 在 core 侧完成，与实例是否可折叠无关；含不可折叠
     * 实例时照样覆盖消去，只是幸存的同 path DIFF 序列保留完整、不复合。
     * 默认 false，因此所有已注册类型零改动、折叠收益随类型逐个声明释放。
     */
    default boolean foldable() { return false; }

    /**
     * 把顺序相邻的两条差分复合成一条：<b>{@code apply(fold(a,b)) ≡
     * b.apply(a.apply(t))}</b> 且<b>双向成立</b>——{@code undo} 必须能还原，
     * 复合不能把逆变换弄丢。只在 {@link #foldable()} 为 true 时由
     * {@link OplogFold} 调用；不修改入参、自包含。
     *
     * <p><b>产出新载荷的类型自己承担凭据形态</b>：若复合过程归并了实现
     * {@link IDataOwnship} 的底层 {@link IDiff} 载荷，用
     * {@link DataDiff#create(IDiff, IDiff, java.util.Collection)} 携带它们，
     * 供 {@link DataOwnship#credentialsOf} 统一收集；折叠器本身不碰凭据。
     *
     * @throws UnsupportedOperationException 默认实现（不可折叠）被调用
     */
    default DataDiff<T> fold(DataDiff<T> a, DataDiff<T> b) {
        throw new UnsupportedOperationException("type not foldable");
    }
}
