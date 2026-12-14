package top.kzre.krro.core.data;

/**
 * <b>数据库级 Diff 的契约标记</b>：表达「数据库的数据也是一个
 * {@link DataItem}」这一事实，即数据库通过 diff 达到下一个状态。
 *
 * <p>本接口是 {@link DataItemDiff} 的子类型，当前不新增方法，但<b>在接口上
 * 保留类型区分</b>，服务于两件事：
 * <ol>
 *   <li><b>语义在类型上区分</b>：确实期待数据库级 Diff 的地方声明本类型，
 *       编译期即可挡住「单个数据项的 diff」被误用为数据库根变换；</li>
 *   <li><b>拓展性上的防御性增强</b>：日后本接口若增加契约方法，只有走
 *       {@link Databases#createDatabaseDiff} 这条路径的调用方需要适配，
 *       走 {@link Databases#createDataItemDiff} 的普通求值方不受牵连。</li>
 * </ol>
 *
 * <p><b>唯一暴露点是 {@link Databases#createDatabaseDiff}</b>：
 * {@link Databases.DatabaseDiffSpec} 的 SPI 方法与 {@link DBManager} 履约面
 * 仍用通用 {@link DataItemDiff}，不对实现方做类型假设；门面在这里做一次
 * 契约校验，把 SPI 产出的变换提升为数据库级标记，不合规实现明确拒绝、
 * 不静默降级。实现侧（Clojure 逻辑内核、Kotlin 履约实现）通过 reify 本
 * 标记来标明「这棵 DataItem 是数据库根」；调用方不据此做执行逻辑分派。
 *
 * <p>因此 Clojure 侧退化为 {@link IDiff} 实现者：不再把 {@code Database} /
 * {@code DiffEntry} / {@code DiffHistory} 三个 record 抬成第一等跨桥入口，
 * 也不自行维护 ops 的执行形态；它们只是实现者的内部计算。权威链
 * （{@link CheckpointId} / {@link CommitId} / origin）、当前 HEAD、checkpoint
 * 与 commit 由 {@link DBManager} 从 VFS 读回，值树变换只走
 * {@code DataItemDiff.apply}。
 */
public interface DatabaseDiff extends DataItemDiff {
}
