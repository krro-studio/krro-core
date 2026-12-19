package top.kzre.krro.core.data;

/**
 * <b>依赖倒置的装配入口</b>：{@code String url → DBManager}。
 *
 * <p>core 只认本接口，不再由上层 {@code install} 一个具体 {@link DBManager}
 * 实例；具体存储实现（VFS / 其它后端）由实现方按 url 产出。按不同 url 可
 * 产出多个互不干扰的真实 manager，这是「客户端与服务器是同一个 DB 按不同
 * 合并规则操作」的构造前提——规则不在这里，在持有 manager 的责任接口里。
 *
 * <p>本接口<b>不含任何合并规则、policy、refspec、身份</b>：它只负责创建
 * 原语层对象。{@code url} 是装配方给的位置串，本层不解释其协议、不拼路径，
 * 解释权归实现方。
 *
 * <p>与 {@link Databases#install(DBManager)} 的关系：后者是过渡期兼容入口，
 * 内部委托为一个忽略 url、恒返回已注入实例的 factory；新装配一律走
 * {@link Databases#installFactory(DBManagerFactory)}。
 */
@FunctionalInterface
public interface DBManagerFactory {

    /** 按 url 产出实际 {@link DBManager}；不得返回 null。 */
    DBManager open(String url);
}
