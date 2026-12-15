package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.List;

/**
 * 一条 提交记录 操作的封闭 Java 值形态，同时是内存执行形态与盘形态。
 * {@code data.clj} 的 {@code diff-at} 直接产出 {@link Oplog} 向量，
 * {@code op-apply} 按 {@code (.getValue (.getKind op))} 分派，不再有 EDN op map。
 *
 * <p>命名对齐：{@link Kind#INSERT} = {@code :insert}，{@link Kind#DELETE} =
 * {@code :remove}，{@link Kind#REPLACE} = {@code :replace}，{@link Kind#DIFF} =
 * {@code :diff}。{@link #getPath()} 是 opaque 的键序列，Kotlin 侧不排序、不解释
 * 其元素；排序与应用顺序由 Clojure 引擎的 {@code op-compare} 负责。
 *
 * <p>{@link #getOldItem()} / {@link #getNewItem()} 是顶层的 {@link DataItem}：
 * 标量由 {@code EDN_SCALAR} 标注、类型化实例由 {@code INSTANCE} 承载，容器项由
 * {@code MAP} / {@code VECTOR} 标注，其内部子项是合法值（裸标量糖、
 * {@code DataItem} 的 INSTANCE 叶子或裸 Map / List 容器糖），
 * 由 db 侧 `DBCodecV1` 运行时分派编解码，不强制每个子项都是 DataItem。
 *
 * <p>DIFF 直接持有 {@link DataDiff} 内存对象：应用时走 apply/undo，不做字节往返。
 * {@link #getTypeKey()} 仅为落盘序列化标识；落盘时按它找回 IDataType，由
 * {@code IDataType.writeDiff(OutputStream, DataDiff)} 写入物理流，读盘时由
 * {@code readDiff(InputStream)} 还原。于是内存态与盘形态分离。
 */
public final class Oplog {

    private final Kind kind;
    private final List<Object> path;
    private final DataItem oldItem;
    private final DataItem newItem;
    private final Keyword typeKey;
    private final DataDiff<?> diff;

    private Oplog(Kind kind, List<Object> path, DataItem oldItem, DataItem newItem,
                  Keyword typeKey, DataDiff<?> diff) {
        this.kind = kind;
        this.path = path;
        this.oldItem = oldItem;
        this.newItem = newItem;
        this.typeKey = typeKey;
        this.diff = diff;
    }

    public static Oplog insert(List<Object> path, DataItem newItem) {
        return new Oplog(Kind.INSERT, path, null, newItem, null, null);
    }

    public static Oplog delete(List<Object> path, DataItem oldItem) {
        return new Oplog(Kind.DELETE, path, oldItem, null, null, null);
    }

    public static Oplog replace(List<Object> path, DataItem oldItem, DataItem newItem) {
        return new Oplog(Kind.REPLACE, path, oldItem, newItem, null, null);
    }

    public static Oplog diff(List<Object> path, Keyword typeKey, DataDiff<?> diff) {
        return new Oplog(Kind.DIFF, path, null, null, typeKey, diff);
    }

    public Kind getKind() {
        return kind;
    }

    public List<Object> getPath() {
        return path;
    }

    public DataItem getOldItem() {
        return oldItem;
    }

    public DataItem getNewItem() {
        return newItem;
    }

    public Keyword getTypeKey() {
        return typeKey;
    }

    public DataDiff<?> getDiff() {
        return diff;
    }

    /**
     * 操作类型；value 仅作序列化编号，排序由 Clojure 引擎的 op-compare 负责。
     */
    public enum Kind {
        INSERT(0),
        DELETE(1),
        REPLACE(2),
        DIFF(3);

        private final int value;

        Kind(int value) {
            this.value = value;
        }

        public int getValue() {
            return value;
        }
    }
}
