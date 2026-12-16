package top.kzre.krro.core.data;

/**
 * 历史树林里的一个 <b>Commit 审计节点，同时也是一条有向边</b>：
 * {@code parent → commit}。<b>边不带载荷</b>：本类只描述「哪次提交接在
 * 哪次提交之后」的拓扑与指针可靠性，是审计信息，<b>不含 {@link DataDiff}
 * 这类实际业务对象</b>。
 *
 * <p>实际的差分载荷只由 {@link DBManager#diff} 交付的
 * {@link DBDiffSequence#getSteps()} 携带（迁移序列，业务对象，需要读盘与
 * 所有权交接）；{@link DBManager#history} / {@link DBSession#log()} 是
 * 审计查询，只给树林快照，不物化、不移交任何 {@code DataDiff}。
 *
 * <p><b>四个字段怎么定位一条边</b>：
 * <table border="1">
 *   <tr><th>字段</th><th>在边里的角色</th></tr>
 *   <tr><td>{@code checkpoint}</td><td>命名空间。这份 Commit 属于哪个
 *       Checkpoint 基线导出的序列；<b>CommitId 只在该 Checkpoint 内唯一</b>，
 *       不同基线可以有相同 idNumber 的 Commit。</td></tr>
 *   <tr><td>{@code commit}</td><td>边的<b>终点</b>，节点自身 id。</td></tr>
 *   <tr><td>{@code parent}</td><td>边的<b>起点</b>，父 Commit 的 id；
 *       <b>可为 null</b>：null 表示该 Commit 是从 CHECKPOINT 基线位置
 *       出发的第一条边，起点是 {@code DBSnapshotPointer(checkpoint, null)}
 *       （见 {@link DBSnapshotPointer#isCheckpoint()}）。基线位置本身不是
 *       节点、不在 {@link DBHistoryForest#getNodes()} 里，
 *       <b>不需要伪造一次空提交当哨兵</b>。</td></tr>
 *   <tr><td>{@code sha}</td><td>本节点可靠指针的 SHA；可空表示尚未获得
 *       可靠指针，只是内存态指针。</td></tr>
 * </table>
 *
 * <p>因此一条边由 {@code (checkpoint, parent-or-null, commit)} 三元组
 * 唯一定位（parent 为 null 时起点是基线位置）；
 * 节点自身的指针是 {@code DBSnapshotPointer(checkpoint, commit, sha)}，
 * 见 {@link #pointer()}。树林里没有单独的「边对象」：节点即边，边即节点，
 * 父关系靠 {@code parent} 字段表达，由
 * {@link DBHistoryForest#childrenOf} 反查出边。
 *
 * <p>本类只读、不可变；树林本身可能是多根、互不连通的（见
 * {@link DBHistoryForest} 为什么不是 Tree）。
 */
public final class DBCommitNode {
    private final CheckpointId checkpoint;
    private final CommitId commit;
    private final CommitId parent;
    private final String sha;

    public DBCommitNode(CheckpointId checkpoint, CommitId commit, CommitId parent, String sha) {
        this.checkpoint = checkpoint;
        this.commit = commit;
        this.parent = parent;
        this.sha = sha;
    }

    /** 该 Commit 属于哪条 Checkpoint 基线导出的序列（边的命名空间）。 */
    public CheckpointId getCheckpoint() { return checkpoint; }
    /** 边的终点：节点自身 id。 */
    public CommitId getCommit() { return commit; }
    /** 边的起点：父 Commit id；null = 起点为 CHECKPOINT 基线位置（首批 Commit）。 */
    public CommitId getParent() { return parent; }
    /** 本节点 SHA；null 表示不可靠内存指针。 */
    public String getSha() { return sha; }

    /** 节点自身的定位指针：SHA 为空时是不可靠内存指针。 */
    public DBSnapshotPointer pointer() {
        return sha == null
                ? DBSnapshotPointer.memory(checkpoint, commit)
                : DBSnapshotPointer.reliable(checkpoint, commit, sha);
    }
}
