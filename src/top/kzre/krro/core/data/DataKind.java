package top.kzre.krro.core.data;

/**
 * 一个合法数据项的形态。
 *
 * <p>对应 {@code data.clj} 中 {@code valid-value?} / {@code scalar?} 的四路判定：
 * 标量、已注册 IDataType 实例、map 容器、vector 容器。容器内部值仍由 Clojure
 * 持久化结构承载，Kotlin 侧只按 {@code DataItem.getKind()} 分支，不解释内容。
 */
public enum DataKind {
    /**
     * DataType 的数据实例，落盘由 {@code IDataType.writeInstance(OutputStream, T)} 负责。
     */
    INSTANCE,

    /**
     * EDN 标量类型。
     */
    EDN_SCALAR,

    /**
     * clojure 持久化 Map 容器。
     */
    MAP,

    /**
     * clojure 持久化序列容器，全部作为 vector 处理。
     */
    VECTOR
}
