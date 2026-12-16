package top.kzre.krro.core.data;

import clojure.lang.IPersistentMap;
import clojure.lang.IPersistentVector;
import clojure.lang.Keyword;
import clojure.lang.Symbol;

import java.net.URI;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 一个合法的数据项：值 + 形态标记。
 *
 * <p>本类是**顶层壳**：只在 path 根 / Oplog 载荷（oplog 的 old/new item、
 * checkpoint root、seed）出现，那里签名固定为本类，用 {@link DataKind#MAP}
 * / {@link DataKind#VECTOR} 标注该项是容器、用 {@link DataKind#EDN_SCALAR}
 * 标注该项是标量、用 {@link DataKind#INSTANCE} 标注类型化实例：这是 path 根
 * 的不得不包装。<b>值树子项一律是裸值</b>——Clojure 持久化 Map / Vector
 * 容器、裸 EDN 标量、裸类型化实例 / {@code IProxy} 叶子，不包 {@code DataItem}。
 *
 * <p>{@link #getData()} 对 MAP / VECTOR 返回 Clojure 持久化容器视图：键为封闭标量，
 * 而<b>值是任意合法值</b>（裸标量、裸类型化实例 / {@code IProxy}、Clojure
 * 持久化容器），不是固定的 {@code DataItem}。序列化边界按
 * {@code java.util.Map} / {@code java.util.List} 接口读取（Clojure 容器本就
 * 实现这两个接口），读盘时直接构造 Clojure 容器，不做任何容器实现转换。
 * {@link DataKind#EDN_SCALAR} 用封闭标量 tag 固定编解码；{@link DataKind#INSTANCE}
 * 交给 {@code IDataType} 的流方法写，落盘时若 {@code data instanceof IProxy} 则
 * 写引用项（typeKey + blob 路径），本类对引用项没有任何表示。
 *
 * <p>{@link #wrap(DataTypeRegistry, Object)} / {@link #isValidScalar(Object)}
 * 是顶层包装的唯一入口：只做 path 根 / Oplog 载荷这一层的 O(1) 形态分派，
 * 不递归、不重建、不修补子项；子项的 INSTANCE 包装 / 解包与合法性校验由
 * Kotlin 编解码标准在写盘读盘的必经遍历里零额外开销承担。
 *
 * <p><b>类型化实例必须命中注册集</b>：{@code wrap} 接 {@link DataTypeRegistry}，
 * 只在 {@code registry.typeFor(data) != null} 时才包成
 * {@link DataKind#INSTANCE}；IProxy 由实现方自己包成 {@code DataItem.instance}。
 * 容器判据同时要求 {@code IPersistentMap} / {@code IPersistentVector}，
 * 不接受 seq 或普通 Java 集合。
 *
 * <p><b>非 JVM 托管资源</b>：类型化实例可以有对象身份、持有池化数据 /
 * 句柄 / 堆外缓冲，GC 兜不了底。这类实例实现 {@link IDataOwnship}（通常
 * 继承 {@link AbstractDataOwnship}），所有权按引用计数交接：session 永远
 * 持有，{@code shared()} 只在向 {@link DBManager} 提交保存磁盘时发生一次，
 * 计数归零时实例自己释放。容器不判断可达性、不遍历值树找资源。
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

    /**
     * data 是否是合法的标量值
     */
    public static boolean isValidScalar(Object data) {
        return data == null ||
                data instanceof Boolean ||
                data instanceof Number ||
                data instanceof String ||
                data instanceof Keyword ||
                data instanceof Symbol ||
                data instanceof Character ||
                data instanceof UUID ||
                data instanceof Date ||
                data instanceof URI;
    }

    /**
     * 把data 包装为 DataItem。
     */
    public static DataItem wrap(DataTypeRegistry registry, Object data) {
        if (data instanceof DataItem) {
            return (DataItem) data;
        }else if (data instanceof Map && data instanceof IPersistentMap){
            return DataItem.map(data);
        }else if (data instanceof List && data instanceof IPersistentVector){
            // 不接受seq
            return DataItem.vector(data);
        }else if (isValidScalar(data)) {
            return DataItem.scalar(data);
        }else if (registry.typeFor(data) != null) {
                return DataItem.instance(data);
        }else {
            throw new IllegalArgumentException("Invalid data item type: " + data.getClass());
        }
    }
}
