package top.kzre.krro.core.data;

/**
 * 一个合法数据项的形态。
 *
 * <p>对应 {@code data.clj} 中 {@code valid-value?} / {@code scalar?} 的四路判定：
 * 标量、已注册 IDataType 实例、map 容器、vector 容器。其中
 * {@link #EDN_SCALAR} / {@link #INSTANCE} 标注叶子项；{@link #MAP} /
 * {@link #VECTOR} 标注该项是容器项（非叶子），其内部子项又是合法值：既可以是
 * 新的叶子 {@code DataItem}，也可以是裸 {@code java.util.Map} /
 * {@code java.util.List} 容器，递归。容器本体由 Java 集合接口承载，Kotlin 侧按
 * {@code DataItem.getKind()} 与集合接口分支，不解释内容、不转型到 Clojure 容器类。
 *
 * <p><b>糖与充分性</b>：容器内部直接用裸集合、标量叶子直接用裸标量，都是
 * 省掉一层 {@code DataItem} 包装的语法糖，用于减少对象构造与 GC 压力；
 * <b>不能因此删除本枚举的四个值</b>。只有类型化实例叶子（IProxy / 已注册
 * IDataType 实例）必须由 {@link #INSTANCE} 承载，以及顶层值（oplog item /
 * checkpoint root / seed，即 path 根）签名固定为 {@code DataItem}：容器项由
 * {@link #MAP} / {@link #VECTOR} 标注、标量由 {@link #EDN_SCALAR} 标注、
 * 实例由 {@link #INSTANCE} 标注，四态缺一即不充分。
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
