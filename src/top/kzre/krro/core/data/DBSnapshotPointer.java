package top.kzre.krro.core.data;

import java.util.Objects;

/**
 * 快照指针：对数据库某一个状态的精准定位。
 *
 * <p><b>三元组 = {@link CheckpointId}（基线）+ {@link CommitId}（该基线上
 * 的序列位置，<b>可为 null</b>）+ {@code sha}（指向位置的 SHA 编码，确保
 * 指针有效）。</b>用裸 long 作位置编码无法唯一精准定位，本类是
 * {@link DBManager} 的对外承诺：历史树林、HEAD 移动、diff 查询、状态查询
 * 全部以它寻址。
 *
 * <p><b>{@code commit == null} 表达「指针正好落在 CHECKPOINT 基线上」</b>：
 * 即形态「新 CHECKPOINT + 无 COMMIT」，{@link #isCheckpoint()} 为 true。
 * 基线位置是真实状态、不是伪节点，<b>不需要约定存在一次空提交</b>来占位；
 * {@link #memoryCheckpoint} / {@link #reliableCheckpoint} 是它的显式工厂。
 * 非 null 的 commit 只在该 Checkpoint 内唯一，因此定位边/节点必须带
 * CheckpointId（见 {@link DBHistoryForest}）。
 *
 * <p><b>sha 不强制有值</b>：{@code null} 时 {@link #isReliable()} 为 false，
 * 说明这只是内存状态的指针，不可靠、不能用于存储分发；有 sha 才是可靠的
 * 存储指针。{@code equals} / {@code hashCode} / {@code compareTo} 一律包含
 * sha，避免"同一节点可靠与不可靠指针"被误判为相等。基线位置同样可带 sha。
 *
 * <p>{@link #compareTo} 里 null commit（基线）排在任何 Commit 之前，
 * null sha（不可靠指针）排在可靠指针之前。
 */
public final class DBSnapshotPointer implements Comparable<DBSnapshotPointer> {
    private final CheckpointId checkpoint;
    private final CommitId commit;          // null = CHECKPOINT 基线位置
    private final String sha;

    public DBSnapshotPointer(CheckpointId checkpoint, CommitId commit, String sha) {
        this.checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
        this.commit = commit;                 // 允许 null：指到 CHECKPOINT 本身
        this.sha = sha;                       // null = 不可靠内存指针
    }

    /** 无 sha 的不可靠指针：仅用于内存态定位，不用于可靠存储分发。commit 可为 null。 */
    public static DBSnapshotPointer memory(CheckpointId checkpoint, CommitId commit) {
        return new DBSnapshotPointer(checkpoint, commit, null);
    }

    /** 可靠指针：带 SHA 保证，可用于存储分发。commit 可为 null。 */
    public static DBSnapshotPointer reliable(CheckpointId checkpoint, CommitId commit, String sha) {
        return new DBSnapshotPointer(checkpoint, commit, Objects.requireNonNull(sha, "sha"));
    }

    /** 指到 CHECKPOINT 基线位置的不可靠内存指针（无 COMMIT）。 */
    public static DBSnapshotPointer memoryCheckpoint(CheckpointId checkpoint) {
        return new DBSnapshotPointer(checkpoint, null, null);
    }

    /** 指到 CHECKPOINT 基线位置的可靠指针（无 COMMIT）。 */
    public static DBSnapshotPointer reliableCheckpoint(CheckpointId checkpoint, String sha) {
        return new DBSnapshotPointer(checkpoint, null, Objects.requireNonNull(sha, "sha"));
    }

    /** 补上 SHA 后升级为可靠指针，节点位置不变（含基线位置）。 */
    public DBSnapshotPointer withSha(String s) {
        return new DBSnapshotPointer(checkpoint, commit, Objects.requireNonNull(s, "sha"));
    }

    /** 是否正好指到 CHECKPOINT 基线（尚未应用任何 Commit）。 */
    public boolean isCheckpoint() { return commit == null; }
    public boolean isReliable() { return sha != null; }
    public CheckpointId getCheckpoint() { return checkpoint; }
    /** null = 基线位置，见 {@link #isCheckpoint()}。 */
    public CommitId getCommit() { return commit; }
    public String getSha() { return sha; }

    @Override
    public int compareTo(DBSnapshotPointer o) {
        int c = checkpoint.compareTo(o.checkpoint);
        if (c != 0) return c;
        if (commit == null) {
            if (o.commit != null) return -1;      // 基线排在任何 Commit 之前
        } else if (o.commit == null) {
            return 1;
        } else {
            c = commit.compareTo(o.commit);
            if (c != 0) return c;
        }
        if (sha == null) return o.sha == null ? 0 : -1;
        return o.sha == null ? 1 : sha.compareTo(o.sha);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof DBSnapshotPointer)) return false;
        DBSnapshotPointer o = (DBSnapshotPointer) obj;
        return checkpoint.equals(o.checkpoint)
                && Objects.equals(commit, o.commit)
                && Objects.equals(sha, o.sha);
    }

    @Override
    public int hashCode() { return Objects.hash(checkpoint, commit, sha); }

    /** 可读指针串，供日志与排查；不用 Object.toString()。 */
    @Override
    public String toString() {
        return checkpoint + "/" + (commit == null ? "base" : commit)
                + (sha == null ? "@memory" : "@" + sha);
    }
}
