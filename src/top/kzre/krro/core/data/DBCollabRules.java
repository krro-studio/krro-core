package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import clojure.lang.Keyword;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * <b>共享领域层</b>：`DBRemote`（客户端 SDK，执行具体逻辑）与
 * {@code DBServer}（服务器上仓库操作，用于校验）共用的静态判据与规格入口。
 *
 * <p>两端<b>共享同一套领域知识、用途不同</b>：
 * <ul>
 *   <li>`DBRemote` 用它决定 want / 组请求与 bundle / 分流 / 落地；</li>
 *   <li>`DBServer` 用它校验 prerequisites 命中、bundle 逐项 sha、
 *       fast-forward 准入（非快进即拒绝、不引入 force）。</li>
 * </ul>
 * 不各写一份，避免客户端与服务器对「同一条历史链」给出不同判定；
 * 不进 {@link DBSession} 必要方法面。
 *
 * <p><b>规则不在 {@link DBManager} 里</b>：本类只读审计树林、只做拓扑 + sha
 * 定序与路径代数，不持有状态、不写盘、不产生所有权凭据、不新增形态序号。
 * `DBCollabPolicy` / `DBRefSpec` / `DBFlowVerdict` / 各载荷仍是既有规格，
 * 本类只是把它们与 L0 判据收成一处可复用的入口。
 *
 * <p><b>sha 双口径</b>：`haveDigest` 取 `DBSnapshotPointer.sha` 体系
 * （记录 body 的 SHA，重建可靠指针用）；`DBBundle.Node.sha` 是
 * `sha(payload)` 字节级校验，由 `DBManager.absorb` 的 quarantine 逐项验。
 * 两者绝不混用。
 */
public final class DBCollabRules {

    private DBCollabRules() {}

    // ─────────────────── L0：审计树林上的只读判据 ───────────────────

    /** 拓扑键忽略 sha：图内先后由拓扑 + sha 定序，sha 只作校验不参与键。 */
    public static String key(DBSnapshotPointer p) {
        return p.getCheckpoint().getIdNumber() + "/"
                + (p.getCommit() == null ? "#" : p.getCommit().getIdNumber());
    }

    /**
     * <b>memory 型拓扑边界的唯一入口</b>：把任意位置指针归一成不带 sha 的
     * `DBSnapshotPointer.memory` / `memoryCheckpoint`。
     *
     * <p>prerequisites 只表达「本地必须已有这个拓扑节点」，sha 不参与：
     * `DBSnapshotPointer.sha` 是记录 body 的 SHA，而 quarantine 里的
     * `sha(payload)` 是物理编码字节的 SHA-256，两个口径不可比。可靠指针
     * 一旦进了 `DBBundle.prerequisites`，`absorb` 就会拿物理字节 sha 去比
     * body sha，误报「prerequisites sha 不符」。
     *
     * <p><b>两方向强制复用</b>：fetch 方向的 `VfsDBServer.plan` 命中 have
     * 时用它产边界，upload 方向的 {@link #bundleForUpload} 用 `refs()` 的
     * 可靠位置产边界。此前两处同形各写一遍，正是 S3-a 两次实现回归的
     * 结构性根因之一；core 侧不留第二份归一逻辑。
     */
    public static DBSnapshotPointer boundaryPointer(DBSnapshotPointer p) {
        Objects.requireNonNull(p, "p");
        return p.getCommit() == null
                ? DBSnapshotPointer.memoryCheckpoint(p.getCheckpoint())
                : DBSnapshotPointer.memory(p.getCheckpoint(), p.getCommit());
    }

    /** 节点即边：parent → commit，由 DBCommitNode 反查出 parent map。 */
    public static Map<String, String> parentMap(DBHistoryForest f) {
        Map<String, String> pm = new HashMap<>();
        for (DBCommitNode n : f.getNodes()) {
            String cp = String.valueOf(n.getCheckpoint().getIdNumber());
            String child = key(new NodeKey(cp, n.getCommit()));
            pm.put(child, n.getParent() == null
                    ? cp + "/#" : cp + "/" + n.getParent().getIdNumber());
        }
        return pm;
    }

    /** 仅供 parentMap 构造拓扑键；这里只有 id，不该伪造可靠指针。 */
    public static class NodeKey {
        final String cp;
        final CommitId commit;
        public NodeKey(String cp, CommitId commit) { this.cp = cp; this.commit = commit; }
    }

    public static String key(NodeKey k) {
        return k.cp + "/" + (k.commit == null ? "#" : k.commit.getIdNumber());
    }

    public static List<String> ancestors(Map<String, String> pm, DBSnapshotPointer p) {
        List<String> out = new ArrayList<>();
        String cur = key(p);
        Set<String> seen = new HashSet<>();
        while (cur != null && seen.add(cur)) {
            out.add(cur);
            cur = pm.get(cur);
        }
        return out;
    }

    public static String lcaKey(Map<String, String> pm, DBSnapshotPointer a,
                                DBSnapshotPointer b) {
        Set<String> tb = new HashSet<>(ancestors(pm, b));
        for (String x : ancestors(pm, a)) if (tb.contains(x)) return x;
        return null;
    }

    /** 当前位置是否是新位置的祖先：fast-forward 判据。 */
    public static boolean isFastForward(Map<String, String> pm,
                                        DBSnapshotPointer cur, DBSnapshotPointer remote) {
        return ancestors(pm, remote).contains(key(cur));
    }

    /** 远程位置是否是当前 HEAD 的祖先：反向快进（push 准入）判据。 */
    public static boolean isReverseFastForward(Map<String, String> pm,
                                               DBSnapshotPointer cur, DBSnapshotPointer remote) {
        return ancestors(pm, cur).contains(key(remote));
    }

    /** 把拓扑键还原成可交给 DBManager 的位置指针；sha 命中节点时带可靠 sha。 */
    public static DBSnapshotPointer pointerOf(DBHistoryForest f, String k) {
        int slash = k.indexOf('/');
        long cpId = Long.parseLong(k.substring(0, slash));
        String c = k.substring(slash + 1);
        if ("#".equals(c)) {
            for (CheckpointId cp : f.getCheckpoints())
                if (cp.getIdNumber() == cpId) return DBSnapshotPointer.memoryCheckpoint(cp);
            return DBSnapshotPointer.memoryCheckpoint(new CheckpointId(cpId));
        }
        long cmId = Long.parseLong(c);
        for (DBCommitNode n : f.getNodes()) {
            if (n.getCheckpoint().getIdNumber() == cpId
                    && n.getCommit() != null && n.getCommit().getIdNumber() == cmId) {
                return n.pointer();
            }
        }
        for (CheckpointId cp : f.getCheckpoints())
            if (cp.getIdNumber() == cpId) return DBSnapshotPointer.memory(cp, new CommitId(cmId));
        return DBSnapshotPointer.memory(new CheckpointId(cpId), new CommitId(cmId));
    }

    /** want/have 协商的 have 摘要：sha 集合，不是日志条数。 */
    public static Set<String> haveDigest(DBHistoryForest f) {
        Set<String> out = new LinkedHashSet<>();
        for (DBCommitNode n : f.getNodes()) if (n.getSha() != null) out.add(n.getSha());
        if (f.getHead() != null && f.getHead().getSha() != null) out.add(f.getHead().getSha());
        return out;
    }

    /**
     * S0：{@code --negotiation-tip} 对应物——只报从给定顶端可达的提交。
     * 按拓扑键取回审计树林里的节点 sha；基线位置是 memory 指针、无可靠 sha，
     * 与 {@link #haveDigest(DBHistoryForest)} 同口径不纳入。空 tips ⇒ 全林。
     *
     * <p>仍是共享静态判据，不进 {@link DBManager}、不新增求值内核。
     */
    public static Set<String> haveDigest(DBHistoryForest f, List<DBSnapshotPointer> tips) {
        if (tips == null || tips.isEmpty()) return haveDigest(f);
        Map<String, String> pm = parentMap(f);
        Set<String> out = new LinkedHashSet<>();
        for (DBSnapshotPointer tip : tips) {
            if (tip == null) continue;
            for (String k : ancestors(pm, tip)) {
                DBSnapshotPointer p = pointerOf(f, k);
                if (p.getSha() != null) out.add(p.getSha());
            }
        }
        return out;
    }

    // ─────────────────── 规格判据与共享窄封装 ───────────────────

    /** 准入：SERVER（bare）不询问用户意图、不发起投递、不接收外部决议。 */
    public static boolean admits(DBCollabPolicy policy, String action) {
        if (policy != DBCollabPolicy.SERVER) return true;
        return !("deliver".equals(action) || "abandon".equals(action)
                || "push".equals(action) || "suspend".equals(action));
    }

    /** 当前身份在对端声明视图里的键；当前身份是本地 DB 全局状态、不显式声明。 */
    public static DBRefId peerRef(DBRefSpec refSpec) {
        return refSpec.peerOf(DBRefId.DEFAULT);
    }

    public static Set<Keyword> groupsOf(DBSemanticPartition part, List<Oplog> ops) {
        Set<Keyword> out = new LinkedHashSet<>();
        for (Oplog o : ops) out.add(part.groupOf(o.getPath()));
        return out;
    }

    /** 落在相交组里的语义块路径，交外部领域层参考两边得出新状态。 */
    public static Set<List<Object>> clashingPaths(DBSemanticPartition part,
                                                  List<Oplog> a, List<Oplog> b,
                                                  Set<Keyword> clash) {
        Set<List<Object>> out = new LinkedHashSet<>();
        for (List<Oplog> ops : java.util.Arrays.asList(a, b)) {
            for (Oplog o : ops) {
                if (clash.contains(part.groupOf(o.getPath()))) out.add(o.getPath());
            }
        }
        return out;
    }

    /**
     * <b>S1 / netByGroup</b>：按同一份 {@code partition} + {@link #groupsOf}
     * 口径把两支净变换切进相交组，产出 {@link DBGroupedNet}。供
     * {@link DBSuspendTicket} 携带，领域层不必再算一遍；与
     * {@link DBMergeConflictException} 的 clashingGroups/netA/netB 同口径，
     * 但异常与票据不合并。只读 ops 与划分，不写盘、不产凭据。
     */
    public static DBGroupedNet groupedNet(DBSemanticPartition part,
                                          List<Oplog> a, List<Oplog> b,
                                          Set<Keyword> clash) {
        List<Oplog> netA = a == null ? Collections.<Oplog>emptyList() : a;
        List<Oplog> netB = b == null ? Collections.<Oplog>emptyList() : b;
        Set<Keyword> groups = clash == null ? Collections.<Keyword>emptySet() : clash;
        return new DBGroupedNet(groups, netA, netB,
                byClashingGroups(part, netA, groups), byClashingGroups(part, netB, groups));
    }

    private static Map<Keyword, List<Oplog>> byClashingGroups(DBSemanticPartition part,
                                                              List<Oplog> ops,
                                                              Set<Keyword> clash) {
        Map<Keyword, List<Oplog>> out = new java.util.LinkedHashMap<>();
        for (Keyword g : clash) out.put(g, new ArrayList<Oplog>());
        for (Oplog o : ops) {
            Keyword g = part.groupOf(o.getPath());
            if (out.containsKey(g)) out.get(g).add(o);
        }
        return out;
    }

    /**
     * <b>S1 / missing(dbid)</b>：本地审计树林上的纯拓扑诊断，产出
     * {@link DBMissingView}。{@code declared} 是调用方能可靠拿到的声明视图
     * （对端 {@code refs()} 全量 + 本地当前身份）；core 看不到装配层注册表，
     * 完整 LOCAL 注册表读口不在此伪造。不读 blob 字节、不落盘。
     */
    public static DBMissingView missingView(DBHistoryForest f,
                                            Map<DBRefId, DBSnapshotPointer> declared) {
        Map<String, String> pm = parentMap(f);
        Set<String> nodeKeys = new LinkedHashSet<>();
        for (DBCommitNode n : f.getNodes())
            nodeKeys.add(key(new NodeKey(String.valueOf(n.getCheckpoint().getIdNumber()),
                    n.getCommit())));
        for (CheckpointId cp : f.getCheckpoints())
            nodeKeys.add(cp.getIdNumber() + "/#");
        if (f.getHead() != null) nodeKeys.add(key(f.getHead()));

        Set<String> headReachable = new LinkedHashSet<>();
        if (f.getHead() != null) headReachable.addAll(ancestors(pm, f.getHead()));

        Set<String> dangling = new LinkedHashSet<>();
        for (DBCommitNode n : f.getNodes()) {
            String cp = String.valueOf(n.getCheckpoint().getIdNumber());
            String parentKey = n.getParent() == null
                    ? cp + "/#" : cp + "/" + n.getParent().getIdNumber();
            if (!nodeKeys.contains(parentKey)) dangling.add(parentKey);
        }

        Set<String> gaps = new LinkedHashSet<>();
        if (declared != null) {
            for (DBSnapshotPointer p : declared.values()) {
                if (p != null && !nodeKeys.contains(key(p))) gaps.add(key(p));
            }
        }
        return new DBMissingView(dangling, headReachable, gaps);
    }

    public static List<String> notices(String s) { return Collections.singletonList(s); }

    /** 只读审计树林：两端共用同一取法，不缓存、不跨调用持有。 */
    public static DBHistoryForest forest(DBManager mgr, Keyword dbid) {
        Result<DBHistoryResult> r = mgr.history(dbid);
        if (!r.isSuccess()) throw new IllegalStateException("history 不可得: " + r.getException());
        return r.getValue().get().getForest();
    }

    public static DBSpec specOf(DBManager mgr, Keyword dbid) {
        Result<DBSpecResult> r = mgr.spec(dbid);
        if (!r.isSuccess()) throw new IllegalStateException("spec 不可得: " + r.getException());
        return r.getValue().get().getSpec();
    }

    /** 当前身份 HEAD 的整棵值树。 */
    public static DataItem headTree(DBManager mgr, Keyword dbid) {
        Result<DBStateResult> r = mgr.state(dbid);
        if (!r.isSuccess()) throw new IllegalStateException("state 不可得: " + r.getException());
        return r.getValue().get().getState();
    }

    /** 从已知位置 ref 的值树出发，沿 diff 序列正向 apply 得 target 的值树。 */
    public static DataItem treeAt(DBManager mgr, Keyword dbid, DBSnapshotPointer ref,
                                  DBSnapshotPointer target, DataItem refTree) {
        if (ref.equals(target)) return refTree;
        Result<DBDiffResult> r = mgr.diff(dbid, ref, target);
        if (!r.isSuccess()) throw new IllegalStateException("diff 不可得: " + r.getException());
        return r.getValue().get().getSequence().apply(refTree);
    }

    // ═══════════════════ S2：挂起重入判据与票据重建 ═══════════════════

    /**
     * <b>S2：重入有效性判据</b>（对应 {@code --force-with-lease} /
     * {@code MERGE_HEAD} 校验）。返回拒绝原因列表，空列表即合法重入；
     * <b>纯只读拓扑 + sha 定序，不写盘、不产凭据</b>，调用方必须把四类
     * 拒绝做完在任何写原语之前。
     *
     * <p>四类：{@code LEASE_STALE}（远程漂移，TOCTOU）、
     * {@code HEAD_MOVED}（本地图被别的操作改过）、
     * {@code MISSING_NODE:<key>}（令牌里的 LCA / 远程节点已不在本地图）、
     * {@code GROUPS_CHANGED}（重算相交组与令牌不一致）。
     * {@code clashingNow == null} 表示尚未重算组，跳过第四类检查。
     */
    public static List<String> resumeValid(DBResumeToken token, DBHistoryForest f,
                                           DBSnapshotPointer remoteNow,
                                           Set<Keyword> clashingNow) {
        List<String> reasons = new ArrayList<>();
        if (remoteNow == null || !key(token.getLease()).equals(key(remoteNow))) {
            reasons.add("LEASE_STALE");
        }
        if (!key(f.getHead()).equals(key(token.getHeadAtSuspend()))) {
            reasons.add("HEAD_MOVED");
        }
        Set<String> nodes = new HashSet<>();
        for (DBCommitNode n : f.getNodes()) {
            nodes.add(key(new NodeKey(String.valueOf(n.getCheckpoint().getIdNumber()),
                    n.getCommit())));
        }
        for (CheckpointId cp : f.getCheckpoints()) {
            nodes.add(key(DBSnapshotPointer.memoryCheckpoint(cp)));
        }
        for (DBSnapshotPointer p : java.util.Arrays.asList(
                token.getLca(), token.getRemote())) {
            if (!p.isCheckpoint() && !nodes.contains(key(p))) {
                reasons.add("MISSING_NODE:" + key(p));
            }
        }
        if (clashingNow != null && !clashingNow.equals(token.getClashingGroups())) {
            reasons.add("GROUPS_CHANGED");
        }
        return reasons;
    }

    /**
     * <b>S2：从令牌重建票据</b>——只用既有窄封装 {@link #forest} /
     * {@link #specOf} / {@link #headTree} / {@link #treeAt} 与
     * {@link Databases#createDatabaseDiff}，与 {@code pull} 的相交分支同构，
     * 值树求值不靠新原语。不写盘、不动 Ref、不产凭据；重建出的
     * {@link DBGroupedNet#getClashingGroups()} 交回
     * {@link #resumeValid} 做 {@code GROUPS_CHANGED} 校验。
     */
    public static DBSuspendTicket rebuildTicket(DBManager mgr, Keyword dbid,
                                                DBResumeToken token) {
        DBHistoryForest f = forest(mgr, dbid);
        DBSpec spec0 = specOf(mgr, dbid);
        DataItem localTree = headTree(mgr, dbid);
        DataItem remoteTree = treeAt(mgr, dbid, f.getHead(), token.getRemote(), localTree);
        DataItem lcaTree = treeAt(mgr, dbid, f.getHead(), token.getLca(), localTree);
        DatabaseDiff dLocal = Databases.createDatabaseDiff(spec0.getTypes(), lcaTree, localTree);
        DatabaseDiff dRemote = Databases.createDatabaseDiff(spec0.getTypes(), lcaTree, remoteTree);
        DBSemanticPartition part = spec0.getEngine().partition(lcaTree);
        Set<Keyword> ga = groupsOf(part, dLocal.getOps());
        Set<Keyword> gb = groupsOf(part, dRemote.getOps());
        Set<Keyword> clash = new LinkedHashSet<>(ga);
        clash.retainAll(gb);
        Set<List<Object>> paths = clashingPaths(part, dLocal.getOps(), dRemote.getOps(), clash);
        return new DBSuspendTicket(paths, localTree, remoteTree,
                token.getLca(), token.getRemote(), token.getLease(),
                groupedNet(part, dLocal.getOps(), dRemote.getOps(), clash), token);
    }

    // ─────────────────── S3-a：投递闭环的纯拓扑判据 ───────────────────

    /**
     * <b>S3-a / {@code send-pack} 组包边界</b>：以 {@code refs()} 给出的
     * {@code remotePos} 为 boundary，从本地 {@code want}（= 本地 HEAD）沿
     * parent 链回溯到命中即止，给出拓扑序的 {@link DBFetchPlan}。
     *
     * <p><b>不需要新增「服务器 have 摘要」读口</b>：{@code receive-pack}
     * 先广播的那条 ref 就是边界，客户端按它组包是 git 的原生对偶。
     * 本方法<b>只产纯拓扑值对象</b>，不读物理字节、不组 {@link DBBundle}
     * （组包是 impl 实现细节，由 {@link DBRemote#bundleForUpload} 承担），
     * 不写盘、不产凭据、不进 {@link DBManager} 方法面。
     *
     * <p>{@code declared} 传<b>对端声明视图</b>：上传包经
     * {@code DBServer.receive} 的 absorb 后，
     * {@code refreshPeerDeclared} / {@code prunePeerDeclared} 要看到与
     * 服务器同源的声明，空集会把服务器的 PEER_DECLARED 条目误剪光。
     *
     * @return plan；{@code boundary} 命中 remotePos 时非空，未命中为空集
     *         ⇒ impl 组包后由服务器 prerequisites 校验明确拒绝，
     *         <b>不伪造边界</b>。
     */
    public static DBFetchPlan bundleForUpload(DBHistoryForest f,
                                              DBSnapshotPointer want,
                                              DBSnapshotPointer remotePos,
                                              Map<DBRefId, DBSnapshotPointer> declared,
                                              DBFetchSpec spec) {
        Objects.requireNonNull(f, "f");
        Objects.requireNonNull(want, "want");
        Objects.requireNonNull(remotePos, "remotePos");
        Map<String, String> pm = parentMap(f);
        List<String> chain = ancestors(pm, want);
        String boundaryKey = key(remotePos);
        int idx = chain.indexOf(boundaryKey);
        List<DBSnapshotPointer> missing = new ArrayList<>();
        if (idx >= 0) {
            // ancestors 是 want → 基线；组包要拓扑序（边界之后 → want）
            for (int i = idx - 1; i >= 0; i--) {
                missing.add(pointerOf(f, chain.get(i)));
            }
        }
        Set<DBSnapshotPointer> boundary = new LinkedHashSet<>();
        if (idx >= 0) {
            // 与 fetch 方向 VfsDBServer.plan 共用 boundaryPointer 单一入口，
            // 不在此处重写 memory 归一；sha 双口径绝不混用。
            boundary.add(boundaryPointer(remotePos));
        }
        return new DBFetchPlan(want, missing, boundary, declared,
                spec == null ? DBFetchSpec.defaults() : spec, 0L);
    }
}
