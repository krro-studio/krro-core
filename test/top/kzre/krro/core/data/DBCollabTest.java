package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import clojure.lang.Keyword;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>协作门面组合层的 Java 契约测试</b>：只验 DBCollab 的编排形状与
 * 只读/写动作的边界，不重复测 impl 侧 absorb / land 的磁盘语义（那是
 * VfsDBManagerTest 的事）。
 *
 * <p>沿用 DBTestSupport 的一次性装配：FakeDBManager + Java 求值内核 Var，
 * 使 Databases.createDatabaseDiff 在 deliver / pull 细判里可用。
 */
@Execution(ExecutionMode.SAME_THREAD)
public class DBCollabTest {

    private static final Keyword ID = DBTestSupport.dbid("collab");

    @BeforeAll
    public static void install() { DBTestSupport.install(); }

    /** 只记调用次数的客户端 SDK 实现桩；不碰本地权威态。 */
    private static final class StubRemote implements DBRemote {
        final DBSnapshotPointer want;
        final DBRefId peerId;
        int refsCalls, negotiateCalls, fetchCalls, uploadCalls;
        DBSnapshotPointer lastWant, uploadedWant;
        DBBundle lastUploaded;

        StubRemote(DBSnapshotPointer want) { this(want, DBRefId.DEFAULT); }

        StubRemote(DBSnapshotPointer want, DBRefId peerId) {
            this.want = want;
            this.peerId = peerId;
        }

        public Map<DBRefId, DBSnapshotPointer> refs() {
            refsCalls++;
            return Collections.singletonMap(peerId, want);
        }

        public Set<DBSnapshotPointer> negotiate(DBSnapshotPointer want, Set<String> haveDigest) {
            negotiateCalls++;
            lastWant = want;
            return new LinkedHashSet<>();
        }

        /** S1：会话级协商，身份由 spec 解析（门面已把 refspec 映射固化进来）。 */
        public DBFetchPlan negotiatePlan(DBFetchSpec spec, Set<String> haveDigest) {
            negotiateCalls++;
            DBRefId rid = spec.getWant() == null ? DBRefId.DEFAULT : spec.getWant();
            lastWant = Collections.singletonMap(peerId, this.want).get(rid);
            return new DBFetchPlan(this.want,
                    Collections.<DBSnapshotPointer>emptyList(),
                    Collections.<DBSnapshotPointer>emptySet(),
                    Collections.singletonMap(peerId, this.want), spec, 0L);
        }

        public DBBundle fetch(Set<DBSnapshotPointer> missing) {
            fetchCalls++;
            return new DBBundle(new LinkedHashSet<DBSnapshotPointer>(),
                    Collections.<DBBundle.Node>emptyList(),
                    Collections.<DBBundle.Blob>emptyList(),
                    Collections.singletonMap(peerId, want));
        }

        /** S3-a：只记调用与实参，不碰本地权威态；空 absorb 结果供载荷结构化。 */
        public Result<DBAbsorbResult> upload(DBBundle bundle, DBSnapshotPointer want) {
            uploadCalls++;
            lastUploaded = bundle;
            uploadedWant = want;
            return Result.success(new DBAbsorbResult(0L, 0L,
                    Collections.<DBRefId, DBSnapshotPointer>emptyMap(), null));
        }

        /** S3-a：core 桩按 plan 的精确 boundary / declared 组拓扑骨架，不读字节。 */
        public DBBundle bundleForUpload(DBFetchPlan plan, DBFetchSpec spec) {
            return new DBBundle(new LinkedHashSet<>(plan.getBoundary()),
                    Collections.<DBBundle.Node>emptyList(),
                    Collections.<DBBundle.Blob>emptyList(), plan.getDeclared());
        }
    }

    private static DBSnapshotPointer head() {
        return Databases.get().state(ID).getValue().get().getHead();
    }

    /** 当前身份的默认位置，供构造"快进"与"非快进"两种声明视图。 */
    private static DBSnapshotPointer current() { return head(); }

    @Test
    public void planIsDryRunAndGivesTopologyVerdict() {
        StubRemote remote = new StubRemote(current());
        Result<DBPlanResult> r = DBCollab.plan(ID, remote);
        assertTrue(r.isSuccess());
        DBPlanResult p = r.getValue().get();
        assertEquals(DBFlowVerdict.FAST_FORWARD, p.getVerdict());
        assertTrue(p.getClashingPaths().isEmpty(), "plan 看不到对象内容，不给冲突路径");
        assertEquals(remote.want, p.getWant());
        assertNotNull(p.getHaveDigest());
        assertEquals(1, remote.refsCalls);
        assertEquals(1, remote.negotiateCalls,
                "S0 起 dry-run 协商前置得预览，但只协商、不落盘");
        assertEquals(0, remote.fetchCalls, "dry-run 不下载对象");
        assertTrue(p.getPreview().getBoundaryKeys().isEmpty(),
                "S1：boundaryKeys 由会话 plan 精确给出（此桩边界为空）");
        assertEquals(current(), p.getWant(), "零状态变更：HEAD 未动");
    }

    @Test
    public void fetchAbsorbsBundleWithoutMovingHead() {
        DBSnapshotPointer before = current();
        StubRemote remote = new StubRemote(before);
        Result<DBAbsorbResult> r = DBCollab.fetch(ID, remote);
        assertTrue(r.isSuccess());
        DBAbsorbResult a = r.getValue().get();
        assertEquals(0, a.getAbsorbedCount(), "空 bundle 无节点并入");
        assertTrue(a.getDeclaredRefs().containsKey(DBRefId.DEFAULT));
        assertEquals(1, remote.negotiateCalls, "走 want/have 祖先闭包差集");
        assertEquals(1, remote.fetchCalls);
        assertEquals(before, current(), "信息到达不动 Ref");
    }

    @Test
    public void pullFastForwardMovesHeadOnly() {
        DBSnapshotPointer want = current();
        StubRemote remote = new StubRemote(want);
        Result<DBPullResult> r = DBCollab.pull(ID, remote);
        assertTrue(r.isSuccess());
        DBPullResult p = r.getValue().get();
        assertEquals(DBFlowVerdict.FAST_FORWARD, p.getVerdict());
        assertNull(p.getTicket(), "快进不挂起");
        assertNull(p.getLandResult(), "快进不产新 COMMIT");
        assertTrue(p.getNotices().get(0).contains("进度前进"));
        assertEquals(want, current());
    }

    @Test
    public void pushRejectsNonFastForwardAndLeaseDrift() {
        DBSnapshotPointer other = DBSnapshotPointer.reliable(
                new CheckpointId(0L), new CommitId(9L), "other-sha");
        StubRemote remote = new StubRemote(other);
        DBPushResult rejected = DBCollab.push(ID, remote).getValue().get();
        assertEquals(DBFlowVerdict.REJECTED, rejected.getOutcome());
        assertEquals("NON_FAST_FORWARD", rejected.getReason());
        assertEquals(other, rejected.getRemote());

        DBPushResult stale = DBCollab.push(ID, remote, current()).getValue().get();
        assertEquals(DBFlowVerdict.REJECTED, stale.getOutcome());
        assertEquals("LEASE_STALE", stale.getReason(), "远程已漂移即拒绝，不覆盖他人工作");
    }

    @Test
    public void deliverComputesDiffFromTicketAndLandsOnRemote() {
        DBSnapshotPointer remote = current();
        DataItem remoteTree = DBTestSupport.emptyMap();
        DataItem localTree = DBTestSupport.emptyMap();
        // 决议状态与远程状态相同 ⇒ diff 为空，演练「二选一」的退化形状
        DBDecision decision = new DBDecision(remoteTree);
        DBSuspendTicket ticket = new DBSuspendTicket(
                Collections.<List<Object>>emptySet(), localTree, remoteTree,
                remote, remote, remote);
        Result<DBLandResult> r = DBCollab.deliver(ID, ticket, decision, DBLogMeta.empty());
        assertTrue(r.isSuccess(), "领域层交回整棵值树，DB 自己求差并 land");
        assertEquals(remote, r.getValue().get().getParent(),
                "新提交必须挂在远程链上，push 快进才成立");
    }

    /** E 段一体两面：policy 只改准入，不产生第二套实现、不改变原语集。 */
    @Test
    public void serverPolicyRejectsDomainActionsAndIsRestorable() {
        DBCollab.setPolicy(DBCollabPolicy.SERVER);
        try {
            DBSnapshotPointer remote = current();
            DBSuspendTicket ticket = new DBSuspendTicket(
                    Collections.<List<Object>>emptySet(),
                    DBTestSupport.emptyMap(), DBTestSupport.emptyMap(),
                    remote, remote, remote);
            assertFalse(DBCollab.deliver(ID, ticket,
                    new DBDecision(DBTestSupport.emptyMap()), DBLogMeta.empty()).isSuccess(),
                    "SERVER 无领域层，禁用 deliver");
            assertFalse(DBCollab.abandon(ID, ticket).isSuccess(),
                    "SERVER 禁用 abandon");
            assertFalse(DBCollab.push(ID, new StubRemote(remote)).isSuccess(),
                    "SERVER 只接收、不发起投递");
            assertEquals(DBCollabPolicy.SERVER, DBCollab.policy());
        } finally {
            DBCollab.setPolicy(DBCollabPolicy.CLIENT);
        }
        assertEquals(DBCollabPolicy.CLIENT, DBCollab.policy(),
                "装配规格可复原：对称层无 isServer 分支");
    }

    @Test
    public void abandonMovesHeadAndNotifiesLoss() {
        DBSnapshotPointer remote = DBSnapshotPointer.reliable(
                new CheckpointId(0L), new CommitId(7L), "remote-sha");
        DBSuspendTicket ticket = new DBSuspendTicket(
                Collections.<List<Object>>emptySet(),
                DBTestSupport.emptyMap(), DBTestSupport.emptyMap(),
                remote, remote, remote);
        Result<DBPullResult> r = DBCollab.abandon(ID, ticket);
        assertTrue(r.isSuccess());
        DBPullResult p = r.getValue().get();
        assertEquals(DBFlowVerdict.ABANDONED, p.getVerdict());
        assertTrue(p.getNotices().get(0).startsWith("error:"), "丢弃用户资产必须通知");
        assertNull(p.getLandResult(), "退化为纯指针移动，不产新提交");
        assertEquals(remote, current());
    }

    /** M1-b：refspec 默认 identity，可配置映射只改协作层取键、不改接口形状。 */
    @Test
    public void refSpecRoutesFetchToMappedPeerKey() {
        DBSnapshotPointer want = current();
        DBRefId remote = DBRefId.of("release");
        StubRemote sdk = new StubRemote(want, remote);
        Map<DBRefId, DBRefId> m = new HashMap<>();
        m.put(DBRefId.DEFAULT, remote);
        assertTrue(DBCollab.refSpec().isIdentity(), "默认同名身份 ↔ 对端同名身份");
        DBCollab.setRefSpec(new DBRefSpec(m));
        try {
            Result<DBAbsorbResult> r = DBCollab.fetch(ID, sdk);
            assertTrue(r.isSuccess(), "映射后取到对端声明: " + r.getException());
            assertEquals(want, sdk.lastWant, "want 经 peerRef() 取到，不是 null");
            assertTrue(r.getValue().get().getDeclaredRefs().containsKey(remote));
            assertFalse(r.getValue().get().getDeclaredRefs().containsKey(DBRefId.DEFAULT));
            assertEquals(0, sdk.refsCalls,
                    "S1：身份解析归 SDK 的 negotiatePlan，门面不二次读声明视图");
            assertEquals(1, sdk.negotiateCalls);
            assertEquals(want, current(), "信息到达仍不动 Ref");
        } finally {
            DBCollab.setRefSpec(DBRefSpec.identity());
        }
        assertTrue(DBCollab.refSpec().isIdentity(), "装配规格可复原");
    }

    /** M1-b：refspec 与 policy 同为进程级装配规格，互不干扰。 */
    @Test
    public void refSpecAndPolicyAreIndependentAssemblySpecs() {
        DBRefSpec before = DBCollab.refSpec();
        DBCollab.setPolicy(DBCollabPolicy.SERVER);
        DBCollab.setRefSpec(new DBRefSpec(Collections.singletonMap(
                DBRefId.DEFAULT, DBRefId.of("release"))));
        try {
            assertEquals(DBRefId.of("release"), DBCollab.refSpec().peerOf(DBRefId.DEFAULT));
            assertEquals(DBCollabPolicy.SERVER, DBCollab.policy());
        } finally {
            DBCollab.setRefSpec(before);
            DBCollab.setPolicy(DBCollabPolicy.CLIENT);
        }
        assertEquals(DBCollabPolicy.CLIENT, DBCollab.policy());
        assertTrue(DBCollab.refSpec().isIdentity());
    }

    // ═══════════════════ S1-b：结果载荷与诊断 ═══════════════════

    /** 三载荷摘要与旧构造器委托空值并存，不伪造能力。 */
    @Test
    public void absorbResultCarriesStructuredSummaryWithLegacyDelegation() {
        DBSnapshotPointer cp = DBSnapshotPointer.memoryCheckpoint(new CheckpointId(0));
        DBSnapshotPointer c1 = DBSnapshotPointer.memory(new CheckpointId(0), new CommitId(1));
        List<DBSnapshotPointer> positions = Arrays.asList(cp, c1);
        Set<DBSnapshotPointer> boundary = new LinkedHashSet<>(Collections.singletonList(c1));
        DBAbsorbResult full = new DBAbsorbResult(2L, 1L,
                Collections.singletonMap(DBRefId.DEFAULT, c1), null,
                positions, 128L, boundary, 3L);
        assertEquals(2L, full.getAbsorbedCount());
        assertEquals(1L, full.getSkippedExisting());
        assertEquals(positions, full.getPositions(), "真正并入的位置，不含幂等跳过");
        assertEquals(128L, full.getBytes(), "实际写入字节，不是上界估计");
        assertEquals(3L, full.getSkippedBlobs());
        assertEquals(Collections.singleton(DBCollabRules.key(c1)), full.getBoundaryKeys(),
                "边界键与 DBFetchPreview 同口径");
        DBAbsorbResult legacy = new DBAbsorbResult(0L, 0L,
                Collections.<DBRefId, DBSnapshotPointer>emptyMap(), null);
        assertTrue(legacy.getPositions().isEmpty());
        assertEquals(0L, legacy.getBytes());
        assertTrue(legacy.getBoundaryKeys().isEmpty());
        assertEquals(0L, legacy.getSkippedBlobs());
    }

    /** pull 三出口共用一份摘要形状；旧 4 参构造器委托 null。 */
    @Test
    public void pullResultCarriesFetchSummaryAndHeadRange() {
        DBSnapshotPointer a = DBSnapshotPointer.memoryCheckpoint(new CheckpointId(0));
        DBSnapshotPointer b = DBSnapshotPointer.memory(new CheckpointId(0), new CommitId(2));
        DBAbsorbResult sum = new DBAbsorbResult(1L, 0L,
                Collections.<DBRefId, DBSnapshotPointer>emptyMap(), null);
        DBPullResult full = new DBPullResult(DBFlowVerdict.FAST_FORWARD, null, null,
                DBCollabRules.notices("进度前进"), sum, a, b);
        assertEquals(sum, full.getFetchSummary());
        assertEquals(a, full.getHeadFrom());
        assertEquals(b, full.getHeadTo());
        assertEquals(1, full.getNotices().size(), "结构化补充不删 notices");
        DBPullResult legacy = new DBPullResult(DBFlowVerdict.ABANDONED, null, null,
                DBCollabRules.notices("error: 已放弃本地进度"));
        assertNull(legacy.getFetchSummary());
        assertNull(legacy.getHeadFrom());
        assertNull(legacy.getHeadTo());
    }

    /** netByGroup 与 DBMergeConflictException 同一份 partition + groupsOf 口径。 */
    @Test
    public void groupedNetSharesPartitionWithConflictException() {
        Keyword mesh = Keyword.intern("mesh"), rig = Keyword.intern("rig");
        DBSemanticPartition part = new DBSemanticPartition(Arrays.asList(
                new DBSemanticBlock(mesh, Collections.<List<Object>>singleton(
                        Collections.<Object>singletonList("mesh"))),
                new DBSemanticBlock(rig, Collections.<List<Object>>singleton(
                        Collections.<Object>singletonList("rig")))));
        List<Object> pMesh = Collections.<Object>singletonList("mesh");
        List<Object> pRig = Collections.<Object>singletonList("rig");
        Oplog a1 = Oplog.replace(pMesh, DataItem.scalar("old"), DataItem.scalar("a"));
        Oplog a2 = Oplog.replace(pRig, DataItem.scalar("old"), DataItem.scalar("a2"));
        Oplog b1 = Oplog.replace(pMesh, DataItem.scalar("old"), DataItem.scalar("b"));
        List<Oplog> netA = Arrays.asList(a1, a2), netB = Collections.singletonList(b1);
        Set<Keyword> clash = new LinkedHashSet<>(Collections.singletonList(mesh));
        // 位置只作异常 / 票据的上下文实参，不参与分组判定；本用例独立定义
        DBSnapshotPointer a = DBSnapshotPointer.memoryCheckpoint(new CheckpointId(0));
        DBSnapshotPointer b = DBSnapshotPointer.memory(new CheckpointId(0), new CommitId(2));

        DBGroupedNet g = DBCollabRules.groupedNet(part, netA, netB, clash);
        assertEquals(clash, g.getClashingGroups());
        assertEquals(netA, g.getNetA(), "完整净变换，与异常 netA 同口径");
        assertEquals(netB, g.getNetB(), "完整净变换，与异常 netB 同口径");
        assertEquals(clash, g.getByGroupA().keySet(), "只切相交组");
        assertEquals(clash, g.getByGroupB().keySet());
        assertEquals(Collections.singletonList(a1), g.getByGroupA().get(mesh));
        assertEquals(Collections.singletonList(b1), g.getByGroupB().get(mesh));
        assertFalse(g.getByGroupA().containsKey(rig), "非相交组不进票据");

        DBMergeConflictException ex = new DBMergeConflictException(clash, netA, netB,
                a, b, a);
        assertEquals(ex.getClashingGroups(), g.getClashingGroups());
        assertEquals(ex.getNetA(), g.getNetA());
        assertEquals(ex.getNetB(), g.getNetB());
        DBSuspendTicket ticket = new DBSuspendTicket(
                DBCollabRules.clashingPaths(part, netA, netB, clash),
                DataItem.scalar("local"), DataItem.scalar("remote"), a, b, b, g);
        assertEquals(g, ticket.getNetByGroup(), "领域层不再自己算一遍 groupsOf");
        assertNull(new DBSuspendTicket(Collections.<List<Object>>emptySet(),
                null, null, a, b, b).getNetByGroup(), "旧构造器委托 null");
    }

    /** bytesExact 精确值透传；missing 是纯拓扑诊断、不伪造 blob 级能力。 */
    @Test
    public void previewCarriesExactBytesAndMissingViewIsPureTopology() {
        DBFetchPreview full = new DBFetchPreview(
                Collections.<String>emptyList(), Collections.<String>emptySet(),
                2, 1, 3L << 20, false, 2,
                Collections.<DBRefId, DBSnapshotPointer>emptyMap(), 321L);
        assertEquals(321L, full.getBytesExact(), "来自 DBFetchPlan.getBytesExact()");
        assertTrue(full.getBytesUpper() >= 0L, "上界估计不删，口径不同");
        assertEquals(0L, new DBFetchPreview(null, null, 0, 0, 0L, false, null, null)
                .getBytesExact(), "旧 8 参委托 0");
        assertEquals(0L, DBFetchPreview.empty().getBytesExact());

        CheckpointId cp = new CheckpointId(0);
        CommitId c1 = new CommitId(1);
        DBSnapshotPointer head = DBSnapshotPointer.memory(cp, c1);
        DBHistoryForest f = new DBHistoryForest(Collections.singletonList(cp),
                Collections.singletonList(new DBCommitNode(cp, c1, null, "sha-1")), head);
        Map<DBRefId, DBSnapshotPointer> declared = new LinkedHashMap<>();
        declared.put(DBRefId.DEFAULT, DBSnapshotPointer.memory(cp, new CommitId(9)));
        DBMissingView v = DBCollabRules.missingView(f, declared);
        assertTrue(v.getDanglingParents().isEmpty(), "parent = null 落在基线，不悬空");
        assertEquals(new LinkedHashSet<>(Arrays.asList("0/1", "0/#")), v.getHeadReachable());
        assertEquals(Collections.singleton("0/9"), v.getDeclaredGaps(),
                "声明视图指向本地拓扑不存在的位置");
        assertNotNull(new DBMissingView(null, null, null).getHeadReachable());
    }

    // ═══════════════════ S2-a：纯拓扑键重入 ═══════════════════

    /** 令牌只装拓扑键、可文本往返，不含值树；旧构造器委托 null。 */
    @Test
    public void resumeTokenCarriesOnlyTopologyAndRoundTrips() {
        CheckpointId cp = new CheckpointId(0);
        DBSnapshotPointer lca = DBSnapshotPointer.memory(cp, new CommitId(1));
        DBSnapshotPointer remote = DBSnapshotPointer.reliable(
                cp, new CommitId(3), "abc123");
        DBSnapshotPointer head = DBSnapshotPointer.memory(cp, new CommitId(2));
        Set<Keyword> groups = new LinkedHashSet<>(
                Arrays.asList(Keyword.intern("mesh"), Keyword.intern("rig")));
        DBResumeToken token = new DBResumeToken(lca, remote, remote, head, groups,
                DBCollabPolicy.CLIENT, DBRefSpec.identity(), DBFetchSpec.defaults());

        String line = token.toLine();
        assertEquals(token, DBResumeToken.fromLine(line), "纯拓扑键文本往返");
        assertFalse(line.contains("DataItem"), "不物化值树");
        assertTrue(line.contains("abc123") && line.contains("0/3"), "拓扑键 + sha 可逆");
        assertEquals(groups, DBResumeToken.fromLine(line).getClashingGroups());
        assertEquals(DBCollabPolicy.CLIENT, DBResumeToken.fromLine(line).getPolicy());
        assertEquals(DBFetchSpec.defaults().getFilter(),
                DBResumeToken.fromLine(line).getDefaultFetchSpec().getFilter());
        assertNotNull(token.toString(), "诊断串不抛异常");

        // 自定义 refspec / 非默认规格只作会话内令牌，明确拒绝文本往返
        Map<DBRefId, DBRefId> mapping = new LinkedHashMap<>();
        mapping.put(DBRefId.DEFAULT, DBRefId.of("upstream"));
        DBResumeToken custom = new DBResumeToken(lca, remote, remote, head, groups,
                DBCollabPolicy.CLIENT, new DBRefSpec(mapping), DBFetchSpec.defaults());
        try {
            custom.toLine();
            org.junit.jupiter.api.Assertions.fail("自定义 refspec 不应可往返");
        } catch (IllegalStateException expected) { /* 明确拒绝，不伪造映射 */ }
        DBResumeToken customSpec = new DBResumeToken(lca, remote, remote, head, groups,
                DBCollabPolicy.CLIENT, DBRefSpec.identity(), DBFetchSpec.of(DBRefId.of("upstream")));
        try {
            customSpec.toLine();
            org.junit.jupiter.api.Assertions.fail("非默认规格不应可往返");
        } catch (IllegalStateException expected) { /* 明确拒绝 */ }

        // 票据旧 6/7 参委托 null；8 参才带令牌
        assertNull(new DBSuspendTicket(null, null, null, lca, remote, remote)
                .getResumeToken());
        assertNull(new DBSuspendTicket(null, null, null, lca, remote, remote, null)
                .getResumeToken());
        assertEquals(token, new DBSuspendTicket(null, null, null, lca, remote, remote,
                null, token).getResumeToken());
    }

    /** 四类拒绝都在写原语之前；合法重入零原因。 */
    @Test
    public void resumeValidRejectsFourClassesBeforeAnyWrite() {
        CheckpointId cp = new CheckpointId(0);
        DBSnapshotPointer lca = DBSnapshotPointer.memory(cp, new CommitId(1));
        DBSnapshotPointer remote = DBSnapshotPointer.memory(cp, new CommitId(3));
        DBSnapshotPointer head = DBSnapshotPointer.memory(cp, new CommitId(2));
        Set<Keyword> groups = Collections.singleton(Keyword.intern("mesh"));
        DBResumeToken token = new DBResumeToken(lca, remote, remote, head, groups,
                DBCollabPolicy.CLIENT, DBRefSpec.identity(), DBFetchSpec.defaults());
        DBHistoryForest f = new DBHistoryForest(Collections.singletonList(cp),
                Arrays.asList(new DBCommitNode(cp, new CommitId(1), null, "sha-1"),
                        new DBCommitNode(cp, new CommitId(2), new CommitId(1), "sha-2"),
                        new DBCommitNode(cp, new CommitId(3), new CommitId(2), "sha-3")),
                head);

        assertTrue(DBCollabRules.resumeValid(token, f, remote, null).isEmpty(), "合法重入");
        assertTrue(DBCollabRules.resumeValid(token, f, remote, groups).isEmpty());
        assertEquals(Collections.singletonList("LEASE_STALE"),
                DBCollabRules.resumeValid(token, f,
                        DBSnapshotPointer.memory(cp, new CommitId(4)), null),
                "TOCTOU 远程漂移");
        assertEquals(Collections.singletonList("HEAD_MOVED"),
                DBCollabRules.resumeValid(token, new DBHistoryForest(
                        Collections.singletonList(cp), f.getNodes(), remote), remote, null));
        assertEquals(Collections.singletonList("GROUPS_CHANGED"),
                DBCollabRules.resumeValid(token, f, remote,
                        Collections.singleton(Keyword.intern("rig"))));

        DBResumeToken missing = new DBResumeToken(
                DBSnapshotPointer.memory(cp, new CommitId(9)), remote, remote, head,
                groups, DBCollabPolicy.CLIENT, DBRefSpec.identity(), DBFetchSpec.defaults());
        assertEquals(Collections.singletonList("MISSING_NODE:0/9"),
                DBCollabRules.resumeValid(missing, f, remote, null));
    }

    // ═══════════════════ S2-b：规格可查 / 挂起有效性纯读 ═══════════════════

    /** specs 是实例级只读快照：可查不可调，准入表随装配规格变化但不改原语集。 */
    @Test
    public void assemblySpecIsInstanceLevelReadOnly() {
        DBAssemblySpec s = DBCollab.specs(ID).getValue().get();
        assertEquals(DBCollabPolicy.CLIENT, s.getPolicy());
        assertTrue(s.getRefSpec().isIdentity());
        assertEquals(DBFetchSpec.defaults().getFilter(), s.getDefaultFetchSpec().getFilter());
        assertEquals(6, s.getAdmits().size(), "六个组合动作的准入快照");
        assertTrue(s.getAdmits().get("suspend"));
        assertTrue(s.getAdmits().get("deliver"));
        assertTrue(s.getAdmits().get("abandon"));
        assertTrue(s.getAdmits().get("push"));
        assertTrue(s.getAdmits().get("fetch") && s.getAdmits().get("pull"));

        // 纯读：多次调用不改任何东西
        assertEquals(s.getPolicy(), DBCollab.specs(ID).getValue().get().getPolicy());
        assertEquals(head(), head());
        assertFalse(s.getAdmits().containsKey("resume"), "准入表不伪造阶段动作条目");

        DBCollab.setPolicy(DBCollabPolicy.SERVER);
        try {
            DBAssemblySpec server = DBCollab.specs(ID).getValue().get();
            assertEquals(DBCollabPolicy.SERVER, server.getPolicy());
            assertFalse(server.getAdmits().get("suspend"), "bare 不产生外部挂起");
            assertFalse(server.getAdmits().get("push"), "bare 不发起投递");
            assertTrue(server.getAdmits().get("fetch"), "只接收 fast-forward");
        } finally {
            DBCollab.setPolicy(DBCollabPolicy.CLIENT);
        }
    }

    /** resumeStatus 纯拓扑读：合法 / lease 漂移 / 缺节点，零写、不扩八值。 */
    @Test
    public void resumeStatusIsPureTopologyRead() {
        DBSnapshotPointer h = head();
        // 共享夹具的 HEAD 可能由前序 abandon 用例置成「本地拓扑不存在的悬空位置」
        // （FakeDBManager.head 只改 s.head，不加 CommitRec）。令牌的 lca/remote
        // 必须取本地树林里真实存在的基线 CHECKPOINT，否则 resumeValid 会正确报
        // MISSING_NODE 而合法窗口不成立——是测试前提错，不是判据错。
        DBHistoryForest f = DBCollabRules.forest(Databases.get(), ID);
        DBSnapshotPointer base = DBSnapshotPointer.memoryCheckpoint(
                f.getCheckpoints().get(0));
        DBResumeToken token = new DBResumeToken(base, base, base, h,
                Collections.singleton(Keyword.intern("mesh")),
                DBCollabPolicy.CLIENT, DBRefSpec.identity(), DBFetchSpec.defaults());

        DBResumeStatus ok = DBCollab.resumeStatus(ID, token, new StubRemote(base))
                .getValue().get();
        assertTrue(ok.isValid());
        assertTrue(ok.getReasons().isEmpty());
        assertEquals(base, ok.getRemoteNow());
        assertTrue(ok.getMissingKeys().isEmpty());
        assertEquals(h, head(), "纯读不动 Ref");

        DBSnapshotPointer other = DBSnapshotPointer.memory(
                new CheckpointId(0), new CommitId(9));
        DBResumeStatus drift = DBCollab.resumeStatus(ID, token, new StubRemote(other))
                .getValue().get();
        assertFalse(drift.isValid());
        assertEquals(Collections.singletonList("LEASE_STALE"), drift.getReasons());
        assertEquals(other, drift.getRemoteNow());
        assertEquals(h, head(), "TOCTOU 诊断不改本地状态");

        // 缺节点：令牌涉及的远程节点本地拓扑不存在 ⇒ MISSING_NODE 同源进 missingKeys
        DBSnapshotPointer far = DBSnapshotPointer.memory(
                new CheckpointId(0), new CommitId(9));
        DBResumeToken missing = new DBResumeToken(far, far, far, h,
                Collections.<Keyword>emptySet(), DBCollabPolicy.CLIENT,
                DBRefSpec.identity(), DBFetchSpec.defaults());
        DBResumeStatus ms = DBCollab.resumeStatus(ID, missing, new StubRemote(far))
                .getValue().get();
        assertFalse(ms.isValid());
        assertEquals(Collections.singleton("0/9"), ms.getMissingKeys());
        assertTrue(ms.getReasons().contains("MISSING_NODE:0/9"));
    }

    // ═══════════════════ S3-a：投递闭环 ═══════════════════

    /** push 不再只出判据：组包 → upload → 结构化结果；拒绝路径零 upload。 */
    @Test
    public void pushClosesTheLoopThroughUploadAndRejectsWithoutUpload() {
        DBSnapshotPointer h = head();
        StubRemote remote = new StubRemote(h);
        DBPushResult pushed = DBCollab.push(ID, remote).getValue().get();
        assertEquals(DBFlowVerdict.PUSHED, pushed.getOutcome());
        assertEquals(1, remote.uploadCalls, "闭环：真的把包交给了对端");
        assertEquals(h, remote.uploadedWant, "want = 本地 HEAD");
        assertNotNull(remote.lastUploaded);
        assertEquals(h, pushed.getRemote());
        assertEquals(h, pushed.getRefFrom());
        assertEquals(h, pushed.getRefTo(), "refTo = 本地 HEAD");
        assertEquals(0L, pushed.getDeliveredNodes(), "空包桩不伪造已投递节点数");
        assertEquals(0L, pushed.getBytes());

        // 旧按规格兼容口、旧构造器委托
        DBPushResult viaSpec = DBCollab.push(ID, remote, DBPushSpec.defaults())
                .getValue().get();
        assertEquals(DBFlowVerdict.PUSHED, viaSpec.getOutcome());
        assertEquals(2, remote.uploadCalls);
        DBPushResult legacy = new DBPushResult(DBFlowVerdict.REJECTED, "LEASE_STALE", h);
        assertEquals("LEASE_STALE", legacy.getReason(), "旧 3 参构造器仍可用");
        assertEquals(0L, legacy.getDeliveredNodes());
        assertNull(legacy.getRefFrom());
        assertNull(legacy.getRefTo(), "新字段委托空值");

        // 非快进 / lease 漂移两处拒绝都不得触发 upload
        DBSnapshotPointer other = DBSnapshotPointer.reliable(
                new CheckpointId(0L), new CommitId(9L), "other-sha");
        StubRemote drift = new StubRemote(other);
        DBPushResult rejected = DBCollab.push(ID, drift, DBPushSpec.of(h))
                .getValue().get();
        assertEquals(DBFlowVerdict.REJECTED, rejected.getOutcome());
        assertEquals("LEASE_STALE", rejected.getReason());
        assertEquals(0, drift.uploadCalls, "判据拒绝零投递");
        assertNull(rejected.getRefTo(), "拒绝路径不伪造结构化结果");

        StubRemote nff = new StubRemote(other);
        DBPushResult nonFf = DBCollab.push(ID, nff).getValue().get();
        assertEquals(DBFlowVerdict.REJECTED, nonFf.getOutcome());
        assertEquals("NON_FAST_FORWARD", nonFf.getReason());
        assertEquals(0, nff.uploadCalls);
    }

    /** bundleForUpload 判据：以 remotePos 为边界回溯，不拉边界之前的节点。 */
    @Test
    public void uploadPlanUsesRefsAsBoundary() {
        // 自洽小树林，不依赖共享夹具的悬空 HEAD：0/# → 0/1 → 0/2
        CheckpointId cp = new CheckpointId(0L);
        DBSnapshotPointer p1 = DBSnapshotPointer.memory(cp, new CommitId(1L));
        DBSnapshotPointer want = DBSnapshotPointer.memory(cp, new CommitId(2L));
        DBHistoryForest f = new DBHistoryForest(
                Collections.singletonList(cp),
                Arrays.asList(
                        new DBCommitNode(cp, new CommitId(1L), null, "sha1"),
                        new DBCommitNode(cp, new CommitId(2L), new CommitId(1L), "sha2")),
                want);
        Map<DBRefId, DBSnapshotPointer> declared =
                Collections.singletonMap(DBRefId.DEFAULT, p1);
        DBFetchPlan plan = DBCollabRules.bundleForUpload(f, want, p1,
                declared, DBFetchSpec.defaults());
        assertEquals(want, plan.getWant());
        assertEquals(Collections.singleton(p1), plan.getBoundary());
        // pointerOf 命中树林节点时按契约返回带可靠 sha 的指针（不是 memory
        // 指针），故按拓扑键比较；sha 口径在这里显式验一次，避免按对象相等误判。
        List<String> missingKeys = new ArrayList<>();
        for (DBSnapshotPointer p : plan.getMissing()) missingKeys.add(DBCollabRules.key(p));
        assertEquals(Collections.singletonList(DBCollabRules.key(want)), missingKeys,
                "只取边界之后的节点，拓扑序");
        assertEquals("sha2", plan.getMissing().get(0).getSha(),
                "pointerOf 命中树林节点时带可靠 sha，不回退 memory");
        assertEquals(declared, plan.getDeclared(), "对端声明视图随包，不误剪");

        DBFetchPlan miss = DBCollabRules.bundleForUpload(f, want,
                DBSnapshotPointer.memory(cp, new CommitId(99L)),
                declared, DBFetchSpec.defaults());
        assertTrue(miss.getBoundary().isEmpty(), "边界未命中不伪造");
        assertTrue(miss.getMissing().isEmpty(), "边界未命中不组包");
    }
}
