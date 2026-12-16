package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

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
 * Database、往哪里提交 Database，参数只传 id。<b>用户唯一入口就是
 * createSession，必须总是通过 Session 操作</b>，没有第二条通路。
 *
 * <p><b>求值内核在 Clojure 侧</b>：值树容器一律是 Clojure 持久化容器，
 * {@code top.kzre.krro.core.data} 这个 ns 承担 {@code diff-at} 求值、
 * {@code apply-ops} 应用与 path 根包装，实现方直接用 {@code assoc} /
 * {@code get-in} 这一类原生操作，不做任何 Java 集合 ↔ Clojure 容器的适配。
 * 本类按 Clojure 编译产物的惯例，只<b>静态取两个 RT Var</b>
 * （{@code db-diff-spec} / {@code wrap-data-item-diff}）并直接 invoke；
 * <b>不加载命名空间、不 deref、不缓存根绑定</b>——ns 由调用方自己加载，
 * Var 自身是 IFn，invoke 时按 Clojure 语义取当前绑定。path 根的顶层包装
 * 与标量判据由封闭值类 {@link DataItem#wrap(DataTypeRegistry, Object)} /
 * {@link DataItem#isValidScalar(Object)} 提供，不属门面职责。装配层仍只需
 * {@link #install(DBManager)} 一项。
 *
 * <p><b>装配期唯一例外</b>：{@link #define(DBSpec)} 是登记定义的入口，
 * 它不改权威链、不改历史，因此不需要经 Session；其余一切用户操作都经
 * {@link #createSession(Keyword)} 拿到的 {@link DBSession} 全权代理。
 *
 * <p><b>运行时权威是 Session 内存态，DBManager 只是存储层</b>：
 * 显式装配只有 {@link #install(DBManager)} 一项；取实例的 {@code get()}
 * 是<b>包内装配入口，不对外暴露</b>——让用户拿到存储层句柄是危险的，
 * 绕过 Session 直接改权威链既丢内存态一致性、也丢所有权交接。
 * 用户只能通过 {@link #createSession(Keyword)} 操作，历史整理由 Session
 * 的四对配置（autoPrune / clearCommitOnCheckpoint 等）与 jump / checkpoint
 * 驱动。Session 是固定实现，不引入依赖注入、服务查找或工厂策略化。
 *
 * <p><b>DBManager 安装</b>：{@link #install(DBManager)} 显式注入，
 * 包内 {@code get()} 先看缓存、没有才走 SPI 回退（SPI 只是完整性保证，
 * 装配层实际一律走显式 install）；两者都用
 * {@link AtomicReference#compareAndSet} 保证只写入一次，且并发下所有调用方
 * 拿到同一个实例。SPI 由 krro-platform 提供
 * {@code META-INF/services/top.kzre.krro.core.data.DBManager} 条目。
 *
 * <p>本类同时吸收代理判定与取值入口（旧 {@code Proxies}）：高频路径直接走
 * JVM 字节码的 {@code instanceof} 与接口调用，热点由 JIT 内联；Clojure 内核
 * 也直接调 {@link #isProxy(Object)} / {@link #realize(Object)} 这两个静态方法，
 * 不另写一份代理判据。{@link IProxy#materialize()} 幂等；是否缓存由注入实现决定，
 * 结果不得回填 {@link DataItem}，否则引用项判据失效。
 */
public final class Databases {

    private Databases() {}

    /**
     * <b>求 {@code old → next} 变换的契约</b>，由 Clojure 求值内核
     * {@code top.kzre.krro.core.data} 的 {@code db-diff-spec} 实现，
     * 经 {@link #spec()} 取用：Clojure 持久化容器原生支持结构共享与
     * {@code assoc} 系列操作，不另做 Java 集合适配。
     *
     * <p><b>二元，不是列表</b>：diff 的本质是新旧两个值之间的变换，参数就是
     * {@code old} 与 {@code next}。早先把「一律显式 {@link List}、不用可变
     * 参数」这条防 Clojure 变参上限的约束误套到了二元的 diff 上，导致 SPI
     * 里长出 {@code createDatabaseDiff} / {@code createDataItemDiff} /
     * {@code diff} / {@code applyOps} 四个方法在做同一件事，还把
     * {@code List<Oplog>} 当作跨桥的一等参数与返回值。现全部收敛：ops 包装
     * 在 {@link DataItemDiff} 里（{@code getOps} 只作履约面编码出口），
     * 正向执行走 {@code apply}、反向走 {@code inverse}、无变化走
     * {@code isEmpty}。
     *
     * <p><b>两种规范由两个方法分别声明</b>，不再让一个方法返回两种规范、
     * 再由门面用 {@code instanceof} 运行时校验：{@link #diffDatabase} 返回
     * 数据库根级 {@link DatabaseDiff}，{@code diffDataItem} 返回通用
     * {@link DataItemDiff}。二者求的是同一个变换（数据库根也是 DataItem），
     * 但类型承诺在编译期就分开；{@code diffDataItem} 的默认实现委托
     * {@code diffDatabase} 并向上转型，实现方只写一份差分逻辑。
     *
     * <p>{@code apply(old)} 等价于 {@code next}；不得修改入参。
     */
    public interface DatabaseDiffSpec {
        /**
         * 求数据库根级 {@code old → next} 变换，返回 {@link DatabaseDiff}
         * 契约：期待根级 Diff 的调用方拿到的是编译期确定的类型。
         */
        DatabaseDiff diffDatabase(DataTypeRegistry types, DataItem old, DataItem next);

        /**
         * 求单个数据项变换，返回通用 {@link DataItemDiff} 契约：普通求值方
         * 不被迫依赖 {@link DatabaseDiff} 标记。默认委托 {@link #diffDatabase}
         * 并向上转型，实现方无需重复一份应用器。
         */
        default DataItemDiff diffDataItem(DataTypeRegistry types,
                                          DataItem old, DataItem next) {
            return diffDatabase(types, old, next);
        }
    }

    /**
     * <b>Java 门面跨语言取 Clojure 求值内核</b>：与 Clojure 编译产物同惯例，
     * 静态 {@link RT#var(String, String)} 取 {@link Var}，调用方负责先把
     * {@code top.kzre.krro.core.data} 加载进运行时。Var 实现 {@code IFn}，
     * {@code invoke} 自带「取当前绑定再调用」的 Clojure 语义，因此这里
     * 既不加载命名空间、也不 deref、更不在静态初始化时冻结根绑定。
     */
    private static final String KERNEL_NS = "top.kzre.krro.core.data";
    private static final Var DB_DIFF_SPEC = RT.var(KERNEL_NS, "db-diff-spec");
    private static final Var WRAP_DATA_ITEM_DIFF = RT.var(KERNEL_NS, "wrap-data-item-diff");

    /** Clojure ns 里 {@code db-diff-spec} 给出的实现；两方法按规范分离。 */
    private static DatabaseDiffSpec spec() {
        return (DatabaseDiffSpec) DB_DIFF_SPEC.invoke();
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
     * <p>由 {@link DatabaseDiffSpec#diffDatabase} 直接给出本契约，门面不做
     * 运行时类型校验：规范由 SPI 方法签名在编译期分开，不静默降级、不返回 null。
     */
    public static DatabaseDiff createDatabaseDiff(DataTypeRegistry types,
                                                  DataItem old, DataItem next) {
        return spec().diffDatabase(types, old, next);
    }

    /**
     * 创建「单个数据项」的变换，返回通用 {@link DataItemDiff} 契约。
     * 数据库根也是一个 {@link DataItem}，故与
     * {@link #createDatabaseDiff} 求的是同一个变换，但<b>不做数据库级
     * 类型承诺</b>：普通求值方不该被迫依赖 {@link DatabaseDiff} 标记。
     * 由 {@link DatabaseDiffSpec#diffDataItem} 给出，与根级门面走不同的
     * 内核入口。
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
     * 描述，恢复求值能力」。实现在 Clojure ns 的
     * {@code wrap-data-item-diff}，应用器用 {@code assoc} / {@code dissoc}
     * 直接构造 Clojure 持久化容器，不碰裸列表跨桥求值、不解释 ops 语义。
     *
     * <p>ops 只在<b>履约面边界</b>以列表形态出现（读盘解码产物），包装后
     * 求值侧一律走 {@code apply} / {@code inverse}，与
     * {@link DataItemDiff#getOps()} 作为「写盘编码出口」的口径对称。
     */
    public static DataItemDiff wrapDataItemDiff(DataTypeRegistry types, List<Oplog> ops) {
        return (DataItemDiff) WRAP_DATA_ITEM_DIFF.invoke(types, ops);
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
     * <b>包内装配入口，不对外暴露</b>：先查缓存，没有才从 SPI 查找并 CAS
     * 写入；CAS 输给别的线程时返回已写入的那个，保证「原子性只写入一次」
     * 且全局一致。
     *
     * <p><b>为什么要藏起来</b>：{@link DBManager} 是<b>存储层</b>，不是
     * 运行时权威。运行时的权威态在 {@link DBSession} 的共享内存态里，
     * DBManager 只负责归档与重放——它的异步消费失败在存储层之外
     * <b>没有人可以恢复</b>，而 Session 才有「重新提交 / 重试 / 换条路」的选择权，
     * 所以异步放在 {@code DBManager} 一侧最不影响系统、也最不该让用户直接
     * 碰。用户若拿到 manager 直接写，内存态、乐观锁窗口、所有权
     * {@code shared()/release()} 交接全被绕开。
     *
     * <p>因此本方法只供 {@link #createSession(Keyword)} 与同包装配 /
     * 测试基础设施使用；功能插件与用户代码一律经 Session。显式
     * {@link #install(DBManager)} 与 SPI 回退都汇到这里。
     *
     * <p><b>为什么选「Session 全权代理」而不是开放后比对日志</b>：另一个
     * 方案是让用户拿得到 manager，每次查询前比对 log，manager 的 log 少于
     * 自己就刷新内存态（git pull 式）。它不只是日志多时性能差，而是判据
     * 不充分且恢复动作不确定：日志长度是标量、不携带历史树林的顶点与边；
     * 压缩会<b>缩短日志而不改历史内容</b>，反被误判为「manager 落后」；
     * 用户绕过 Session 移动 HEAD 时长度又可能与自己相等甚至更长。要真正
     * 确认一致只能比全量 DAG，即 O(历史) 的<b>全量日志比对</b>。而发现
     * 「不一致」后，
     * 若只是正常进度差，刷新内存态会丢掉尚未提交的推进；若 manager 被
     * 用户改过 HEAD，刷新又等于承认了绕过——两种情形需要相反的动作，
     * 比对结果区分不了。因此一致性只能由构造保证：用户拿不到句柄，
     * 不存在需要检测的分叉。
     */
    static DBManager get() {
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

    /**
     * <b>登记一份 {@link DBSpec} 的装配期入口</b>：{@code createSession} 的
     * 前置条件是 {@code spec(id)} 能查到定义，用户必须能定义<b>第一个</b>
     * DBSpec；若 {@code define} 只挂在 {@link DBSession} 上就成鸡生蛋。
     *
     * <p><b>这是「Session 全权代理」唯一在 Session 之外的动作</b>：它纯内存
     * 登记、不触发 IO、不改 HEAD、不改历史，因此不构成「用户绕过 Session
     * 设置 manager 的头指针」，没有内存态与存储层分叉的风险。一经定义，
     * 后续所有操作一律经 {@link #createSession(Keyword)}。已有 Session 也能
     * 已有 Session 可经 {@link DBSession#define(DBSpec)} 转发到同一处。
     */
    public static Result<DBDefineResult> define(DBSpec spec) {
        return get().define(Objects.requireNonNull(spec, "spec"));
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
     * <p>定义由存储层的 {@code spec(id)} 查询；首次取用才触发
     * 包内装配入口的 SPI 回退，并由 Flyweight 同步取回权威态（创建即加载）。
     * Flyweight 用引用计数管理：最后一个实例
     * {@link DBSession#close()}（或被 GC 后由 phantom reaper 兜底）即释放，
     * 不永久占据内存。
     *
     * <p>已有历史的初始加载需要 ops 应用能力（权威链重放），由调用方
     * 已加载的 Clojure 求值内核提供，本类只静态取 Var 并 invoke。
     * 新 DB 尚未落盘时
     * 无链可重放，初始状态由 {@link DBManager#state(Keyword)}
     * 直接给出 seed 与指向初始快照基线的 HEAD。
     */
    public static DBSession createSession(Keyword id) {
        Objects.requireNonNull(id, "id");
        DBManager m = get();
        Result<DBSpecResult> sr = m.spec(id);
        if (!sr.isSuccess()) {
            throw new IllegalStateException("Databases: 查询 DBSpec 失败: " + id,
                    sr.getException());
        }
        DBSpec spec = sr.getValue().get().getSpec();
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
