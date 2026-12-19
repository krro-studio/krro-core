package top.kzre.krro.core.data;

import clojure.lang.Keyword;

/**
 * <b>{@link DBWorkspace#status(Keyword)} 的纯读结果（S0）</b>：对应 git
 * {@code git status} / {@code git log origin/x..x} 给调用方的「我在哪、远程
 * 在哪、差多少」。纯数据类，不内嵌 {@code Result}、不写盘、不产凭据。
 *
 * <p><b>S0 的诚实边界</b>：
 * <ul>
 *   <li>{@link #getIdentity()} 恒为当前身份（本地 DB 全局状态、不显式声明），
 *       不是可切换的入参；</li>
 *   <li>{@link #getBehind()} 是对端协商出的<b>祖先闭包差集节点数</b>
 *       （本地缺多少节点），不是「提交数」也不是内容比较；</li>
 *   <li>{@link #getAhead()} 恒 {@code -1} = 未知：判领先需要远程拓扑上的
 *       LCA，本地树林没有那些节点，S0 不猜；</li>
 *   <li>{@link #isDiverged()} 恒 {@code false}：分叉判定同属 S1/S2 能力，
 *       S0 不伪造挂起/分叉态，也不含 {@code pending} 字段。</li>
 * </ul>
 */
public final class DBStatusResult {
    private final DBRefId identity;
    private final DBSnapshotPointer local;
    private final DBSnapshotPointer remote;
    private final int behind;
    private final int ahead;
    private final boolean diverged;

    public DBStatusResult(DBRefId identity, DBSnapshotPointer local,
                          DBSnapshotPointer remote, int behind, int ahead,
                          boolean diverged) {
        this.identity = identity;
        this.local = local;
        this.remote = remote;
        this.behind = behind;
        this.ahead = ahead;
        this.diverged = diverged;
    }

    public DBRefId getIdentity() { return identity; }
    /** 本地 HEAD 位置。 */
    public DBSnapshotPointer getLocal() { return local; }
    /** 对端当前身份的位置。 */
    public DBSnapshotPointer getRemote() { return remote; }
    /** 本地缺的祖先闭包节点数。 */
    public int getBehind() { return behind; }
    /** {@code -1} = 未知（S0 不判领先）。 */
    public int getAhead() { return ahead; }
    /** S0 恒 false，不伪造分叉态。 */
    public boolean isDiverged() { return diverged; }
}
