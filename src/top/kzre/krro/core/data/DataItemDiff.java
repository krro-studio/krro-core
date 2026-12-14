package top.kzre.krro.core.data;

import java.util.List;

/**
 * 对数据项的 Diff：把一棵 {@link DataItem} 值变为新的 {@link DataItem} 值。
 *
 * <p><b>Oplog 被包装在本接口后面，不再作为裸列表跨桥暴露</b>：唯一执行入口
 * 是 {@code apply(DataItem)}，求值侧（功能插件、Session 的重建/推进）只见
 * 变换，不碰 {@code List<Oplog>}。{@link #getOps()} 是<b>履约面编码出口</b>——
 * 只供 {@link DBManager} 的 commit 与实现层 RecordCodec 序列化记录时取用，
 * 不是给功能插件层的差分/应用 API。
 *
 * <p><b>跨桥与求值的通用契约</b>：SPI 与 {@link DBManager} 履约面签名
 * 用本接口，不对实现方做类型假设。{@link DatabaseDiff} 是它的子类型，
 * 只由 {@link Databases#createDatabaseDiff} 这唯一的门面暴露点返回，
 * 供期待数据库级 Diff 的调用方在类型上区分；普通求值方走
 * {@link Databases#createDataItemDiff} 拿到本接口即可。实现方由 {@link Databases.DatabaseDiffSpec} 注入，
 * Java / Kotlin / Clojure
 * 侧只经 {@link Databases#createDataItemDiff(DataTypeRegistry, DataItem, DataItem)}
 * 取得，不自己 new 实现类、不定义协议或 record。约定与 {@link IDiff} 一致：
 * 不修改入参、自包含；{@link #inverse()} 给出配对互逆的反向变换。
 *
 * <p>容器内部允许裸 {@code java.util.Map} / {@code java.util.List} 作为语法糖，
 * 但顶层签名固定为 {@link DataItem}，四态 {@link DataKind} 缺一即不充分。
 */
public interface DataItemDiff extends IDiff<DataItem> {

    /**
     * 履约面编码出口：这条变换内部的封闭 ops 序列。
     * <b>只由 DBManager / RecordCodec 写盘时取用</b>；求值侧一律走
     * {@code apply}，不据此自行差分或应用。
     */
    List<Oplog> getOps();

    /** 恒等变换判据：ops 为空即无变化，调用方据此拒绝提交，不必触碰 ops。 */
    boolean isEmpty();

    /** 反向变换（undo 方向）；仍是 {@link DataItemDiff} 接口表达，不返回裸列表。 */
    DataItemDiff inverse();
}
