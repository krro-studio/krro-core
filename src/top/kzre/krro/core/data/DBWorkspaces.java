package top.kzre.krro.core.data;

import java.util.Objects;

/**
 * <b>静态门面：用户只给 url 串</b>。
 *
 * <p>创建路径：本端 url 走 {@link DBManagerFactory#open(String)} 产出
 * <b>本端</b> {@code DBManager} → 装进 {@link DBLocal}；对端 url 走
 * {@link DBRemoteFactory#open(String, String)} 产出 {@link DBRemote} 业务接口对象
 * （当前为本地同地址空间实现，具体实现是 impl 装配层的细节）；两者组合成
 * {@link DBWorkspace}。用户拿到的是组合后的上层操作接口，<b>永不接触远程、
 * 不接触 DBServer / 不接触 DBManager</b>；合并规则由共享领域层与本地规格
 * 承担，不在门面里。
 *
 * <p>与 {@link Databases#installFactory(DBManagerFactory)} 配套：core 只认
 * factory 接口，具体存储实现由装配方注入。多个 url 产出多个互不干扰的
 * manager，是「客户端与服务器是同一个 DB 按不同合并规则操作」的构造前提。
 * core 不认 codec、不认路径、不伪造能力，对端工厂未装配时明确报错。
 */
public final class DBWorkspaces {

    private DBWorkspaces() {}

    private static DBManagerFactory factory() {
        DBManagerFactory f = Databases.factory();
        if (f == null) throw new IllegalStateException(
                "DBManagerFactory 未装配：请先 Databases.installFactory(...)");
        return f;
    }

    private static DBRemoteFactory remoteFactory() {
        DBRemoteFactory f = Databases.remoteFactory();
        if (f == null) throw new IllegalStateException(
                "DBRemoteFactory 未装配：请先 Databases.installRemoteFactory(...)");
        return f;
    }

    /** 按两个 url 构造完整工作区；规格默认 CLIENT + identity refspec。 */
    public static DBWorkspace open(String localUrl, String remoteUrl) {
        return open(localUrl, remoteUrl, DBCollabPolicy.CLIENT, DBRefSpec.identity());
    }

    /**
     * 完整装配：<b>只产出本端 manager</b>；对端 url 交给 SDK 实现工厂，
     * 由它在对端地址空间构造那个 url 自己的 manager 并装进业务接口对象。
     */
    public static DBWorkspace open(String localUrl, String remoteUrl,
                                   DBCollabPolicy policy, DBRefSpec refSpec) {
        Objects.requireNonNull(localUrl, "localUrl");
        Objects.requireNonNull(remoteUrl, "remoteUrl");
        DBManager localManager = Objects.requireNonNull(
                factory().open(localUrl), "local manager");
        DBRemote remote = Objects.requireNonNull(
                remoteFactory().open(remoteUrl, localUrl), "remote");
        DBLocal local = DBLocal.of(localManager, policy, refSpec);
        return DBWorkspace.of(local, remote);
    }

    /** 只本地责任的装配：deliver / abandon 等不产生两端交流的动作。 */
    public static DBWorkspace openLocal(String url, DBCollabPolicy policy, DBRefSpec refSpec) {
        Objects.requireNonNull(url, "url");
        DBManager m = Objects.requireNonNull(factory().open(url), "manager");
        return DBWorkspace.localOnly(DBLocal.of(m, policy, refSpec));
    }
}
