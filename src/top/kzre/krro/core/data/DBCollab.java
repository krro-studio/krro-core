package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import clojure.lang.Keyword;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <b>过渡期兼容壳（deprecated）</b>：M2-a 第二步起，合并规则与组合动作已
 * 搬到 {@link DBLocal} / {@code DBRemote} / {@link DBWorkspace}；本类只保留
 * 旧静态 API 形状，把调用转成「装配责任接口 → 调组合门面实例方法」，
 * 让既有测试网分期迁移、零改动通过。
 *
 * <p><b>新代码请用</b> {@link DBWorkspaces#open(String, String)}（用户只给
 * url）或 {@link DBWorkspace#of(DBLocal, DBRemote)}；本壳的
 * {@code POLICY} / {@code REFSPEC} 是进程级全局规格，而新装配里规格是
 * {@link DBLocal} 的实例状态——多实例时不再有全局串扰。
 *
 * @deprecated 静态门面上挂合并规则违反依赖倒置；规则已归责任接口。
 */
@Deprecated
public final class DBCollab {

    private DBCollab() {}

    /** 装配规格：进程/实例级，默认 CLIENT；只影响准入，不改变原语集。 */
    private static final AtomicReference<DBCollabPolicy> POLICY =
            new AtomicReference<>(DBCollabPolicy.CLIENT);

    public static DBCollabPolicy policy() { return POLICY.get(); }

    public static void setPolicy(DBCollabPolicy p) {
        POLICY.set(Objects.requireNonNull(p, "policy"));
    }

    /** refspec：装配规格，默认 identity（同名身份）；只影响协作层取键。 */
    private static final AtomicReference<DBRefSpec> REFSPEC =
            new AtomicReference<>(DBRefSpec.identity());

    public static DBRefSpec refSpec() { return REFSPEC.get(); }

    public static void setRefSpec(DBRefSpec s) {
        REFSPEC.set(Objects.requireNonNull(s, "refSpec"));
    }

    /** 兼容装配：单例 manager + 当前全局规格，装进本地责任接口。 */
    private static DBLocal local() {
        return DBLocal.of(Databases.get(), policy(), refSpec());
    }

    /** 兼容工作区：旧 API 收 DBRemote（客户端 SDK 实现对象），装进组合门面。 */
    private static DBWorkspace workspace(DBRemote remote) {
        return DBWorkspace.of(local(), remote);
    }

    /** deliver / abandon 不产生两端交流，用只本地责任的装配。 */
    private static DBWorkspace localWorkspace() {
        return DBWorkspace.localOnly(local());
    }

    public static Result<DBPlanResult> plan(Keyword dbid, DBRemote remote) {
        Objects.requireNonNull(dbid, "dbid");
        return workspace(remote).plan(dbid);
    }

    public static Result<DBAbsorbResult> fetch(Keyword dbid, DBRemote remote) {
        Objects.requireNonNull(dbid, "dbid");
        return workspace(remote).fetch(dbid);
    }

    public static Result<DBPullResult> pull(Keyword dbid, DBRemote remote) {
        Objects.requireNonNull(dbid, "dbid");
        return workspace(remote).pull(dbid);
    }

    public static Result<DBLandResult> deliver(Keyword dbid, DBSuspendTicket ticket,
                                               DBDecision decision, DBLogMeta meta) {
        return localWorkspace().deliver(dbid, ticket, decision, meta);
    }

    public static Result<DBPullResult> abandon(Keyword dbid, DBSuspendTicket ticket) {
        return localWorkspace().abandon(dbid, ticket);
    }

    /** S2 兼容口：resume 需查对端当前位置，故用完整工作区而非只本地装配。 */
    public static Result<DBLandResult> resume(Keyword dbid, DBResumeToken token,
                                              DBDecision decision, DBLogMeta meta,
                                              DBRemote remote) {
        Objects.requireNonNull(dbid, "dbid");
        return workspace(remote).resume(dbid, token, decision, meta);
    }

    /** S2 兼容口：abort 对称形态。 */
    public static Result<DBPullResult> abandon(Keyword dbid, DBResumeToken token,
                                               DBRemote remote) {
        Objects.requireNonNull(dbid, "dbid");
        return workspace(remote).abandon(dbid, token);
    }

    /** S2-b 兼容口：规格纯本地，不需要两端交流。 */
    public static Result<DBAssemblySpec> specs(Keyword dbid) {
        Objects.requireNonNull(dbid, "dbid");
        return localWorkspace().specs(dbid);
    }

    /** S2-b 兼容口：挂起有效性需查对端当前位置，故用完整工作区。 */
    public static Result<DBResumeStatus> resumeStatus(Keyword dbid,
                                                       DBResumeToken token,
                                                       DBRemote remote) {
        Objects.requireNonNull(dbid, "dbid");
        return workspace(remote).resumeStatus(dbid, token);
    }

    public static Result<DBPushResult> push(Keyword dbid, DBRemote remote,
                                            DBSnapshotPointer lease) {
        Objects.requireNonNull(dbid, "dbid");
        return workspace(remote).push(dbid, lease);
    }

    public static Result<DBPushResult> push(Keyword dbid, DBRemote remote) {
        // S3-a 起三参有两个重载（lease / spec），裸 null 对两者都匹配 ⇒ 必须显式转型，
        // 保持旧路径（lease = null ⇒ push(dbid, DBPushSpec.of(null)) = defaults）。
        return push(dbid, remote, (DBSnapshotPointer) null);
    }

    /** S3-a 兼容口：按规格的投递闭环（dryRun / atomic 归 S3-b 接线）。 */
    public static Result<DBPushResult> push(Keyword dbid, DBRemote remote,
                                            DBPushSpec spec) {
        Objects.requireNonNull(dbid, "dbid");
        return workspace(remote).push(dbid, spec);
    }
}
