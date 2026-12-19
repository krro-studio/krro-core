package top.kzre.krro.core.data;

import java.util.Objects;

/**
 * <b>有身份、可持久化标识的实体 = {@link DBRefId} + 当前
 * {@link DBSnapshotPointer} 位置</b>（M1 多头化身份落类）。
 *
 * <p>与 git 的 ref 类似但不同：都有身份，但 git branch 是隔离指针身份 +
 * 完整快照 DAG，我们是<b>同一张图不同位置的具名实体</b>、共享树林、彼此
 * 不隔离，也没有 tree 模型。「没有隔离」说的是拓扑，「有身份」说的是协作。
 *
 * <p><b>不含来源标签</b>：{@code LOCAL} / {@code PEER_DECLARED} 是统一
 * {@code DBRefStore} 条目的属性，不是两个组件、不是两套 API。把它们塞进
 * 本实体会把 E 段已经撤销的「本地 / 远程」视角重新引回来。
 *
 * <p><b>位置可变、身份不变</b>：与 {@link DBSnapshotPointer#withSha} 同风格，
 * {@link #withPosition} 返回携带同一 {@code DBRefId} 的新实体。段删除 /
 * 恢复落点悬空的是位置，身份不得被抹掉；前移折叠窗口内的实体也只改位置。
 *
 * <p>当前以哪个身份操作是<b>本地 DB 的全局状态、不显式声明</b>；本类不进
 * {@link DBManager} / {@link DBSession} 方法面，不给任何方法加身份参数。
 */
public final class DBRef {
    private final DBRefId id;
    private final DBSnapshotPointer position;

    public DBRef(DBRefId id, DBSnapshotPointer position) {
        this.id = Objects.requireNonNull(id, "id");
        this.position = Objects.requireNonNull(position, "position");
    }

    public DBRefId getId() { return id; }
    public DBSnapshotPointer getPosition() { return position; }

    /** 位置可变、身份不变：同 id 的新实体。 */
    public DBRef withPosition(DBSnapshotPointer p) { return new DBRef(id, p); }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof DBRef)) return false;
        DBRef o = (DBRef) obj;
        return id.equals(o.id) && position.equals(o.position);
    }

    @Override
    public int hashCode() { return Objects.hash(id, position); }

    @Override
    public String toString() { return id + " -> " + position; }
}
