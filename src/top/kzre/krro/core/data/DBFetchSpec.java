package top.kzre.krro.core.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * <b>「拉什么」的显式规格（S0 / G0）</b>：不可变值对象，挂 SDK / 门面层，
 * <b>不进 {@link DBManager} / {@link DBSession} 方法面</b>。
 *
 * <p>对应 git 的 {@code --depth} / {@code --shallow-since} /
 * {@code --shallow-exclude}、{@code --filter=...}、{@code --single-branch}、
 * {@code --negotiation-tip}。用户终于能把「我只要多少历史、哪些载荷、哪条
 * 身份、从哪些顶端报 have」表达出来，而不必接受固定的全量祖先闭包。
 *
 * <p><b>{@link #getWant()} 是「对端身份选择」，不是切换本地当前身份</b>：
 * 当前身份是本地 DB 的全局状态、不显式声明（定稿硬约束）。{@code null}
 * 表示由装配层的 {@link DBRefSpec#peerOf} 从当前身份推出对端名；
 * 与 {@code git fetch origin main} 指定远端分支、而非改 HEAD 同层区分。
 *
 * <p><b>S0 的能力边界，写死不抢跑</b>：
 * <ul>
 *   <li>{@code depth} 只回显进 {@link DBFetchPreview#getDepth()}，
 *       <b>不截断 COMMIT 链、不伪造 CHECKPOINT 编号</b>（G6 → S3）；</li>
 *   <li>{@code filter} 非 {@link DBBlobFilter#NONE} 时门面明确失败，
 *       不伪造 promisor 的「字节待取」态（G3 → S3）；</li>
 *   <li>{@code haveTips} 只在共享判据层收窄 have 摘要，不新增求值内核；</li>
 *   <li>{@code singleRef} 只影响 want 选择与预览的声明范围，
 *       <b>绝不裁剪 {@link DBBundle#getDeclaredRefs()}</b>——声明视图必须
 *       全量 {@code published()}，否则 {@code refreshPeerDeclared} +
 *       {@code prunePeerDeclared} 会误剪其它 PEER_DECLARED 条目。</li>
 * </ul>
 *
 * <p>纯值对象，不内嵌 {@code Result}、不持有句柄、不写盘、不产凭据。
 */
public final class DBFetchSpec {

    private final DBRefId want;
    private final Integer depth;
    private final DBBlobFilter filter;
    private final long blobLimit;
    private final List<DBSnapshotPointer> haveTips;
    private final boolean singleRef;

    public DBFetchSpec(DBRefId want, Integer depth, DBBlobFilter filter,
                       long blobLimit, List<DBSnapshotPointer> haveTips,
                       boolean singleRef) {
        if (depth != null && depth <= 0) {
            throw new IllegalArgumentException("depth 必须为正数: " + depth);
        }
        if (blobLimit < 0) {
            throw new IllegalArgumentException("blobLimit 不得为负: " + blobLimit);
        }
        this.want = want;
        this.depth = depth;
        this.filter = Objects.requireNonNull(filter, "filter");
        this.blobLimit = blobLimit;
        this.haveTips = Collections.unmodifiableList(new ArrayList<>(
                haveTips == null ? Collections.<DBSnapshotPointer>emptyList() : haveTips));
        for (DBSnapshotPointer p : this.haveTips) Objects.requireNonNull(p, "haveTips 元素");
        this.singleRef = singleRef;
    }

    /** 默认规格：当前身份经 refspec 推出、无深度、无过滤、全林 have、单身份。 */
    public static DBFetchSpec defaults() {
        return new DBFetchSpec(null, null, DBBlobFilter.NONE, 0L, null, true);
    }

    /** 指定对端身份的便捷构造；其余取默认。 */
    public static DBFetchSpec of(DBRefId want) {
        return new DBFetchSpec(want, null, DBBlobFilter.NONE, 0L, null, true);
    }

    /**
     * S1 接线修复：把「{@code want == null} ⇒ 由当前本地身份经 refspec
     * 推出对端名」这一步的结果固化进规格，交给 SDK 的
     * {@code negotiatePlan} 解析。门面不解析两次，SDK 也不必猜身份；
     * 产出新值对象，原规格不变。
     */
    public DBFetchSpec withWant(DBRefId want) {
        return new DBFetchSpec(want, depth, filter, blobLimit, haveTips, singleRef);
    }

    /** 对端身份选择；{@code null} ⇒ 由当前本地身份经 refspec 推出。 */
    public DBRefId getWant() { return want; }
    /** 期望深度；S0 只回显，不截断链。 */
    public Integer getDepth() { return depth; }
    public DBBlobFilter getFilter() { return filter; }
    /** {@link DBBlobFilter#BLOB_LIMIT} 的字节阈值；其余模式恒 0。 */
    public long getBlobLimit() { return blobLimit; }
    /** have 摘要的来源顶端（{@code --negotiation-tip}）；空 ⇒ 全林。 */
    public List<DBSnapshotPointer> getHaveTips() { return haveTips; }
    /** 是否只预览单一对端身份；不影响 bundle 声明视图全量刷新。 */
    public boolean isSingleRef() { return singleRef; }
}
