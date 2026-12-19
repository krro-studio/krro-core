package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import clojure.lang.Keyword;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * <b>组合门面：用户唯一可见的上层操作接口</b>。
 *
 * <p>同时掌管 {@link DBLocal}（本地责任）与 {@code DBRemote}（远程责任），
 * <b>承担两者的交流</b>。用户永不直接接触远程：{@code DBPeer} 与
 * {@code DBRemote} 都不对外暴露，本类只给组合动作。当前身份是本地
 * DB 全局状态、不显式声明，动作不收 {@code refId}、不收 manager。
 *
 * <p><b>合并规则不在这里</b>：分流判据、净变换融并、一份 partition 切组、
 * 不相交/相交判定、lease 新鲜度，全由共享领域层 {@link DBCollabRules}
 * 承担（客户端 SDK 执行、服务器责任接口校验共用同一套）；准入由本地规格
 * 经同一判据分派，对端协商与 bundle 组装由 {@code DBRemote} 承担。本类只做<b>编排顺序</b>与把
 * 只读判据的结果接到 {@link DBManager#absorb} / {@link DBManager#land} /
 * {@link DBManager#head} 三个写原语上——「原语有限、业务外置」的收口。
 *
 * <p><b>S0：规格与预览</b>：{@link DBFetchSpec} 让调用方表达「拉什么」
 * （对端身份 / depth / filter / haveTips / singleRef），{@link #plan} 出
 * {@link DBFetchPreview} 的「将取什么」，{@link #status} / {@link #refs}
 * 两个纯读动作补上可观测性；S1 再加 {@link #missing} 一个纯读诊断。
 * 六个组合动作的旧签名一律保留并委托
 * {@link DBFetchSpec#defaults()}，存量调用方零改动。
 * <b>{@code spec.getWant()} 是对端身份选择，不是切换本地当前身份</b>。
 *
 * <p><b>核心不对称</b>：pull 允许同图分叉（外部化挂起 / rebase 落地），
 * push 只允许本地进度先于远程。分叉只在本地侧存在与消解，新提交一律由
 * {@code land} 挂在<b>远程链</b>上，托管端始终单链。
 *
 * <p><b>值树求值不靠新原语</b>：任意位置快照由 {@code DBManager.diff} 的
 * {@link DBDiffSequence} 在已知值树上正向 apply；两状态间净变换由
 * {@link Databases#createDatabaseDiff} 给出。IProxy 懒加载 + diff 结构共享
 * 使两份快照不复制未改动块。
 */
public final class DBWorkspace {

    /** 单条记录 / 单个 blob 的上限，仅用于 {@link DBFetchPreview} 的字节上界估计。 */
    private static final long EST_RECORD_LIMIT = 1L << 20;
    private static final long EST_BLOB_LIMIT = 1L << 20;

    private final DBLocal local;
    private final DBRemote remote;   // 私有：用户永不接触远程

    private DBWorkspace(DBLocal local, DBRemote remote) {
        this.local = Objects.requireNonNull(local, "local");
        this.remote = remote;
    }

    /** 完整装配：两个责任接口都在，可跑全部动作。 */
    public static DBWorkspace of(DBLocal local, DBRemote remote) {
        return new DBWorkspace(local, Objects.requireNonNull(remote, "remote"));
    }

    /** 只本地责任的装配：供 deliver / abandon 这类不产生交流的动作使用。 */
    public static DBWorkspace localOnly(DBLocal local) {
        return new DBWorkspace(local, null);
    }

    private DBManager mgr() { return local.manager(); }

    /** 需要交流的动作取远程责任；未装配时明确报错。 */
    private DBRemote remote() {
        if (remote == null) throw new IllegalStateException(
                "未装配远程责任：本动作需要两端交流");
        return remote;
    }

    private DBFetchSpec norm(DBFetchSpec spec) {
        return spec == null ? DBFetchSpec.defaults() : spec;
    }

    /**
     * S1 接线修复：把 refspec 推出的对端身份固化进规格，再交给 SDK。
     * 门面只解析一次（{@code wantOf} 用同一份 spec 校验发布），
     * SDK 的 {@code negotiatePlan} 不再用 DEFAULT 二次猜测。
     */
    private DBFetchSpec resolved(DBFetchSpec spec) {
        DBFetchSpec base = norm(spec);
        return base.getWant() == null ? base.withWant(local.peerRef()) : base;
    }

    /** 解析本次动作的对端位置：spec 指定身份优先，否则由当前身份经 refspec 推出。 */
    private DBSnapshotPointer wantOf(DBRemote r, DBFetchSpec spec) {
        DBRefId rid = spec.getWant() == null ? local.peerRef() : spec.getWant();
        DBSnapshotPointer want = r.refs().get(rid);
        if (want == null) throw new IllegalStateException("对端未发布身份: " + rid.name());
        return want;
    }

    /** S0 只支持 {@link DBBlobFilter#NONE}；其余需 promisor 惰性取（S3）。 */
    private static IllegalStateException unsupportedFilter(DBFetchSpec spec) {
        return new IllegalStateException("该 filter 需 S3 promisor 支持: " + spec.getFilter());
    }

    private Set<String> haveOf(DBHistoryForest f, DBFetchSpec spec) {
        return DBCollabRules.haveDigest(f, spec.getHaveTips());
    }

    // ═══════════════════ 六个组合动作 ═══════════════════

    /** 旧签名：委托默认规格。 */
    public Result<DBPlanResult> plan(Keyword dbid) {
        return plan(dbid, DBFetchSpec.defaults());
    }

    /**
     * <b>A 组发现/声明（dry-run）</b>：git {@code ls-remote} +
     * {@code fetch --dry-run} 同口径的零状态变更。只读对端 {@code refs()}
     * 与本地审计树林，先经对端协商出祖先闭包差集组装
     * {@link DBFetchPreview}，再出<b>拓扑预判</b>：快进 ⇒
     * {@code FAST_FORWARD}；非快进一律保守标 {@code INTERSECTING}，
     * 相交细判由 {@link #pull} 完成。{@code clashingPaths} 恒为空集。
     *
     * <p><b>诚实边界</b>：有了预览也<b>不偷看对象内容</b>——verdict 仍按
     * 本地 {@code parentMap}，本地树林缺 {@code want} 节点时保守
     * {@code INTERSECTING}；{@code boundaryKeys} 自 S1 起由会话级
     * {@code DBFetchPlan.getBoundary()} 精确给出（S0 恒空是历史口径）；
     * {@code depth} 只回显、不截断 COMMIT 链。
     */
    public Result<DBPlanResult> plan(Keyword dbid, DBFetchSpec spec) {
        Objects.requireNonNull(dbid, "dbid");
        DBFetchSpec sp = resolved(spec);
        if (!sp.getFilter().supportedInS0()) return Result.failure(unsupportedFilter(sp));
        try {
            DBRemote r = remote();
            DBSnapshotPointer want = wantOf(r, sp);
            DBHistoryForest f = local.forest(dbid);
            Set<String> have = haveOf(f, sp);
            // S1：协商结果提升为会话级 DBFetchPlan，boundary 精确随包（G7 余项）
            DBFetchPlan fp = r.negotiatePlan(sp, have);
            List<DBSnapshotPointer> missing = fp.getMissing();

            List<String> missingKeys = new ArrayList<>();
            boolean cpIncluded = false;
            int commitCount = 0;
            for (DBSnapshotPointer p : missing) {
                missingKeys.add(DBCollabRules.key(p));
                if (p.getCommit() == null) cpIncluded = true; else commitCount++;
            }
            Set<String> boundaryKeys = new LinkedHashSet<>();
            for (DBSnapshotPointer p : fp.getBoundary()) boundaryKeys.add(DBCollabRules.key(p));
            Map<DBRefId, DBSnapshotPointer> declared = sp.isSingleRef()
                    ? Collections.singletonMap(local.peerRef(), want)
                    : new LinkedHashMap<>(fp.getDeclared());
            // blobCount 按每个 COMMIT 节点预估一条 blob 引用：plan 看不到对象内容，
            // 这是估计值；bytesUpper 是按估计条目数 × 单条上限的粗略上界。
            DBFetchPreview preview = new DBFetchPreview(missingKeys,
                    boundaryKeys, missing.size(), commitCount,
                    (long) missing.size() * EST_RECORD_LIMIT
                            + (long) commitCount * EST_BLOB_LIMIT,
                    cpIncluded, sp.getDepth(), declared, fp.getBytesExact());

            DBFlowVerdict v = DBCollabRules.isFastForward(
                    DBCollabRules.parentMap(f), f.getHead(), want)
                    ? DBFlowVerdict.FAST_FORWARD : DBFlowVerdict.INTERSECTING;
            return Result.success(new DBPlanResult(v,
                    Collections.<List<Object>>emptySet(), want, have, preview));
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    /** 旧签名：委托默认规格。 */
    public Result<DBAbsorbResult> fetch(Keyword dbid) {
        return fetch(dbid, DBFetchSpec.defaults());
    }

    /**
     * <b>B 组信息到达</b>：want/have 祖先闭包差集 → bundle → 逐项校验 →
     * 一次性并图；<b>不动 Ref</b>。协商用 sha 摘要而非日志条数；
     * {@code haveTips} 由共享判据层收窄摘要，{@code filter} 交给 SDK 的
     * 服务器责任接口决定载荷选择。S1：协商结果装进会话级
     * {@link DBFetchPlan}，经参数传给 {@code fetch(plan, spec)}，全程无状态。
     */
    public Result<DBAbsorbResult> fetch(Keyword dbid, DBFetchSpec spec) {
        Objects.requireNonNull(dbid, "dbid");
        DBFetchSpec sp = resolved(spec);
        if (!sp.getFilter().supportedInS0()) return Result.failure(unsupportedFilter(sp));
        try {
            DBRemote r = remote();
            Set<String> have = haveOf(local.forest(dbid), sp);
            // S1：会话级 plan 从 negotiatePlan 出、经参数传给 fetch，全程无状态
            DBFetchPlan fp = r.negotiatePlan(sp, have);
            DBBundle bundle = r.fetch(fp, sp);
            return mgr().absorb(dbid, bundle);
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    /** 旧签名：委托默认规格。 */
    public Result<DBPullResult> pull(Keyword dbid) {
        return pull(dbid, DBFetchSpec.defaults());
    }

    /**
     * <b>C 组集成</b>：fetch → 只读判据分流 → 快进 / 自动落地 / 外部挂起。
     * 判定前先在 LCA 值树上求两条<b>净变换</b>，消去「画了瓦片又擦除」这类
     * false positive，再按一份 {@link DBSemanticEngine#partition} 切组。
     */
    public Result<DBPullResult> pull(Keyword dbid, DBFetchSpec spec) {
        Objects.requireNonNull(dbid, "dbid");
        DBFetchSpec sp = resolved(spec);
        try {
            DBRemote r = remote();
            Result<DBAbsorbResult> fr = fetch(dbid, sp);
            if (!fr.isSuccess()) return Result.failure(fr.getException());
            DBSnapshotPointer want = wantOf(r, sp);
            DBHistoryForest f = local.forest(dbid);
            Map<String, String> pm = DBCollabRules.parentMap(f);
            DBSnapshotPointer head = f.getHead();

            if (DBCollabRules.isFastForward(pm, head, want)) {
                Result<DBHeadResult> hr = mgr().head(dbid, want);
                if (!hr.isSuccess()) return Result.failure(hr.getException());
                return Result.success(new DBPullResult(DBFlowVerdict.FAST_FORWARD,
                        null, null, DBCollabRules.notices("进度前进：HEAD 已移到远程位置"),
                        fr.getValue().get(), head, want));
            }

            String lk = DBCollabRules.lcaKey(pm, head, want);
            if (lk == null) return Result.failure(
                    new IllegalStateException("LCA 不存在：两位置不同图，不存在最佳恢复"));
            DBSnapshotPointer lca = DBCollabRules.pointerOf(f, lk);
            DBSpec spec0 = local.specOf(dbid);
            DataItem localTree = local.headTree(dbid);
            DataItem remoteTree = local.treeAt(dbid, head, want, localTree);
            DataItem lcaTree = local.treeAt(dbid, head, lca, localTree);
            DatabaseDiff dLocal = Databases.createDatabaseDiff(spec0.getTypes(), lcaTree, localTree);
            DatabaseDiff dRemote = Databases.createDatabaseDiff(spec0.getTypes(), lcaTree, remoteTree);
            DBSemanticPartition part = spec0.getEngine().partition(lcaTree);
            Set<Keyword> ga = DBCollabRules.groupsOf(part, dLocal.getOps());
            Set<Keyword> gb = DBCollabRules.groupsOf(part, dRemote.getOps());
            Set<Keyword> clash = new LinkedHashSet<>(ga);
            clash.retainAll(gb);

            if (clash.isEmpty()) {
                Result<DBLandResult> lr = mgr().land(dbid, want, dLocal, DBLogMeta.empty());
                if (!lr.isSuccess()) return Result.failure(lr.getException());
                return Result.success(new DBPullResult(DBFlowVerdict.LANDED, null,
                        lr.getValue().get(), DBCollabRules.notices("不相交语义块：已 rebase 到远程链"),
                        fr.getValue().get(), head, lr.getValue().get().getRefPosition()));
            }

            if (!local.admits("suspend")) {
                // bare 等价：不询问用户意图、不产生外部挂起；直接准入拒绝。
                return Result.failure(new IllegalStateException(
                        "SERVER 策略下不产生外部挂起：净变换落在相交语义块，"
                        + "本端无领域层可决议"));
            }
            Set<List<Object>> paths = DBCollabRules.clashingPaths(part, dLocal.getOps(),
                    dRemote.getOps(), clash);
            // S2：同一份挂起材料另给一份纯拓扑键令牌，供外部持久化、会话断开后重入
            // 装未解析的原始规格：默认 pull 的令牌才可文本往返（resolved 会固化 want）
            DBResumeToken token = new DBResumeToken(lca, want, want, head, clash,
                    local.policy(), local.refSpec(), norm(spec));
            DBSuspendTicket ticket = new DBSuspendTicket(paths, localTree, remoteTree,
                    lca, want, want,
                    DBCollabRules.groupedNet(part, dLocal.getOps(), dRemote.getOps(), clash),
                    token);
            Databases.notifyError("协作分流：净变换落在相交语义块，等待外部决议",
                    dbid, ticket);
            return Result.success(new DBPullResult(DBFlowVerdict.SUSPENDED, ticket, null,
                    DBCollabRules.notices("error: 相交语义块，DB 已挂起，等待领域层决议"),
                    fr.getValue().get(), head, head));
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    /**
     * <b>外部决议交付</b>：领域层交回决议后的整棵值树，DB 自己求净变换，
     * 再 {@code land(远程位置, 净变换)} 落一次新 COMMIT。二选一与「参考两边
     * 用新方式得出块的新状态」走同一条路径：外部不碰 ops、不碰提交形状。
     */
    public Result<DBLandResult> deliver(Keyword dbid, DBSuspendTicket ticket,
                                        DBDecision decision, DBLogMeta meta) {
        Objects.requireNonNull(dbid, "dbid");
        Objects.requireNonNull(ticket, "ticket");
        Objects.requireNonNull(decision, "decision");
        if (!local.admits("deliver")) {
            return Result.failure(new IllegalStateException(
                    "SERVER 策略下禁用 deliver：本端无领域层，外部决议不由 DB 接收"));
        }
        try {
            DBSpec spec = local.specOf(dbid);
            DatabaseDiff diff = Databases.createDatabaseDiff(spec.getTypes(),
                    ticket.getRemoteSnapshot(), decision.getValueTree());
            return mgr().land(dbid, ticket.getRemote(), diff,
                    meta == null ? DBLogMeta.empty() : meta);
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    /**
     * <b>放弃本地进度的特例</b>：{@code deliver(remoteSnapshot)} 的退化
     * （diff 为空 ⇒ 不产提交），只剩 {@code head} 纯指针移动 + 
     * {@code msg/error} 通知。本地分叉段作被动残留保留、不即时删除。
     */
    public Result<DBPullResult> abandon(Keyword dbid, DBSuspendTicket ticket) {
        Objects.requireNonNull(dbid, "dbid");
        Objects.requireNonNull(ticket, "ticket");
        if (!local.admits("abandon")) {
            return Result.failure(new IllegalStateException(
                    "SERVER 策略下禁用 abandon：本端不发起放弃本地进度"));
        }
        try {
            Result<DBHeadResult> hr = mgr().head(dbid, ticket.getRemote());
            if (!hr.isSuccess()) return Result.failure(hr.getException());
            Databases.notifyError("已放弃本地进度，直接沿用远程进度", dbid,
                    ticket.getRemote());
            return Result.success(new DBPullResult(DBFlowVerdict.ABANDONED, null, null,
                    DBCollabRules.notices("error: 已放弃本地进度，不产新提交")));
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    // ═══════════════════ S2：工作流阶段动作 ═══════════════════

    /**
     * <b>S2 / {@code rebase --continue}：会话断开后重入</b>。
     *
     * <p>编排顺序：{@link DBCollabRules#resumeValid} 先验 lease / HEAD /
     * 缺节点 → {@link DBCollabRules#rebuildTicket} 从纯拓扑键重算两份快照与
     * {@code netByGroup}（值树求值不靠新原语）→ 重算的相交组再过一次
     * {@code resumeValid} 的 {@code GROUPS_CHANGED} → <b>复用
     * {@link #deliver}</b> 落那一次 {@code land}。四类拒绝都在任何写原语
     * 之前完成，拒绝时图 / Ref / 声明视图 / 日志全不动。
     *
     * <p>落地逻辑只有一处：本入口不自己调 {@code land}，新提交仍由
     * {@code deliver} 挂在 {@code token.remote} 的远程链上（rebase 式）。
     * 拒绝走 {@code Result.failure}，不扩 {@link DBFlowVerdict} 八值。
     */
    public Result<DBLandResult> resume(Keyword dbid, DBResumeToken token,
                                       DBDecision decision, DBLogMeta meta) {
        Objects.requireNonNull(dbid, "dbid");
        Objects.requireNonNull(token, "token");
        Objects.requireNonNull(decision, "decision");
        if (!local.admits("deliver")) {
            return Result.failure(new IllegalStateException(
                    "SERVER 策略下禁用 resume：本端无领域层，外部决议不由 DB 接收"));
        }
        try {
            DBRemote r = remote();
            DBFetchSpec sp = resolved(token.getDefaultFetchSpec());
            DBSnapshotPointer remoteNow = r.refs().get(sp.getWant());
            DBHistoryForest f = local.forest(dbid);
            List<String> reasons = DBCollabRules.resumeValid(token, f, remoteNow, null);
            if (!reasons.isEmpty()) {
                return Result.failure(new IllegalStateException("resume 拒绝: " + reasons));
            }
            DBSuspendTicket rebuilt = DBCollabRules.rebuildTicket(mgr(), dbid, token);
            List<String> groupReasons = DBCollabRules.resumeValid(token, f, remoteNow,
                    rebuilt.getNetByGroup().getClashingGroups());
            if (!groupReasons.isEmpty()) {
                return Result.failure(new IllegalStateException("resume 拒绝: " + groupReasons));
            }
            return deliver(dbid, rebuilt, decision, meta);
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    /** 便捷重载：日志元信息取空。 */
    public Result<DBLandResult> resume(Keyword dbid, DBResumeToken token,
                                       DBDecision decision) {
        return resume(dbid, token, decision, DBLogMeta.empty());
    }

    /**
     * <b>S2 / {@code rebase --abort} 对称形态</b>：与票据版
     * {@link #abandon(Keyword, DBSuspendTicket)} 同口径，但不重建值树
     * （{@code abort} 不需要参考两边）。仍是 {@code resumeValid} 先验，
     * 然后纯 {@code head(remote)} + {@code msg/error} 通知，不产新提交、
     * 本地分叉段作被动残留保留。
     */
    public Result<DBPullResult> abandon(Keyword dbid, DBResumeToken token) {
        Objects.requireNonNull(dbid, "dbid");
        Objects.requireNonNull(token, "token");
        if (!local.admits("abandon")) {
            return Result.failure(new IllegalStateException(
                    "SERVER 策略下禁用 abandon：本端不发起放弃本地进度"));
        }
        try {
            DBFetchSpec sp = resolved(token.getDefaultFetchSpec());
            DBSnapshotPointer remoteNow = remote().refs().get(sp.getWant());
            List<String> reasons = DBCollabRules.resumeValid(
                    token, local.forest(dbid), remoteNow, null);
            if (!reasons.isEmpty()) {
                return Result.failure(new IllegalStateException("abandon 拒绝: " + reasons));
            }
            Result<DBHeadResult> hr = mgr().head(dbid, token.getRemote());
            if (!hr.isSuccess()) return Result.failure(hr.getException());
            Databases.notifyError("已放弃本地进度，直接沿用远程进度", dbid,
                    token.getRemote());
            return Result.success(new DBPullResult(DBFlowVerdict.ABANDONED, null, null,
                    DBCollabRules.notices("error: 已放弃本地进度，不产新提交")));
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    /**
     * <b>S3-a / {@code send-pack} ↔ {@code receive-pack} 投递闭环</b>：
     * 反向快进判定 + lease 新鲜度守卫（干跑判据）→ 组包 →
     * {@link DBRemote#upload} 交对端 → 结构化结果。
     *
     * <p>远程位置必须是本地 HEAD 的祖先才允许推送；非快进即拒绝、
     * <b>不引入 force</b>。lease 是 pull→push 之间期望的远程位置
     * （{@code --force-with-lease} 租约语义），与恢复层 acceptedReasons
     * 同构的 TOCTOU 防护。
     *
     * <p><b>组包边界就是 {@code refs()} 给出的 remotePos</b>：
     * {@code receive-pack} 先广播的那条 ref，不新增「服务器 have」读口。
     * 校验全在对端 {@code DBServer.receive} 里（prerequisites / quarantine /
     * 连通性 / fast-forward），本门面只编排。
     *
     * <p>S3-a 只消费 {@link DBPushSpec#getLease()}；{@code dryRun} /
     * {@code atomic} 归 S3-b 接线，本批不读取，<b>不抢跑</b>。
     */
    public Result<DBPushResult> push(Keyword dbid, DBPushSpec spec) {
        Objects.requireNonNull(dbid, "dbid");
        Objects.requireNonNull(spec, "spec");
        if (!local.admits("push")) {
            // bare 等价：只接收（DBRemote 侧 fast-forward 准入），不发起投递。
            return Result.failure(new IllegalStateException(
                    "SERVER 策略下不发起 push：本端只接收 fast-forward ref 更新"));
        }
        try {
            Map<DBRefId, DBSnapshotPointer> declared = remote().refs();
            DBSnapshotPointer remotePos = declared.get(local.peerRef());
            if (spec.getLease() != null && !spec.getLease().equals(remotePos)) {
                return Result.success(new DBPushResult(DBFlowVerdict.REJECTED,
                        "LEASE_STALE", remotePos));
            }
            DBHistoryForest f = local.forest(dbid);
            DBSnapshotPointer want = f.getHead();
            boolean ok = DBCollabRules.isReverseFastForward(
                    DBCollabRules.parentMap(f), want, remotePos);
            if (!ok) {
                return Result.success(new DBPushResult(DBFlowVerdict.REJECTED,
                        "NON_FAST_FORWARD", remotePos));
            }
            DBFetchSpec fetchSpec = DBFetchSpec.defaults();
            DBFetchPlan plan = DBCollabRules.bundleForUpload(
                    f, want, remotePos, declared, fetchSpec);
            DBBundle bundle = remote().bundleForUpload(plan, fetchSpec);
            Result<DBAbsorbResult> up = remote().upload(bundle, want);
            if (!up.isSuccess()) return Result.failure(up.getException());
            DBAbsorbResult a = up.getValue().get();
            return Result.success(new DBPushResult(DBFlowVerdict.PUSHED, null,
                    remotePos, a.getAbsorbedCount(), a.getBytes(), remotePos, want));
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    /** 旧签名兼容：lease 包装成 {@link DBPushSpec}，其余取默认。 */
    public Result<DBPushResult> push(Keyword dbid, DBSnapshotPointer lease) {
        return push(dbid, DBPushSpec.of(lease));
    }

    public Result<DBPushResult> push(Keyword dbid) {
        return push(dbid, DBPushSpec.defaults());
    }

    // ═══════════════════ S0：两个纯读动作 ═══════════════════

    /**
     * <b>S0 纯读：我在哪、远程在哪、差多少</b>（git {@code status} 同层）。
     * {@code behind} 是对端协商出的祖先闭包差集节点数，{@code ahead}
     * 恒 {@code -1}（判领先需远程拓扑上的 LCA，S0 不猜），
     * {@code diverged} 恒 false，也不含 {@code pending} 字段——不伪造
     * 挂起 / 分叉态。对端协商是只读回溯，不落盘、不动 Ref。
     */
    public Result<DBStatusResult> status(Keyword dbid) {
        Objects.requireNonNull(dbid, "dbid");
        try {
            DBRemote r = remote();
            DBHistoryForest f = local.forest(dbid);
            DBFetchSpec sp = resolved(DBFetchSpec.defaults());
            DBSnapshotPointer remotePos = r.refs().get(sp.getWant());
            Set<DBSnapshotPointer> missing = r.negotiate(sp, haveOf(f, sp));
            return Result.success(new DBStatusResult(DBRefId.DEFAULT, f.getHead(),
                    remotePos, missing.size(), -1, false));
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    /**
     * <b>S0 纯读：对端有哪些具名身份、各自在哪</b>（git {@code ls-remote}
     * / {@code for-each-ref} 同层）。{@code remote} 是对端全量
     * {@code published()}，不受 {@code singleRef} 影响；{@code local}
     * 只含当前身份 → HEAD 一条，完整 LOCAL 注册表读口留 S1。
     */
    public Result<DBRefsView> refs(Keyword dbid) {
        Objects.requireNonNull(dbid, "dbid");
        try {
            DBHistoryForest f = local.forest(dbid);
            Map<DBRefId, DBSnapshotPointer> localMap =
                    Collections.singletonMap(DBRefId.DEFAULT, f.getHead());
            return Result.success(new DBRefsView(remote().refs(), localMap));
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    // ═══════════════════ S1：一个纯读诊断动作 ═══════════════════

    /**
     * <b>S1 纯读：本地缺什么</b>（git {@code rev-list --missing=print} /
     * {@code fsck --connectivity-only} 同层）：{@link DBMissingView} 给出
     * HEAD 祖先链、悬空父节点、声明视图里本地拓扑不存在的位置，全是
     * {@link DBCollabRules#key} 的拓扑键。
     *
     * <p><b>诚实边界</b>：纯拓扑层，不读 blob 字节、不落盘、不刷新注册表；
     * 声明视图用对端 {@code refs()} 全量（core 可靠拿到的那份），不伪造
     * 完整 LOCAL 注册表读口。blob 级诊断需 promisor 惰性取，留 S3。
     */
    public Result<DBMissingView> missing(Keyword dbid) {
        Objects.requireNonNull(dbid, "dbid");
        try {
            DBHistoryForest f = local.forest(dbid);
            return Result.success(DBCollabRules.missingView(f, remote().refs()));
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    // ═══════════════════ S2-b：两个纯读动作 ═══════════════════

    /**
     * <b>S2-b / {@code specs(dbid)}：这次装配按什么规则跑</b>（{@code git config}
     * 同层）。查的是本 {@link DBWorkspace} 实例持有的 {@link DBLocal} 规格，
     * 不引进程级全局；<b>可查不可调</b>，调整仍走装配口。
     *
     * <p>{@code dbid} 只为与其它纯读动作同形，规格本身与具体数据库无关；
     * 准入表由共享判据 {@link DBCollabRules#admits} 求出，不复制一份规则。
     */
    public Result<DBAssemblySpec> specs(Keyword dbid) {
        Objects.requireNonNull(dbid, "dbid");
        try {
            Map<String, Boolean> admits = new LinkedHashMap<>();
            for (String action : Arrays.asList("fetch", "pull", "suspend",
                    "deliver", "abandon", "push")) {
                admits.put(action, local.admits(action));
            }
            return Result.success(new DBAssemblySpec(local.policy(), local.refSpec(),
                    DBFetchSpec.defaults(), admits));
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }

    /**
     * <b>S2-b / {@code resumeStatus(dbid, token)}：这次挂起现在还有效吗</b>
     * （{@code git status} 借 {@code .git/rebase-merge} 显示 rebase-in-progress
     * 同层）。外部拿令牌来问，DB 内零挂起态，不给 {@link DBStatusResult} 加
     * {@code pending}、不查外部缓存。
     *
     * <p><b>纯读</b>：只取对端当前位置 + 本地树林，过一遍
     * {@link DBCollabRules#resumeValid}；不重建值树、不动 Ref、不落盘。
     * 拒绝原因与 {@code MISSING_NODE} 同源给进 {@link DBResumeStatus}，
     * 不扩 {@link DBFlowVerdict} 八值。
     */
    public Result<DBResumeStatus> resumeStatus(Keyword dbid, DBResumeToken token) {
        Objects.requireNonNull(dbid, "dbid");
        Objects.requireNonNull(token, "token");
        try {
            DBFetchSpec sp = resolved(token.getDefaultFetchSpec());
            DBSnapshotPointer remoteNow = remote().refs().get(sp.getWant());
            DBHistoryForest f = local.forest(dbid);
            List<String> reasons = DBCollabRules.resumeValid(token, f, remoteNow, null);
            Set<String> missingKeys = new LinkedHashSet<>();
            for (String r : reasons) {
                if (r.startsWith("MISSING_NODE:")) {
                    missingKeys.add(r.substring("MISSING_NODE:".length()));
                }
            }
            return Result.success(new DBResumeStatus(reasons.isEmpty(), reasons,
                    remoteNow, missingKeys));
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }
}
