package top.kzre.krro.core.data;

/**
 * <b>被封装传输端点的装配入口</b>：{@code String url → DBPeer}，属装配层
 * 内部、<b>用户不可见</b>（M2-a 第三步 c2 定位 / c3 修正保留）。
 *
 * <p>与 {@link DBManagerFactory} 对称，但产出的是<b>被 {@link DBRemote}
 * 真远程实现内部封装的传输端点</b>（impl 侧 {@code DBTransport} 形状），
 * 不是原语层对象：远程上的 {@link DBManager} 是那个仓库自己的本地原语层，
 * 本地客户端不可能、也不该持有它的句柄；本地能合法持有的只有协议端点。
 * 用户只看 {@link DBWorkspace}，不接触本工厂与 {@link DBPeer}。
 *
 * <p><b>「DBPeer 也走一样的创建」的正确读法</b>：对端启动时用它自己的 url
 * 走同一个 {@link DBManagerFactory} 构造自己的 {@code DBManager}、装进自己的
 * 业务责任接口；本接口按 url 装配出连到那个仓库的传输端点。两端跑同一套
 * 装配代码、各持各的 manager，差别只在
 * {@link DBCollabPolicy} 规格——这才是「客户端和服务器是同一个 DB 的两面」。
 *
 * <p>core 只认三方法，不认 codec、不认物理路径、不认传输；具体端点实现
 * （本地另一个 DB 目录 / 进程内 / HTTP）由装配方按 url 注入。
 * 本工厂随 {@code DBPeer} 一起在 c4 门面重定位时从静态门面撤下。
 *
 * <p><b>c3 修正</b>：与 {@link DBServerFactory} 并列，分别对应「真远程走
 * 传输层」与「远程就是本地的同地址空间特例」两种 {@link DBRemote} 实现，
 * 由装配层按已注入的工厂选择，SDK 接口不声明任何句柄。
 */
@FunctionalInterface
public interface DBPeerFactory {

    /** 按 url 产出被封装的传输端点；不得返回 null。 */
    DBPeer open(String url);
}
