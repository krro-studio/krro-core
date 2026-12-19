package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <b>协作传输单元</b>：{@link DBPeer#fetch} 的交付载荷，纯数据类。
 *
 * <p>与 {@code git bundle create old..new} 的 <b>prerequisites（前置条件）</b>
 * 同口径：{@link #getPrerequisites()} 是本地 {@code have} 摘要，包只在
 * 这些位置本地已存在且 sha 可验证时才可被 {@link DBManager#absorb} 接收；
 * {@link #getNodes()} 是缺失的 COMMIT / 所需 CHECKPOINT 基线的<b>已编码物理
 * 字节</b>（保留原 id / sha，core 不依赖 impl codec），{@link #getBlobs()}
 * 是引用 blob 字节，{@link #getDeclaredRefs()} 是对端声明视图。
 *
 * <p>只交付 want 的祖先闭包、不拉旁支，是「占用有界」的前提。
 */
public final class DBBundle {
    /** 已编码的物理节点：position 与 sha 用于 quarantine 逐项校验。 */
    public static final class Node {
        private final DBSnapshotPointer position;
        private final DBSnapshotPointer parent;
        private final String sha;
        private final byte[] payload;

        public Node(DBSnapshotPointer position, DBSnapshotPointer parent,
                    String sha, byte[] payload) {
            this.position = position;
            this.parent = parent;
            this.sha = sha;
            this.payload = payload;
        }
        public DBSnapshotPointer getPosition() { return position; }
        public DBSnapshotPointer getParent() { return parent; }
        public String getSha() { return sha; }
        public byte[] getPayload() { return payload; }
    }

    /** 内容寻址 blob 字节：key/path 与布局路径规则一致。 */
    public static final class Blob {
        private final Keyword key;
        private final String path;
        private final byte[] payload;

        public Blob(Keyword key, String path, byte[] payload) {
            this.key = key;
            this.path = path;
            this.payload = payload;
        }
        public Keyword getKey() { return key; }
        public String getPath() { return path; }
        public byte[] getPayload() { return payload; }
    }

    private final Set<DBSnapshotPointer> prerequisites;
    private final List<Node> nodes;
    private final List<Blob> blobs;
    private final Map<DBRefId, DBSnapshotPointer> declaredRefs;

    public DBBundle(Set<DBSnapshotPointer> prerequisites, List<Node> nodes,
                    List<Blob> blobs, Map<DBRefId, DBSnapshotPointer> declaredRefs) {
        this.prerequisites = Collections.unmodifiableSet(new LinkedHashSet<>(
                prerequisites == null ? Collections.<DBSnapshotPointer>emptySet() : prerequisites));
        this.nodes = Collections.unmodifiableList(new ArrayList<>(
                nodes == null ? Collections.<Node>emptyList() : nodes));
        this.blobs = Collections.unmodifiableList(new ArrayList<>(
                blobs == null ? Collections.<Blob>emptyList() : blobs));
        this.declaredRefs = Collections.unmodifiableMap(new LinkedHashMap<>(
                declaredRefs == null ? Collections.<DBRefId, DBSnapshotPointer>emptyMap() : declaredRefs));
    }

    public Set<DBSnapshotPointer> getPrerequisites() { return prerequisites; }
    public List<Node> getNodes() { return nodes; }
    public List<Blob> getBlobs() { return blobs; }
    /** 首版用字符串键（refspec 同名身份 ↔ 对端同名身份简化）。 */
    public Map<DBRefId, DBSnapshotPointer> getDeclaredRefs() { return declaredRefs; }
}
