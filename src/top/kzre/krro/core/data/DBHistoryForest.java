package top.kzre.krro.core.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 整个数据库的<b>审计历史树林（forest）</b>：Checkpoint 与 Commit 之间的
 * 拓扑关系。由 {@link DBManager#history(clojure.lang.Keyword)} 一次性给出，
 * 是只读快照；Session 不持有它，只在「整个历史查询」与
 * {@code undo / redo} 定位时向 DBManager 取。
 *
 * <p><b>树林里没有业务数据</b>：节点只带 {@code checkpoint / commit /
 * parent / sha} 这类审计与指针信息，<b>不含 {@link DataDiff} 等实际业务
 * 对象</b>，查询不物化差分、不发生所有权交接。差分载荷只由
 * {@link DBManager#diff} 的 {@link DBDiffSequence#getSteps()} 交付，供
 * Session 做节点迁移。
 *
 * <p><b>为什么不是 Tree</b>：数据 = 某个 Checkpoint + 从它开始的 Commit 序列
 * 导出，每个 Checkpoint 都是一份完整基线、各自是一棵子树的根，因此本结构
 * 从一开始就<b>不是单棵树，而是多根、互不连通的树的集合</b>。历史压缩
 * （基元 1 / 9、遍历 4 / 6）还会在中间挖掉节点，剩下的子树彼此失去共同
 * 根，树进一步分离成树林。所以名字用 Forest（树林），不承诺 Tree 的任何
 * 单根性质：{@code getHead()} 只标明权威分支落在哪棵树上，不表示全图有根。
 *
 * <p><b>但树林不是互不相关的孤立森林</b>：每棵树的根是一个 Checkpoint，
 * 而 {@link CheckpointId#getOrigin()} 记录了它从哪次快照状态固化而来
 * （{@code origin.checkpoint} = 父 Checkpoint，{@code origin.commit} = 父
 * 基线上的固化位置）。这些 origin 把 Checkpoint 连成<b>溯源链 / 溯源树</b>，
 * 因此整体是「Checkpoint 溯源结构 + 各 Checkpoint 内 Commit 子树」的复合
 * 历史，<b>先后顺序由 origin 保留</b>，不会因为压缩丢了树根就丢失先后。
 * 根 Checkpoint 的 origin 为 null（由初始 seed 固化）。
 *
 * <p><b>结构</b>：
 * <ul>
 *   <li>{@code checkpoints}：仍存在的所有 Checkpoint 基线 id，每个是一棵
 *       子树的根。<b>Checkpoint 本身不是 Commit 节点</b>，不出现在
 *       {@code nodes} 里。</li>
 *   <li>{@code nodes}：所有 {@link DBCommitNode}。每个节点<b>就是一条有向
 *       边</b> {@code parent → commit}，边不带载荷，只描述先后与溯源。</li>
 *   <li>{@code children}：按 {@code (CheckpointId, parent CommitId)} 两级
 *       索引的子节点表，用于沿树向下走；不按裸 CommitId 索引。
 *       <b>parent 可为 null</b>：{@code childrenOf(cp, null)} 给出从该
 *       CHECKPOINT 基线位置出发的第一批 Commit，这就把「位置到 Checkpoint」
 *       也纳入了图，而不是靠伪造空提交。</li>
 *   <li>{@code head}：全局唯一 HEAD {@link DBSnapshotPointer}，标明权威
 *       分支所在节点；<b>可以是 {@code commit == null} 的基线指针</b>
 *       （刚 checkpoint 完的「新 CHECKPOINT + 无 COMMIT」形态正是它）。
 *       分支只是提交记录的 parent 关系逼出来的，没有 branch 抽象、
 *       没有 per-branch HEAD。</li>
 * </ul>
 *
 * <p><b>边怎么定位</b>：一条边由 {@code (checkpoint, parent-or-null,
 * commit)} 三元组唯一确定——{@code checkpoint} 是命名空间（哪条基线
 * 导出的 Commit 序列），{@code commit} 只在该 Checkpoint 内唯一，
 * {@code parent} 给出入边起点；{@code parent == null} 时起点是该
 * CHECKPOINT 的基线位置。节点自身的指针是
 * {@code DBSnapshotPointer(checkpoint, commit, sha)}，其中 {@code sha}
 * 可空表示尚未获得可靠指针。基线位置本身是
 * {@code DBSnapshotPointer(checkpoint, null, sha)}，不是节点、不在
 * {@code nodes} 里，也不需要一次空提交来占位。
 *
 * <p><b>历史是审计信息，不是状态重建的入口</b>：要迁移状态仍须经
 * {@link DBSession#jump} 的三条路由（持有 diff / 查迁移序列 / 从
 * CHECKPOINT 同步重建），本结构只负责定位节点。
 *
 * <p>因此 {@link CommitId} <b>不是全局唯一键</b>：不同 Checkpoint 下完全
 * 可能有相同 idNumber 的 Commit。所有按节点查询的入口都必须带
 * {@link CheckpointId}，与 {@link DBSnapshotPointer} 的三元组定位保持一致。
 */
public final class DBHistoryForest {

    private final List<CheckpointId> checkpoints;
    private final List<DBCommitNode> nodes;
    /** 两级索引：Checkpoint → (parent CommitId 或 null) → 子节点列表（按产生顺序）。 */
    private final Map<CheckpointId, Map<CommitId, List<CommitId>>> children;
    private final DBSnapshotPointer head;

    public DBHistoryForest(List<CheckpointId> checkpoints, List<DBCommitNode> nodes,
                           DBSnapshotPointer head) {
        this.checkpoints = Collections.unmodifiableList(new ArrayList<>(checkpoints));
        this.nodes = Collections.unmodifiableList(new ArrayList<>(nodes));
        Map<CheckpointId, Map<CommitId, List<CommitId>>> c = new LinkedHashMap<>();
        for (DBCommitNode n : nodes) {
            Map<CommitId, List<CommitId>> byParent =
                    c.computeIfAbsent(n.getCheckpoint(), k -> new LinkedHashMap<>());
            byParent.computeIfAbsent(n.getParent(), k -> new ArrayList<>()).add(n.getCommit());
        }
        // 外层与内层都做不可变包装，保持只读快照语义
        Map<CheckpointId, Map<CommitId, List<CommitId>>> frozen = new LinkedHashMap<>();
        for (Map.Entry<CheckpointId, Map<CommitId, List<CommitId>>> e : c.entrySet()) {
            Map<CommitId, List<CommitId>> inner = new LinkedHashMap<>();
            for (Map.Entry<CommitId, List<CommitId>> ie : e.getValue().entrySet()) {
                inner.put(ie.getKey(), Collections.unmodifiableList(ie.getValue()));
            }
            frozen.put(e.getKey(), Collections.unmodifiableMap(inner));
        }
        this.children = Collections.unmodifiableMap(frozen);
        this.head = head;
    }

    public List<CheckpointId> getCheckpoints() { return checkpoints; }
    public List<DBCommitNode> getNodes() { return nodes; }

    /** 两级子节点表：Checkpoint → parent CommitId → 子节点列表。 */
    public Map<CheckpointId, Map<CommitId, List<CommitId>>> getChildren() { return children; }

    /** 按 {@code (checkpoint, parent)} 取子节点列表；parent 为 null = 基线首批。永不返回 null。 */
    public List<CommitId> childrenOf(CheckpointId checkpoint, CommitId parent) {
        Map<CommitId, List<CommitId>> byParent = children.get(checkpoint);
        List<CommitId> xs = byParent == null ? null : byParent.get(parent);
        return xs == null ? Collections.<CommitId>emptyList() : xs;
    }

    /** 按 {@code (checkpoint, commit)} 精确取节点；不存在返回 null。 */
    public DBCommitNode node(CheckpointId checkpoint, CommitId commit) {
        for (DBCommitNode n : nodes) {
            if (n.getCheckpoint().equals(checkpoint) && n.getCommit().equals(commit)) return n;
        }
        return null;
    }

    /** 某 Checkpoint 的来源快照；根 Checkpoint 返回 null。 */
    public DBSnapshotPointer checkpointOrigin(CheckpointId checkpoint) {
        for (CheckpointId c : checkpoints) if (c.equals(checkpoint)) return c.getOrigin();
        return null;
    }

    /** 所有非根 Checkpoint 的来源表：Checkpoint → 来源快照指针，即 Checkpoint 之间的边。 */
    public Map<CheckpointId, DBSnapshotPointer> getCheckpointOrigins() {
        Map<CheckpointId, DBSnapshotPointer> m = new LinkedHashMap<>();
        for (CheckpointId c : checkpoints) if (!c.isRoot()) m.put(c, c.getOrigin());
        return Collections.unmodifiableMap(m);
    }

    /** 全局唯一 HEAD 指针：权威分支所在节点，不是全图的根。 */
    public DBSnapshotPointer getHead() { return head; }
}
