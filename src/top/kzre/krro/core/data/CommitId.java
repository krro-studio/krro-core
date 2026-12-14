package top.kzre.krro.core.data;

/**
 * Commit（一条 Oplog 序列的提交）的 id，与 {@link CheckpointId} 分属不同
 * 命名空间，不混用裸 long。
 *
 * <p>普通值类：{@code equals} / {@code hashCode} 按 {@link #getIdNumber()}，
 * {@link #compareTo} 为全序。
 */
public final class CommitId implements Comparable<CommitId> {
    private final long idNumber;

    public CommitId(long idNumber) { this.idNumber = idNumber; }

    public long getIdNumber() { return idNumber; }

    @Override
    public int compareTo(CommitId o) {
        return Long.compare(idNumber, o.idNumber);
    }

    @Override
    public boolean equals(Object obj) {
        return this == obj || (obj instanceof CommitId
                && idNumber == ((CommitId) obj).idNumber);
    }

    @Override
    public int hashCode() { return Long.valueOf(idNumber).hashCode(); }

    @Override
    public String toString() { return "commit-" + idNumber; }
}
