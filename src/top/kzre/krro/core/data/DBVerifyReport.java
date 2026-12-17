package top.kzre.krro.core.data;

import clojure.lang.Keyword;
import java.util.Collections;
import java.util.List;

/**
 * <b>全图摘要：只读、节点级</b>。由 {@link DBManager#verify} 一次性扫盘产出，
 * 覆盖 head / 全部 CHECKPOINT / 全部 COMMIT / blob 引用 / 审计日志 / layout。
 *
 * <p>「哪些节点 ok、哪些节点炸了」由 {@link #getNodes()} 里每行
 * {@link DBNodeStatus#isOk()} 与 {@link DBNodeStatus#getReason()} 给出；
 * {@link #getOkAnchors()} 是全部 OK 且可作恢复落点的位置，按拓扑 + sha
 * 排序、<b>不标记 suggested</b>——排序可以，推荐等于自动猜。
 *
 * <p>纯数据类，不含三态、不含容器、不含第二通知通道。早退通道
 * （{@link DBStorageCorruptException} / {@code msg/error}）只带第一处线索、
 * 不保证全量；<b>全量诊断只在显式 verify 时做</b>，绝不把 O(全图) 塞进
 * {@code createSession} 的启动路径。
 */
public final class DBVerifyReport {

    private final Keyword dbid;
    private final List<DBNodeStatus> nodes;
    private final List<DBSnapshotPointer> okAnchors;
    private final DBSnapshotPointer head;

    /** {@code head} 可为 null：HEAD 无法定位时不做猜测。 */
    public DBVerifyReport(Keyword dbid, List<DBNodeStatus> nodes,
                          List<DBSnapshotPointer> okAnchors, DBSnapshotPointer head) {
        this.dbid = dbid;
        this.nodes = Collections.unmodifiableList(nodes);
        this.okAnchors = Collections.unmodifiableList(okAnchors);
        this.head = head;
    }

    public Keyword getDbid() { return dbid; }
    public List<DBNodeStatus> getNodes() { return nodes; }
    public List<DBSnapshotPointer> getOkAnchors() { return okAnchors; }
    public DBSnapshotPointer getHead() { return head; }

    /** 便利观测：所有节点都 ok 且 HEAD 可定位。不改变任何状态。 */
    public boolean isClean() {
        if (head == null) return false;
        for (DBNodeStatus n : nodes) if (!n.isOk()) return false;
        return true;
    }
}
