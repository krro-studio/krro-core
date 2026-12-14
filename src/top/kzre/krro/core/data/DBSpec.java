package top.kzre.krro.core.data;

import clojure.lang.Keyword;

/**
 * 一个数据库的定义：标识 + 该 DB 自己的类型集 + 种子值。
 *
 * <p>类型集是 per-DB 的，不是全局的：每个 DB 注册自己的 {@link IDataType}
 * 处理器，但不会长出封闭类型集之外的新形态。{@link DBManager#define(DBSpec)}
 * 单参登记，id 取自本类，不再重复传递。
 */
public final class DBSpec {
    private final Keyword id;

    private final DataTypeRegistry types;
    // 数据库的种子值
    private final DataItem seed;

    public DBSpec(Keyword id, DataTypeRegistry types, DataItem seed) {
        this.id = id;
        this.types = types;
        this.seed = seed;
    }

    public Keyword getId() {
        return id;
    }

    public DataTypeRegistry getTypes() {
        return types;
    }

    public DataItem getSeed() {
        return seed;
    }
}
