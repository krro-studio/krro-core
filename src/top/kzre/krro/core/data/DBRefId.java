package top.kzre.krro.core.data;

import java.util.Objects;

/**
 * <b>具名身份：可持久化标识的 ref 名字</b>（M1 多头化身份落类）。
 *
 * <p>git 的 branch 是 {@code refs/heads/*} 下的一个 ref：<b>名字（身份）
 * → 指向的 commit</b>。所以身份是<b>名字</b>，不是「第几个」下标；本类与
 * {@link CommitId} / {@link CheckpointId} 同风格，是持久标识而非位置索引。
 *
 * <p><b>Ref 有身份，Pointer 是位置</b>：{@code DBRefId} 不携带任何位置、
 * 来源或策略信息；位置在 {@link DBRef}，图内位置值在
 * {@link DBSnapshotPointer}。图内先后由拓扑 + sha 定序，协作层 pull / push
 * 的路由由本身份判定，两层不混。
 *
 * <p>名字禁止 tab / 换行 / 回车：统一 {@code DBRefStore} 的注册表是
 * UTF-8 行文本、以 tab 分列，磁盘首列仍是本名字的字符串；这个约束保证
 * 类型化键与行格式天然对齐、旧盘零迁移。
 */
public final class DBRefId implements Comparable<DBRefId> {

    /** 当前单份 {@code headPath} 对应的默认身份；与既有 {@code "default"} 键同值。 */
    public static final DBRefId DEFAULT = new DBRefId("default");

    private final String name;

    public DBRefId(String name) {
        Objects.requireNonNull(name, "name");
        if (name.isEmpty()) {
            throw new IllegalArgumentException("DBRefId 名字须非空");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '\t' || c == '\n' || c == '\r') {
                throw new IllegalArgumentException("DBRefId 禁止 tab / 换行");
            }
        }
        this.name = name;
    }

    /** 与 {@link CheckpointId} / {@link CommitId} 的工厂风格一致。 */
    public static DBRefId of(String name) { return new DBRefId(name); }

    public String name() { return name; }

    @Override
    public int compareTo(DBRefId o) { return name.compareTo(o.name); }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof DBRefId)) return false;
        return name.equals(((DBRefId) obj).name);
    }

    @Override
    public int hashCode() { return Objects.hash("DBRefId", name); }

    /** 可读名字，供日志与注册表首列；不用 Object.toString()。 */
    @Override
    public String toString() { return name; }
}
