package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * <b>已撤销的本地责任接口（过渡期 deprecated 兼容壳）</b>。
 *
 * <p>M2-a 第三步设计定稿：本地操作责任本就由 {@link DBManager} +
 * {@link DBSession} 承担，再包一层是重复建模。判据与规格入口已全部搬到
 * 共享领域层 {@link DBCollabRules}（客户端 SDK 执行、服务器责任接口校验
 * 共用同一套），本接口只剩旧装配入口的签名兼容，方法体一律委托，不复制
 * 一份规则。当前身份取键仍走 `DBRefId.DEFAULT` 经 refspec 映射。
 *
 * <p>准入分派中的 `DBCollabPolicy.SERVER` 规格已在 `DBCollabRules.admits`
 * 里统一；SERVER 不询问用户意图、不发起投递、不接收外部决议。
 * 新代码请用 {@link DBWorkspaces} / {@link DBWorkspace}；本壳在分批实施的
 * 最后一批随 `DBCollab` 委托壳一起清理。
 */
@Deprecated
public interface DBLocal {

    /** 兼容口：本壳曾持有的原语层对象；规则不在它里面。 */
    DBManager manager();

    /** 兼容口：装配规格，默认 CLIENT；只影响准入，不改变原语集。 */
    DBCollabPolicy policy();

    /** 兼容口：refspec，默认 identity（同名身份）；只影响协作层取键。 */
    DBRefSpec refSpec();

    /** 兼容装配：把 manager 与规则装进同一个责任接口对象。 */
    static DBLocal of(DBManager manager, DBCollabPolicy policy, DBRefSpec refSpec) {
        Objects.requireNonNull(manager, "manager");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(refSpec, "refSpec");
        return new Local(manager, policy, refSpec);
    }

    /** 委托共享层：当前身份在对端声明视图里的键。 */
    default DBRefId peerRef() { return DBCollabRules.peerRef(refSpec()); }

    /** 委托共享层：准入规则不在 DBManager，也不在静态门面。 */
    default boolean admits(String action) {
        return DBCollabRules.admits(policy(), action);
    }

    // ─────────────────── L0 判据：一律委托 DBCollabRules ───────────────────

    static String key(DBSnapshotPointer p) { return DBCollabRules.key(p); }

    static Map<String, String> parentMap(DBHistoryForest f) {
        return DBCollabRules.parentMap(f);
    }

    /** 兼容口：拓扑键构造辅助类型已搬到共享层。 */
    final class NodeKey extends DBCollabRules.NodeKey {
        NodeKey(String cp, CommitId commit) { super(cp, commit); }
    }

    static String key(NodeKey k) { return DBCollabRules.key(k); }

    static List<String> ancestors(Map<String, String> pm, DBSnapshotPointer p) {
        return DBCollabRules.ancestors(pm, p);
    }

    static String lcaKey(Map<String, String> pm, DBSnapshotPointer a,
                         DBSnapshotPointer b) {
        return DBCollabRules.lcaKey(pm, a, b);
    }

    static boolean isFastForward(Map<String, String> pm,
                                 DBSnapshotPointer cur, DBSnapshotPointer remote) {
        return DBCollabRules.isFastForward(pm, cur, remote);
    }

    static boolean isReverseFastForward(Map<String, String> pm,
                                        DBSnapshotPointer cur, DBSnapshotPointer remote) {
        return DBCollabRules.isReverseFastForward(pm, cur, remote);
    }

    static DBSnapshotPointer pointerOf(DBHistoryForest f, String k) {
        return DBCollabRules.pointerOf(f, k);
    }

    static Set<String> haveDigest(DBHistoryForest f) {
        return DBCollabRules.haveDigest(f);
    }

    // ─────────────────── 门面取既有能力的窄封装 ───────────────────

    default DBHistoryForest forest(Keyword dbid) {
        return DBCollabRules.forest(manager(), dbid);
    }

    default DBSpec specOf(Keyword dbid) {
        return DBCollabRules.specOf(manager(), dbid);
    }

    default DataItem headTree(Keyword dbid) {
        return DBCollabRules.headTree(manager(), dbid);
    }

    default DataItem treeAt(Keyword dbid, DBSnapshotPointer ref,
                            DBSnapshotPointer target, DataItem refTree) {
        return DBCollabRules.treeAt(manager(), dbid, ref, target, refTree);
    }

    static Set<Keyword> groupsOf(DBSemanticPartition part, List<Oplog> ops) {
        return DBCollabRules.groupsOf(part, ops);
    }

    static Set<List<Object>> clashingPaths(DBSemanticPartition part,
                                           List<Oplog> a, List<Oplog> b,
                                           Set<Keyword> clash) {
        return DBCollabRules.clashingPaths(part, a, b, clash);
    }

    static List<String> notices(String s) { return DBCollabRules.notices(s); }

    /** 不可变装配实现；规则全在共享层，本类不复制一份。 */
    final class Local implements DBLocal {
        private final DBManager manager;
        private final DBCollabPolicy policy;
        private final DBRefSpec refSpec;

        Local(DBManager manager, DBCollabPolicy policy, DBRefSpec refSpec) {
            this.manager = manager;
            this.policy = policy;
            this.refSpec = refSpec;
        }

        public DBManager manager() { return manager; }
        public DBCollabPolicy policy() { return policy; }
        public DBRefSpec refSpec() { return refSpec; }
    }
}
