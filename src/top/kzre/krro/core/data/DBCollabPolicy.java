package top.kzre.krro.core.data;

/**
 * <b>装配规格：一体两面的唯一差异层</b>（E 段修订）。
 *
 * <p>git 的服务器只是 {@code core.bare=true} 的同一个仓库：对象库、ref
 * 命名空间、pack 协议两端同形，差别只在「无工作树 / index」与
 * {@code receive-pack} 的 fast-forward 准入。对应到 krro，服务器与客户端的
 * DB 是<b>同一个东西按不同合并规则操作</b>，{@link DBManager} /
 * 压缩编排 / 求值内核 / {@link DBPeer} / {@link DBCollab} 不分离实现，
 * 差异只收敛到本规格在装配层决定的<b>准入判据</b>。
 *
 * <p>本枚举不进 {@code DBManager} / {@code DBSession} 方法面、不新增形态
 * 序号、不新增所有权路径、不引入 {@code isServer} 分支到对称层。
 */
public enum DBCollabPolicy {
    /** 默认：有领域层，pull 相交可外部化挂起，deliver / abandon 可用，发起 push。 */
    CLIENT,
    /** bare 等价：不询问用户意图、不产生挂起，deliver / abandon 禁用，只接收 fast-forward ref 更新。 */
    SERVER
}
