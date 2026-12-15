package top.kzre.krro.core.data;

import clojure.lang.Keyword;
import clojure.lang.RT;
import clojure.lang.Var;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * krro-core 的集中约定、唯一门面。
 *
 * <p>稳定约定全部集中在本类与同包的封闭 Java 类型集；krro-platform 只负责
 * 注入实现。Clojure 功能插件对插件化架构无感，只经
 * {@link #createSession(Keyword)} 拿到 {@link DBSession}：它知道如何获取
 * Database、往哪里提交 Database，参数只传 id。需要手动操作权威层时用
 * {@link #get()}。
 *
 * <p><b>RT 注入点</b>：{@link #DATABASE_DIFF_SPEC} 用 {@code RT.var} 保留出
 * {@code top.kzre.krro.core.data/db-diff-spec}。Clojure 侧加载该命名空间时
 * 绑定一个 {@link DatabaseDiffSpec}；本类两个 create 方法只经这个 Var 转发，
 * 不依赖任何 Clojure 具体类、不反射、不解析 EDN。Var 未绑定时明确抛
 * {@link IllegalStateException}，不静默降级、不返回 null。
 *
 * <p><b>显式 install 只有 DBManager 一项，且 {@link #get()} 公开</b>：
 * DBManager 本身就是可对外使用的契约，{@link DBSession} 只是方便 API；
 * 手动整理历史是合法用法。Session 是固定实现，需要的只是
 * 可配置化（见 {@link DBSession} 上四对 getter/setter），不引入依赖注入、
 * 服务查找或工厂策略化那套复杂度。
 *
 * <p><b>DBManager 安装</b>：{@link #install(DBManager)} 显式注入，
 * {@link #get()} 先看缓存、没有才走 SPI 回退（SPI 只是完整性保证，
 * 装配层实际一律走显式 install）；两者都用
 * {@link AtomicReference#compareAndSet} 保证只写入一次，且并发下所有调用方
 * 拿到同一个实例。SPI 由 krro-platform 提供
 * {@code META-INF/services/top.kzre.krro.core.data.DBManager} 条目。
 *
 * <p>本类同时吸收代理判定与取值入口（旧 {@code Proxies}）：高频路径直接走
 * JVM 字节码的 {@code instanceof} 与接口调用，热点由 JIT 内联，不经过 Clojure
 * 函数或宏。{@link IProxy#materialize()} 幂等；是否缓存由注入实现决定，
 * 结果不得回填 {@link DataItem}，否则引用项判据失效。
 */
public final class Databases {

    private Databases() {}

    /**
     * Clojure 逻辑内核注入的 <b>唯一 SPI 方法</b>：求 {@code old → next} 的
     * 变换，返回 {@link DataItemDiff} 接口表达的对象。
     *
     * <p><b>二元，不是列表</b>：diff 的本质是新旧两个值之间的变换，参数就是
     * {@code old} 与 {@code next}。早先把「一律显式 {@link List}、不用可变
     * 参数」这条防 Clojure 变参上限的约束误套到了二元的 diff 上，导致 SPI
     * 里长出 {@code createDatabaseDiff} / {@code createDataItemDiff} /
     * {@code diff} / {@code applyOps} 四个方法在做同一件事，还把
     * {@code List<Oplog>} 当作跨桥的一等参数与返回值。现全部收敛：ops 包装
     * 在 {@link DataItemDiff} 里（{@code getOps} 只作履约面编码出口），
     * 正向执行走 {@code apply}、反向走 {@code inverse}、无变化走
     * {@code isEmpty}，SPI 只剩这一个方法。
     *
     * <p>{@code apply(old)} 等价于 {@code next}；不得修改入参。Clojure 侧
     * 由 {@code db-diff-spec} 绑定本接口，装配层可经
     * {@link #setDatabaseDiffSpec} 换实现。
     */
    public interface DatabaseDiffSpec {
        DataItemDiff diffDatabase(DataTypeRegistry types, DataItem old, DataItem next);
        /**
         * 求 {@code old → next} 的变换，以 {@link DataItemDiff} 接口表达。
         * {@link DatabaseDiff} 只作为「数据库根也是一个 DataItem」的契约
         * 标记，不出现在任何 SPI / 门面 / 履约面方法签名上。
         */
        DataItemDiff diffDataItem(DataTypeRegistry types, DataItem old, DataItem next);
    }

    /**
     * <b>RT 注入点</b>：用 {@code RT.var} 把
     * {@code top.kzre.krro.core.data/db-diff-spec} 保留出来，Clojure 侧加载
     * 该命名空间时绑定 {@link DatabaseDiffSpec}。本类所有 create 方法只经
     * 这个 Var 转发，不依赖任何 Clojure 具体类、不反射、不解析 EDN；
     * 未绑定由 {@link #spec()} 明确报错，不静默降级、不返回 null。
     */
    private static final Var DATABASE_DIFF_SPEC
            = RT.var("top.kzre.krro.core.data", "db-diff-spec");

    /** 由装配层注入 SPI（也可由 Clojure 侧 {@code def db-diff-spec} 绑定）。 */
    public static void setDatabaseDiffSpec(DatabaseDiffSpec spec) {
        DATABASE_DIFF_SPEC.bindRoot(spec);
    }

    /** 包内供 {@link DBSessionImpl} 取 SPI；未绑定明确报错。 */
    static DatabaseDiffSpec spec() {
        Object v = DATABASE_DIFF_SPEC.deref();
        if (!(v instanceof DatabaseDiffSpec)) {
            throw new IllegalStateException(
                    "Databases: db-diff-spec 未注入 DatabaseDiffSpec");
        }
        return (DatabaseDiffSpec) v;
    }

    /**
     * <b>{@link DatabaseDiff} 的唯一暴露点</b>：创建「数据库根 DataItem」
     * 的变换；不返回 ops、不返回裸数据。
     *
     * <p>接口上保留 {@code DatabaseDiff} 与 {@link DataItemDiff} 的区分，为
     * 两件事：<b>1) 语义在类型上区分</b>——确实期待数据库级 Diff 的调用方
     * （{@link DBSession} 的提交/推进、impl 的根级求值）声明本返回类型，
     * 编译期就能挡住单个数据项的 diff 被误用为数据库根变换；
     * <b>2) 拓展性上的防御性增强</b>——日后 {@code DatabaseDiff} 若增加
     * 契约方法，只有这条路径的调用方会被迫适配，走
     * {@link #createDataItemDiff} 的普通求值方不受影响。
     *
     * <p>SPI 仍只返回 {@link DataItemDiff}（不对实现方做类型假设），本门面
     * 在此做一次契约校验：注入的 SPI 没产出数据库根级标记时明确抛
     * {@link IllegalStateException}，<b>不静默降级、不返回 null</b>。
     */
    public static DatabaseDiff createDatabaseDiff(DataTypeRegistry types,
                                                  DataItem old, DataItem next) {
        DataItemDiff d = spec().diffDatabase(types, old, next);
        if (!(d instanceof DatabaseDiff)) {
            throw new IllegalStateException(
                    "Databases: db-diff-spec 未产出数据库根级 DatabaseDiff");
        }
        return (DatabaseDiff) d;
    }

    /**
     * 创建「单个数据项」的变换，返回通用 {@link DataItemDiff} 契约。
     * 数据库根也是一个 {@link DataItem}，故与
     * {@link #createDatabaseDiff} 求的是同一个变换，但<b>不做数据库级
     * 类型承诺</b>：普通求值方不该被迫依赖 {@link DatabaseDiff} 标记。
     */
    public static DataItemDiff createDataItemDiff(DataTypeRegistry types,
                                                  DataItem old, DataItem next) {
        return spec().diffDataItem(types, old, next);
    }

    /**
     * <b>求值的反向入口</b>：把读盘得到的一段 {@link Oplog} 序列包装回
     * {@link DataItemDiff}，供 impl 侧构造权威态、{@link DBDiffSequence} 的
     * steps 与 {@link DBCommitNode} 的 {@link DataDiff} 载荷。
     *
     * <p>两个 create 是「给两个状态，求变换」；本方法是「已有变换的结构
     * 描述，恢复求值能力」。它<b>不是新的抽象层</b>：返回的是 core 唯一
     * 的 final 结构应用器 {@link DataItemDiffImpl}。{@code data.clj} 只计算
     * ops、把结果直接交给本方法包装，不再自带第二份应用器；不调用 Clojure
     * 运行时、不给 {@link DatabaseDiffSpec} 加第二个方法、不让 impl 自己
     * 解释 ops 语义。
     *
     * <p>ops 只在<b>履约面边界</b>以列表形态出现（AOF 解码产物），包装后
     * 求值侧一律走 {@code apply} / {@code inverse}，与
     * {@link DataItemDiff#getOps()} 作为「写盘编码出口」的口径对称。
     *
     * <p>返回通用 {@link DataItemDiff} 而非 {@link DatabaseDiff}：读盘恢复的
     * 是结构变换，数据库根级标记只能由
     * {@link #createDatabaseDiff} 这一唯一暴露点给出。
     */
    public static DataItemDiff wrapDataItemDiff(DataTypeRegistry types, List<Oplog> ops) {
        return new DataItemDiffImpl(types, ops);
    }

    // ─────────────────── DBManager：显式安装 + SPI 回退 ───────────────────

    /** 全局唯一的 DBManager，CAS 保证只写入一次。 */
    private static final AtomicReference<DBManager> MANAGER = new AtomicReference<>();

    /** 显式安装；已安装（含 SPI 回退装上的）再装直接报错，不静默替换。 */
    public static void install(DBManager manager) {
        Objects.requireNonNull(manager, "manager");
        if (!MANAGER.compareAndSet(null, manager)) {
            throw new IllegalStateException("Databases: DBManager already installed");
        }
    }

    /**
     * <b>对外取 DBManager 的唯一入口</b>：先查缓存，没有才从 SPI 查找并 CAS
     * 写入；CAS 输给别的线程时返回已写入的那个，保证「原子性只写入一次」
     * 且全局一致。
     *
     * <p><b>DBManager 本身是 OK 的契约</b>：{@link DBSession} 是方便 API，
     * 不排他。用户想手动做历史整理（直接调压缩方法组的基元与遍历便利）、
     * 直接查权威态或移动 HEAD 时，从本方法取到 DBManager 即可，与本层
     * 的 Session 并不矛盾；只是 Session 替大多数场景承担了内存态与异步
     * 刷盘的一致性。
     *
     * <p>显式 {@link #install(DBManager)} 与 SPI 回退都汇到这里，装配层
     * 与手动整理方看到的是同一个实例。
     */
    public static DBManager get() {
        DBManager m = MANAGER.get();
        if (m != null) {
            return m;
        }
        DBManager found = findDBManagerService()
                .orElseThrow(() -> new IllegalStateException("No DBManager found!"));
        if (MANAGER.compareAndSet(null, found)) {
            return found;
        }
        return MANAGER.get();
    }

    /** 尝试从 SPI 查找 DBManager 实现；取第一个可用条目。 */
    private static Optional<DBManager> findDBManagerService() {
        try {
            ServiceLoader<DBManager> loader = ServiceLoader.load(DBManager.class);
            Iterator<DBManager> it = loader.iterator();
            return it.hasNext() ? Optional.of(it.next()) : Optional.empty();
        } catch (ServiceConfigurationError e) {
            throw new IllegalStateException("DBManager SPI lookup failed", e);
        }
    }

    // ─────────────────── Session：createSession + Flyweight ───────────────────

    /**
     * 活跃 Flyweight 表：按 id 共享内存态。<b>不是 Session 缓存</b>——表里
     * 只放 Flyweight，最后一个 Session 实例释放时立即移除，不永久占据内存。
     */
    private static final ConcurrentHashMap<Keyword, DBFlyweight> FLYWEIGHTS =
            new ConcurrentHashMap<>();

    /** PhantomReference 自身必须被强引用，否则不会入队。 */
    private static final java.util.Set<SessionRef> REFS =
            Collections.newSetFromMap(new ConcurrentHashMap<SessionRef, Boolean>());
    private static final java.lang.ref.ReferenceQueue<DBSession> QUEUE =
            new java.lang.ref.ReferenceQueue<>();

    static {
        Thread reaper = new Thread(() -> {
            while (true) {
                try {
                    ((SessionRef) QUEUE.remove()).dispose();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Throwable ignored) {
                    // 清理线程自身不向外抛，保持兜底循环存活
                }
            }
        }, "krro-db-flyweight-reaper");
        reaper.setDaemon(true);
        reaper.start();
    }

    /** Session 实例的 phantom 句柄：显式 close 与 GC 兜底共用同一份释放逻辑。 */
    static final class SessionRef extends java.lang.ref.PhantomReference<DBSession> {
        private final DBFlyweight flyweight;
        private final AtomicBoolean released = new AtomicBoolean();

        SessionRef(DBSession referent, java.lang.ref.ReferenceQueue<DBSession> q,
                   DBFlyweight flyweight) {
            super(referent, q);
            this.flyweight = flyweight;
        }

        /** 幂等释放：引用计数归零时 Flyweight 立即销毁。 */
        void dispose() {
            if (!released.compareAndSet(false, true)) return;
            REFS.remove(this);
            clear();
            release(flyweight);
        }
    }

    private static void release(DBFlyweight f) {
        if (f.release()) {
            FLYWEIGHTS.remove(f.getId(), f);
        }
    }

    /**
     * 统一入口：只传 id，<b>每次调用创建一个 Session 实例</b>（固定实现
     * {@code DBSessionImpl}，不策略化）；同一 id 的多个实例经 Flyweight
     * 共享同一份内存态（当前状态 / 显式指针 / 异步刷盘连接）。
     *
     * <p>定义由 DBManager 的 {@code spec(id)} 查询；首次取用才触发
     * {@link #get()} 的 SPI 回退，并由 Flyweight 同步取回权威态（创建即加载）。
     * Flyweight 用引用计数管理：最后一个实例
     * {@link DBSession#close()}（或被 GC 后由 phantom reaper 兜底）即释放，
     * 不永久占据内存。
     *
     * <p>初始加载的权威链重放需要 ops 应用能力，故要求 Clojure 内核命名空间
     * 已加载并绑定 {@code db-diff-spec}；未绑定时明确抛
     * {@link IllegalStateException}，不以 seed 冒充权威态。
     */
    public static DBSession createSession(Keyword id) {
        Objects.requireNonNull(id, "id");
        DBManager m = get();
        DBSpecResult sr = m.spec(id);
        if (!sr.isSuccess()) {
            throw new IllegalStateException("Databases: 查询 DBSpec 失败: " + id,
                    sr.getError());
        }
        DBSpec spec = sr.getSpec();
        while (true) {
            DBFlyweight f = FLYWEIGHTS.get(id);
            if (f == null) {
                DBFlyweight fresh = new DBFlyweight(m, spec);
                // 创建即加载：同步接管权威快照后才允许任何实例 acquire
                try {
                    fresh.initialize();
                } catch (RuntimeException e) {
                    fresh.dispose();          // 未入注册表、未 acquire
                    throw e;
                }
                DBFlyweight prev = FLYWEIGHTS.putIfAbsent(id, fresh);
                if (prev != null) {
                    fresh.dispose();          // 竞态输了，未 acquire，直接释放
                    f = prev;
                } else {
                    f = fresh;
                }
            }
            if (!f.acquire()) {
                // 恰与最后一个实例的 release 撞上：移除已失效项后重试
                FLYWEIGHTS.remove(id, f);
                continue;
            }
            DBSessionImpl session = new DBSessionImpl(f);
            SessionRef ref = new SessionRef(session, QUEUE, f);
            REFS.add(ref);
            session.attach(ref);
            return session;
        }
    }

    /** 当前活跃 Flyweight 数；供测试验证「没有实例就释放」。 */
    public static int activeFlyweightCount() { return FLYWEIGHTS.size(); }

    // ─────────────────────── 代理约定 ───────────────────────

    /** 该值是否为尚未物化的延迟加载代理。 */
    public static boolean isProxy(Object data) {
        return data instanceof IProxy;
    }

    /**
     * 对值的类型形态有所期待：命中则直接给，代理则物化后再判。
     * 未命中返回 empty，不改写入参、不物化无关类型。
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static <T> Optional<T> expect(Object data, Class<T> clazz) {
        if (data == null) {
            return Optional.empty();
        }
        if (clazz.isInstance(data)) {
            return Optional.of(clazz.cast(data));
        }
        if (data instanceof IProxy) {
            Object obj = ((IProxy) data).materialize();
            if (clazz.isInstance(obj)) {
                return Optional.of(clazz.cast(obj));
            }
        }
        return Optional.empty();
    }

    /**
     * 便利方法：取真实形态。返回的是物化后的值本身，不是 {@link Optional}；
     * {@code nil} 是合法 EDN 标量，因此调用方需自行区分 {@code null} 语义。
     */
    public static Object realize(Object data) {
        return data instanceof IProxy ? ((IProxy<?>) data).materialize() : data;
    }
}
