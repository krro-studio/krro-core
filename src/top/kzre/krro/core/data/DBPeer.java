package top.kzre.krro.core.data;

import java.util.Map;
import java.util.Set;

/**
 * <b>被封装的传输层 SPI</b>（impl 装配层内部 {@code DBTransport} 三方法的
 * core 侧形状）：不进 {@link DBManager} 契约、不进 {@link DBSession} 必要
 * 方法面、不碰本地权威态，也<b>不对外暴露</b>。
 *
 * <p><b>定位（M2-a 第三步 c2 / c3 修正）</b>：本接口只回答「字节怎么传过去」，
 * 由客户端 SDK {@link DBRemote} 的<b>真远程实现</b>私有持有并封装；用户经
 * {@link DBWorkspace} 只见 SDK 的操作接口，看不到本接口、看不到端点工厂。
 * 与 {@code DBRemote} 不是并列的两套 API——一个是对外暴露「能对远程做
 * 什么」，一个是内部封装「怎么把字节传过去」。
 *
 * <p>远程服务器、本地另一个 DB 目录、另一进程内的 DB 都是本接口的不同
 * 实现；传输方式只是实现细节。pull 与 push 是同一套协商反方向复用，与
 * 「定序走拓扑 + sha、不引入外部权威序 / 版本向量」不冲突：对端给的是
 * <b>声明</b>，是否接受由本地判定能否并进同一张图。
 *
 * <p>三方法对应 git 的 ls-remote / want-have 协商 / pack 传输；refspec
 * 首版简化为同名身份 ↔ 对端同名身份。两端走同一接口、同一份注册表形状。
 */
public interface DBPeer {

    /**
     * 发布本实例的 {@code LOCAL} 具名身份（统一 {@code DBRefStore} 的条目）。
     * 客户端与服务器是同一个 DB 的两面，两端走同一接口、同一份注册表形状；
     * M1 身份类型化：键为 {@link DBRefId}，磁盘行文本仍是字符串、零迁移。
     */
    Map<DBRefId, DBSnapshotPointer> refs();

    /** want/have 祖先闭包差集：从 want 回溯到命中任一 have 即止，不拉旁支。 */
    Set<DBSnapshotPointer> negotiate(DBSnapshotPointer want, Set<String> haveDigest);

    /** 交付 {@link DBBundle}：含 prerequisites、节点、blob、声明视图。 */
    DBBundle fetch(Set<DBSnapshotPointer> missing);
}
