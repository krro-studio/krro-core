package top.kzre.krro.core.data;

/**
 * 一个合法的数据项：值 + 形态标记。
 *
 * <p>本类是**叶子项**：值树里出现 {@code DataItem} 的位置标注的是一个
 * 类型化实例叶子（{@link DataKind#INSTANCE}）；一个合法值还可以是裸
 * {@code java.util.Map} / {@code java.util.List} 容器，或<b>裸 EDN 标量</b>——
 * 容器糖与标量糖都不包 {@code DataItem}，只为减少对象构造与 GC 压力。
 * 顶层（oplog 的 old/new item、checkpoint root、seed）因签名固定为本类，用
 * {@link DataKind#MAP} / {@link DataKind#VECTOR} 标注该项是容器、用
 * {@link DataKind#EDN_SCALAR} 标注该项是标量：这是 path 根的不得不包装。
 *
 * <p>{@link #getData()} 对 MAP / VECTOR 返回 Java 集合视图：键为封闭标量，而
 * <b>值是任意合法值</b>（裸标量、{@code DataItem} 的 INSTANCE 叶子，或裸
 * Map / List 容器），不是固定的 {@code DataItem}。序列化边界按 {@code java.util.Map} / {@code java.util.List}
 * 接口运行时分派递归读写，不转型到任何 {@code clojure.lang.*} 容器具体类、
 * 不比较、不解释内容。
 * {@link DataKind#EDN_SCALAR} 用封闭标量 tag 固定编解码；{@link DataKind#INSTANCE}
 * 交给 {@code IDataType} 的流方法写，落盘时若 {@code data instanceof IProxy} 则
 * 写引用项（typeKey + blob 路径），本类对引用项没有任何表示。
 */
public final class DataItem {
    private final Object data;
    private final DataKind kind;

    private DataItem(Object data, DataKind kind) {
        this.data = data;
        this.kind = kind;
    }

    public static DataItem instance(Object data) {
        return new DataItem(data, DataKind.INSTANCE);
    }

    public static DataItem map(Object data) {
        return new DataItem(data, DataKind.MAP);
    }

    public static DataItem vector(Object data) {
        return new DataItem(data, DataKind.VECTOR);
    }

    public static DataItem scalar(Object data) {
        return new DataItem(data, DataKind.EDN_SCALAR);
    }

    public Object getData() {
        return data;
    }

    public DataKind getKind() {
        return kind;
    }
}
