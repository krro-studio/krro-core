package top.kzre.krro.core.data;

/**
 * 一个合法的数据项：值 + 形态标记。
 *
 * <p>{@link #getData()} 对 {@link DataKind#MAP} / {@link DataKind#VECTOR} 返回的是
 * Clojure 持久化结构，Kotlin 侧不得转型、遍历或比较，只能原样持有并回传 Clojure
 * 边界；{@link DataKind#INSTANCE} 与 {@link DataKind#EDN_SCALAR} 是跨语言可安全
 * 持有的值。于是 AOF 条目的跨桥面仍是「标准 EDN + IDataType 约定的字节」，
 * 不把 Clojure 运行时语义拖进实现层。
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
