package top.kzre.krro.core.data;

/**
 * <b>业务接口对象创建</b>：{@code String url → DBServer}，与
 * {@link DBManagerFactory}（{@code url → DBManager}）对称的依赖倒置工厂。
 *
 * <p>创建链：向静态门面提供 url → 本工厂内部走 {@link DBManagerFactory}
 * 构造<b>那个 url 自己</b>的 {@code DBManager} → 装进 {@link DBServer}
 * 业务责任接口对象。{@link DBRemote} 的<b>同地址空间特例实现</b>私有持有
 * 这个对象；真远程由 {@link DBPeerFactory} 产传输端点、走另一个实现。
 * {@link DBWorkspaces} 按已注入的工厂选择实现，SDK 接口不声明句柄。
 *
 * <p>读物理字节、组 {@link DBBundle} 是 {@code DBServer} 实现的一部分
 * （impl 装配层），不是与 SDK 并列的另一套领域 API。core 只认本工厂与
 * 两个责任接口，不认 codec、不认路径。
 *
 * <p>两端跑同一套装配代码、各持各的 manager，差别只在
 * {@link DBCollabPolicy} 规格——「客户端和服务器是同一个 DB 的两面」。
 */
@FunctionalInterface
public interface DBServerFactory {

    /** 按 url 产出服务器地址空间的服务器责任接口对象；不得返回 null。 */
    DBServer open(String url);
}
