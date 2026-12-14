package top.kzre.krro.core.data;

import java.util.List;

/**
 * 一条 AOF 记录的语义内容：append-only undo-tree 里的一个节点。
 *
 * <p>{@code idx} 永不重编号、{@code parentIdx} 为 null 表示根；两者一起构成
 * 权威链，由 {@link DBManager} 从 VFS 读回并派生当前 tip，不由调用方给。
 * {@code ops} 是封闭 {@link Oplog} 列表，{@code metadata} 不透明、原样保真。
 *
 * <p>本类只是契约值；物理记录布局（magic / 长度 / CRC）由 krro-platform 的
 * 实现决定，core 不认识。
 */
public final class DBTransform {
    private final long idx;
    private final Long parentIdx;
    private final List<Oplog> ops;
    private final byte[] metadata;

    public DBTransform(long idx, Long parentIdx, List<Oplog> ops, byte[] metadata) {
        this.idx = idx;
        this.parentIdx = parentIdx;
        this.ops = ops;
        this.metadata = metadata;
    }

    public long getIdx() {
        return idx;
    }

    public Long getParentIdx() {
        return parentIdx;
    }

    public List<Oplog> getOps() {
        return ops;
    }

    public byte[] getMetadata() {
        return metadata;
    }
}
