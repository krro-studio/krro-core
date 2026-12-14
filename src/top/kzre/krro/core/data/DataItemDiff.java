package top.kzre.krro.core.data;

/**
 * 对数据项的 Diff：把一棵 {@link DataItem} 值变为新的 {@link DataItem} 值。
 *
 * <p>这是 {@code IDiff<DataItem>} 的语义特化，没有新增方法。实现方由
 * {@link Databases.DatabaseDiffSpec} 注入，Java / Kotlin / Clojure 侧只经
 * {@link Databases#createDataItemDiff(DataTypeRegistry, DataItem...)} 取得，
 * 不自己 new 实现类、不定义协议或 record。
 *
 * <p>约定与 {@link IDiff} 一致：不修改入参、自包含、可与配对变换互逆。
 * 容器内部允许裸 {@code java.util.Map} / {@code java.util.List} 作为语法糖，
 * 但顶层签名固定为 {@link DataItem}，四态 {@link DataKind} 缺一即不充分。
 */
public interface DataItemDiff extends IDiff<DataItem> {
}
