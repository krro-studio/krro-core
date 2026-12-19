package top.kzre.krro.core.data;

/**
 * <b>客户端 SDK 实现的装配入口</b>：{@code String url → DBRemote}，与
 * {@link DBManagerFactory}（{@code url → DBManager}）对称的依赖倒置工厂。
 *
 * <p>创建链：向静态门面提供 url → 本工厂内部走 {@link DBManagerFactory}
 * 构造<b>那个 url 自己</b>的 {@code DBManager} → 装进 {@link DBServer}
 * （服务器责任接口，用于校验）→ 封装进 {@link DBRemote} 的<b>本地同地址
 * 空间实现</b>。{@link DBWorkspaces} 再把本端 manager 与 SDK 组合成用户门面。
 *
 * <p><b>构造责任在工厂，不在 SDK 接口</b>：{@code DBRemote} 是纯能力接口，
 * 具体类是 impl 装配层的实现细节；用户只看 {@link DBWorkspace}，不接触本
 * 工厂、不接触 {@code DBServer}、不接触 {@code DBManager}。
 *
 * <p>当前只做「远程就是本地」的同地址空间实现；真远程需要传输层，是后续
 * 阶段另外一个 {@code DBRemote} 实现，本阶段不铺开。两端跑同一套装配代码、
 * 各持各的 manager：一体两面。
 *
 * <p>core 只认本工厂与两个责任接口，不认 codec、不认物理路径。
 */
@FunctionalInterface
public interface DBRemoteFactory {

    /**
     * <b>S3-a：两参装配</b>。{@code remoteUrl} 产出对端地址空间的
     * {@link DBServer}（用于校验），{@code localUrl} 只用于给 SDK 实现
     * 装配「本端读口」——{@code send-pack} 要从<u>客户端</u>仓库读字节组包。
     * 两者由 impl 工厂走同一个 {@link DBManagerFactory} 产出各自的
     * {@code DBManager}，是同一个 DB 类的两个实例，不产生第二套实现。
     *
     * <p>{@code localUrl} 为 null 时允许只装配对端读口，此时
     * {@link DBRemote#bundleForUpload} 明确报「未装配」，不伪造包。
     */
    DBRemote open(String remoteUrl, String localUrl);

    /** 兼容单参：只装配对端读口（拉方向全功能，上传方向明确报未装配）。 */
    default DBRemote open(String remoteUrl) {
        return open(remoteUrl, null);
    }
}
