package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * <b>S2：可持久化的挂起重入令牌</b>——只装拓扑键，不装值树。
 *
 * <p>对应 git 的 {@code .git/rebase-merge/}：那里只存 {@code head-name} /
 * {@code onto} / {@code orig-head} / {@code msgnum} 这类 oid 与计数，<b>不存
 * 树内容</b>。S1 的 {@link DBSuspendTicket} 能满足同一次调用链里的外部决议
 * （{@code pull} → 领域层 → {@code deliver}），但两份 {@link DataItem} 是
 * IProxy 懒加载引用，会话一断就没了；把整棵值树序列化落盘会物化求值内核、
 * 动所有权，也破坏「挂起期间 DB 内部零原语调用、图/Ref/日志/声明视图全不动」。
 *
 * <p>所以外部领域层持有的是本令牌：重入时 DB 用既有 {@code state} +
 * {@code diff} + {@link Databases#createDatabaseDiff} 从拓扑键重算两份快照
 * 与 {@link DBGroupedNet}（S0 已证值树求值不靠新原语），不新增求值内核、
 * 不新增所有权路径、不落半成品权威态。<b>挂起态仍在外部</b>，
 * {@code rerere} 式决议缓存归领域层，DB 模块不实现。
 *
 * <p>{@link #toLine()} / {@link #fromLine(String)} 给外部一个一行文本的
 * 持久化形状，纯拓扑键 + 规格摘要，绝不含 {@code DataItem}。
 * <b>诚实边界</b>：仅 {@code DBRefSpec.identity()} 与
 * {@link DBFetchSpec#defaults()} 可往返；自定义 refspec / 非默认规格只作
 * 会话内令牌、{@code toLine} 明确拒绝，不猜测丢失的映射细节。
 *
 * <p>纯值对象，不可变、不内嵌 {@code Result}、不持有句柄、不写盘、不产凭据。
 */
public final class DBResumeToken {

    private final DBSnapshotPointer lca;
    private final DBSnapshotPointer remote;
    private final DBSnapshotPointer lease;
    private final DBSnapshotPointer headAtSuspend;
    private final Set<Keyword> clashingGroups;
    private final DBCollabPolicy policy;
    private final DBRefSpec refSpec;
    private final DBFetchSpec defaultFetchSpec;

    public DBResumeToken(DBSnapshotPointer lca, DBSnapshotPointer remote,
                         DBSnapshotPointer lease, DBSnapshotPointer headAtSuspend,
                         Set<Keyword> clashingGroups, DBCollabPolicy policy,
                         DBRefSpec refSpec, DBFetchSpec defaultFetchSpec) {
        this.lca = Objects.requireNonNull(lca, "lca");
        this.remote = Objects.requireNonNull(remote, "remote");
        this.lease = Objects.requireNonNull(lease, "lease");
        this.headAtSuspend = Objects.requireNonNull(headAtSuspend, "headAtSuspend");
        this.clashingGroups = Collections.unmodifiableSet(new LinkedHashSet<>(
                clashingGroups == null ? Collections.<Keyword>emptySet() : clashingGroups));
        this.policy = Objects.requireNonNull(policy, "policy");
        this.refSpec = Objects.requireNonNull(refSpec, "refSpec");
        this.defaultFetchSpec = Objects.requireNonNull(defaultFetchSpec, "defaultFetchSpec");
    }

    public DBSnapshotPointer getLca() { return lca; }
    /** 新提交必须挂在这条链上，push 快进才成立。 */
    public DBSnapshotPointer getRemote() { return remote; }
    /** 期望远程位置，防挂起 → 决议之间远程漂移（TOCTOU）。 */
    public DBSnapshotPointer getLease() { return lease; }
    /** 挂起时的本地 HEAD；重建后图未变才有意义。 */
    public DBSnapshotPointer getHeadAtSuspend() { return headAtSuspend; }
    public Set<Keyword> getClashingGroups() { return clashingGroups; }
    public DBCollabPolicy getPolicy() { return policy; }
    public DBRefSpec getRefSpec() { return refSpec; }
    /** 会话内用于重建的默认规格；不显式声明本地身份。 */
    public DBFetchSpec getDefaultFetchSpec() { return defaultFetchSpec; }

    /** 指针串：拓扑键 + sha（hex，不含分隔符），可逆；{@code memory} 表示无 sha。 */
    private static String ptr(DBSnapshotPointer p) {
        return DBCollabRules.key(p) + "@" + (p.getSha() == null ? "memory" : p.getSha());
    }

    private static DBSnapshotPointer parsePtr(String s) {
        int at = s.lastIndexOf('@');
        if (at < 0) throw new IllegalArgumentException("指针串缺 @ : " + s);
        String k = s.substring(0, at), sha = s.substring(at + 1);
        int slash = k.indexOf('/');
        CheckpointId cp = new CheckpointId(Long.parseLong(k.substring(0, slash)));
        String c = k.substring(slash + 1);
        CommitId cm = "#".equals(c) ? null : new CommitId(Long.parseLong(c));
        return "memory".equals(sha) ? DBSnapshotPointer.memory(cp, cm)
                : DBSnapshotPointer.reliable(cp, cm, sha);
    }

    /**
     * 一行文本：{@code lca|remote|lease|headAtSuspend|groups|policy|refSpec|fetchSpec}。
     * 组名以 {@code ','} 分隔（语义块名由领域层给，与 {@link DBRefId} 命名约束
     * 一致，不含分隔符）。
     */
    /** DBFetchSpec 未覆写 equals，按字段做摘要而非引用比较。 */
    private static String specDigest(DBFetchSpec s) {
        return (s.getWant() == null ? "-" : s.getWant().name()) + "/"
                + s.getDepth() + "/" + s.getFilter() + "/" + s.getBlobLimit() + "/"
                + s.getHaveTips().size() + "/" + s.isSingleRef();
    }

    private static boolean isDefaults(DBFetchSpec s) {
        return s.getWant() == null && s.getDepth() == null
                && s.getFilter() == DBBlobFilter.NONE && s.getBlobLimit() == 0L
                && s.getHaveTips().isEmpty() && s.isSingleRef();
    }

    public String toLine() {
        if (!refSpec.isIdentity()) throw new IllegalStateException(
                "自定义 refspec 不可文本往返：只作会话内令牌");
        if (!isDefaults(defaultFetchSpec)) throw new IllegalStateException(
                "非默认 DBFetchSpec 不可文本往返：只作会话内令牌");
        List<String> names = new ArrayList<>();
        for (Keyword k : clashingGroups) names.add(k.getName());
        return String.join("|", ptr(lca), ptr(remote), ptr(lease), ptr(headAtSuspend),
                String.join(",", names), policy.name(), "identity", "defaults");
    }

    public static DBResumeToken fromLine(String line) {
        Objects.requireNonNull(line, "line");
        String[] f = line.split("\\|", -1);
        if (f.length != 8) throw new IllegalArgumentException("令牌段数不符: " + f.length);
        if (!"identity".equals(f[6]) || !"defaults".equals(f[7])) {
            throw new IllegalArgumentException("只支持 identity / defaults 文本令牌");
        }
        Set<Keyword> groups = new LinkedHashSet<>();
        if (!f[4].isEmpty()) {
            for (String n : f[4].split(",", -1)) groups.add(Keyword.intern(n));
        }
        return new DBResumeToken(parsePtr(f[0]), parsePtr(f[1]), parsePtr(f[2]),
                parsePtr(f[3]), groups, DBCollabPolicy.valueOf(f[5]),
                DBRefSpec.identity(), DBFetchSpec.defaults());
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof DBResumeToken)) return false;
        DBResumeToken t = (DBResumeToken) o;
        return lca.equals(t.lca) && remote.equals(t.remote) && lease.equals(t.lease)
                && headAtSuspend.equals(t.headAtSuspend)
                && clashingGroups.equals(t.clashingGroups) && policy == t.policy
                && refSpec.getMapping().equals(t.refSpec.getMapping())
                && specDigest(defaultFetchSpec).equals(specDigest(t.defaultFetchSpec));
    }

    @Override
    public int hashCode() {
        return Objects.hash(lca, remote, lease, headAtSuspend, clashingGroups,
                policy, refSpec.getMapping(), specDigest(defaultFetchSpec));
    }

    /** 诊断串：非可往返规格也不抛异常（toLine 才拒绝）。 */
    @Override
    public String toString() {
        return "DBResumeToken{" + ptr(lca) + " -> " + ptr(remote)
                + ", head=" + ptr(headAtSuspend) + ", groups=" + clashingGroups
                + ", policy=" + policy + "}";
    }
}
