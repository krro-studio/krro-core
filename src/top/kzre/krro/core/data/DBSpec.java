package top.kzre.krro.core.data;

import clojure.lang.Keyword;

/**
 * 一个数据库的定义：标识 + 该 DB 自己的类型集 + 种子值。
 *
 * <p>类型集是 per-DB 的，不是全局的：每个 DB 注册自己的 {@link IDataType}
 * 处理器，但不会长出封闭类型集之外的新形态。{@link DBManager#define(DBSpec)}
 * 单参登记，id 取自本类，不再重复传递。
 *
 * <p><b>B 段实施：语义分割引擎</b>：<b>独立接口</b>随本类挂上，<b>一个
 * DBSpec 一个引擎</b>，3 参构造器委托 {@link DBSemanticEngine#WHOLE}
 * （整体一组）。语义块是<b>路径前缀集合的分组</b>，不是实例内部——实例
 * 是叶子数据，只声明 {@link IDataType#foldable()}；引擎吃整棵顶层值树、
 * 按值树计算划分，静态路径模式只是退化特例。引擎必须是纯函数，远程两端
 * 挂同一引擎才能按组比对；分组基准取合并时的 LCA 值树，两分支共用一份
 * 划分。引擎只做分组，<b>合并只管图上的冲突</b>（组集合是否相交），
 * 跨块内容依赖由上层领域逻辑管理，内核不预判、没有组间依赖图；可适配
 * 合并属于<b>合并失败的领域识别层</b>，是硬编码分支，<b>不进引擎接口</b>。
 * 引擎不是压缩动作，不进 1..9 序号，不改变 {@code DBManager} /
 * {@code DBSession} 方法面。
 */
public final class DBSpec {
    private final Keyword id;

    private final DataTypeRegistry types;
    // 数据库的种子值
    private final DataItem seed;
    // 语义分割引擎：一个 DBSpec 一个，无引擎时整体一组
    private final DBSemanticEngine engine;

    /** 3 参形态：无语义分割引擎，默认整体一组。现存构造点零改动。 */
    public DBSpec(Keyword id, DataTypeRegistry types, DataItem seed) {
        this(id, types, seed, DBSemanticEngine.WHOLE);
    }

    public DBSpec(Keyword id, DataTypeRegistry types, DataItem seed,
                  DBSemanticEngine engine) {
        this.id = id;
        this.types = types;
        this.seed = seed;
        if (engine == null) throw new IllegalArgumentException("engine 不得为 null");
        this.engine = engine;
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

    public DBSemanticEngine getEngine() {
        return engine;
    }
}
