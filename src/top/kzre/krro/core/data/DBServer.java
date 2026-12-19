package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import clojure.lang.Keyword;

import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * <b>服务器责任接口：服务器上仓库的操作，<u>用于校验</u></b>。
 *
 * <p><b>两端视角下的定位（M2-a 第三步 c4 修正）</b>：客户端与服务器
 * 是同一个 DB 的两面，两端各持各的 {@link DBManager} / {@link DBSession}。
 * 本接口持有<b>自己 url 的</b> {@code DBManager}（服务器所控制的仓库），
 * 跑在<b>服务器地址空间</b>。当前阶段「远程就是本地」：{@link DBRemote}
 * 的本地同地址空间实现私有持有本接口。真远程需要传输层，是后续阶段
 * 另外一个 SDK 实现，本阶段不铺开、不在接口上预留痕迹。读物理字节、
 * 组 {@link DBBundle} 是实现的一部分，不是与 SDK 并列的另一套领域 API。
 *
 * <p><b>执行 vs 校验、共享领域知识</b>：{@code DBRemote} 执行具体逻辑（决定
 * want / 组请求 / 分流 / 落地），本接口<b>用于校验</b>：prerequisites 命中、
 * bundle 逐项完整性、fast-forward 准入。两端共用 {@link DBCollabRules}
 * 一套判据与规格——have 摘要、祖先闭包差集、sha 双口径、isFastForward /
 * isReverseFastForward、净变换融并、一份 partition 切组；同一条历史链不会
 * 给出不同判定。
 *
 * <p>本接口不发起 pull / push、不产生外部化挂起、不接收领域决议；职责止于
 * 校验准入 + 本端仓库操作（git receive-pack 在对端仓库里的对应物）。
 * 非快进即拒绝、<b>不引入 force</b>；不新增图内定序、所有权路径或形态序号。
 *
 * <p>S1 起读口为 {@code published}、{@link #plan}、
 * {@link #bundle(DBFetchPlan, DBFetchSpec)} 三个抽象，由 impl 装配层实现：
 * core 不认 codec、不认物理路径。旧 {@code missingFrom} /
 * {@code bundle(Set)} 族一律作 plan 的投影，默认委托，不再是权威入口。
 */
public interface DBServer {

    /** 本接口所持有的、自己 url 的本地仓库原语层；不是对端暴露给客户端的句柄。 */
    DBManager manager();

    /** 装配期绑定的 db 标识（url 只是位置串）。 */
    Keyword dbid();

    /** 发布本侧 {@code DBRefStore} 的 LOCAL 具名身份；impl 读注册表，懒创建时 HEAD 兜底。 */
    Map<DBRefId, DBSnapshotPointer> published();

    // ─────────────────── S1：会话级无状态协商（两个新抽象） ───────────────────

    /**
     * <b>S1：唯一权威协商入口</b>。返回显式 {@link DBFetchPlan}：want /
     * missing（拓扑序）/ boundary（命中 have）/ declared（全量声明视图）/
     * bytesExact 全随 plan 走，<b>不落在实现的可变字段里</b>。impl 按物理
     * 字节从 want 回溯到命中任一 have 即止，不拉旁支。
     *
     * <p>{@code spec} 的 {@code depth} / {@code singleRef} 在 S1 只回显、
     * 不改变协商拓扑；{@code haveTips} 的收窄已在门面层完成。
     */
    DBFetchPlan plan(DBFetchSpec spec, DBSnapshotPointer want, Set<String> haveDigest);

    /**
     * <b>S1：唯一权威组包入口</b>。prerequisites 取
     * {@link DBFetchPlan#getBoundary()}、declaredRefs 取
     * {@link DBFetchPlan#getDeclared()}，节点取
     * {@link DBFetchPlan#getMissing()}；impl 读盘并按 {@code spec} 做载荷
     * 筛选（G2 只取最终态 {@code new}）。同一份 plan 组同一个包，
     * 交错协商不串味。
     */
    DBBundle bundle(DBFetchPlan plan, DBFetchSpec spec);

    // ─────────────────── 旧签名：一律投影到 plan ───────────────────

    /** want/have 差集 = {@code plan(defaults, want, have).getMissing()}。 */
    default Set<DBSnapshotPointer> missingFrom(DBSnapshotPointer want, Set<String> haveDigest) {
        return new java.util.LinkedHashSet<>(
                plan(DBFetchSpec.defaults(), want, haveDigest).getMissing());
    }

    /** S0 按规格签名：S1 起仍只是 plan 的投影。 */
    default Set<DBSnapshotPointer> missingFrom(DBFetchSpec spec, DBSnapshotPointer want,
                                               Set<String> haveDigest) {
        return new java.util.LinkedHashSet<>(
                plan(Objects.requireNonNull(spec, "spec"), want, haveDigest).getMissing());
    }

    /**
     * 旧按 missing 签名：投影出<b>最小 plan</b>（boundary 空、declared 全量、
     * bytesExact 为 0、want 不可知），再交给权威组包入口。不伪造边界。
     */
    default DBBundle bundle(Set<DBSnapshotPointer> missing) {
        DBFetchSpec sp = DBFetchSpec.defaults();
        return bundle(new DBFetchPlan(null, new java.util.ArrayList<>(missing),
                java.util.Collections.<DBSnapshotPointer>emptySet(), published(), sp, 0L), sp);
    }

    /** S0 按规格签名：同样投影最小 plan 后委托权威入口。 */
    default DBBundle bundle(Set<DBSnapshotPointer> missing, DBFetchSpec spec) {
        Objects.requireNonNull(spec, "spec");
        return bundle(new DBFetchPlan(null, new java.util.ArrayList<>(missing),
                java.util.Collections.<DBSnapshotPointer>emptySet(), published(), spec, 0L), spec);
    }

    /**
     * <b>接收校验</b>：prerequisites 命中 → 逐项完整性由 absorb quarantine 承担
     * → 并图 → 快进准入 → ref 更新。全程只用自己本端的 {@code DBManager}。
     *
     * <p>sha 双口径：{@code DBBundle.Node.sha} 是 {@code sha(payload)} 字节级
     * 校验由 absorb quarantine 逐项验；{@code DBCollabRules.haveDigest} 取
     * {@code DBSnapshotPointer.sha} 体系，两者绝不混用。
     */
    default Result<DBAbsorbResult> receive(DBBundle bundle, DBSnapshotPointer want) {
        Objects.requireNonNull(bundle, "bundle");
        Objects.requireNonNull(want, "want");
        try {
            DBHistoryForest before = DBCollabRules.forest(manager(), dbid());
            Set<String> present = new HashSet<>();
            for (DBCommitNode n : before.getNodes()) present.add(DBCollabRules.key(n.pointer()));
            for (DBSnapshotPointer p : bundle.getPrerequisites()) {
                if (!present.contains(DBCollabRules.key(p))) {
                    return Result.failure(new IllegalStateException(
                            "SERVER prerequisites 校验失败: " + DBCollabRules.key(p)));
                }
            }
            Result<DBAbsorbResult> absorbed = manager().absorb(dbid(), bundle);
            if (!absorbed.isSuccess()) return absorbed;
            DBHistoryForest f = DBCollabRules.forest(manager(), dbid());
            if (!DBCollabRules.isFastForward(
                    DBCollabRules.parentMap(f), f.getHead(), want)) {
                return Result.failure(new IllegalStateException(
                        "SERVER 只接受 fast-forward ref 更新，非快进即拒绝，不引入 force"));
            }
            Result<DBHeadResult> moved = manager().head(dbid(), want);
            if (!moved.isSuccess()) return Result.failure(moved.getException());
            return absorbed;
        } catch (RuntimeException e) {
            return Result.failure(e);
        }
    }
}
