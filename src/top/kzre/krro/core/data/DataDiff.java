package top.kzre.krro.core.data;

import java.util.Collection;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;

/**
 * 一对互逆变换：正向 apply 与反向 undo，自包含、可被序列化为 byte[]。
 *
 * <p>对应原 Clojure {@code (defrecord DataDiff [apply undo])}：
 * 两个字段现在都是 {@link IDiff}，本类额外提供 apply/undo 便捷方法，
 * 求值内核与应用器只需调用 {@code .apply} / {@code .undo}。
 *
 * <p><b>无变化是显式值，不是恒等变换</b>：{@link #empty()} 返回两个载荷
 * 都缺席的对象，{@link #isEmpty()} 是判据。调用方凭它走<b>零条 op</b>，
 * 空 diff 既不进 {@code Oplog}、也不进 {@code DBDiffSequence} 之类的序列，
 * 因此 {@code apply} / {@code undo} 不会被调用、<b>也不透传参数</b>。
 * {@link #create} 反过来用 {@code requireNonNull} 强制两个载荷非空，
 * 不存在「一个载荷为 null」的中间态。
 *
 * <p><b>对象身份约束</b>：若让空 diff 也执行一次恒等变换（透传参数），
 * 等于把数据项当作可任意替换的值，要求它<b>没有对象身份</b>——那它
 * 既无从持有非 JVM 托管资源，也无从成为 {@link IDataOwnship} 计数契约
 * 的稳定目标。这个约束比「数据可 diff」强得多：没有对象身份的数据
 * 无法持有非托管资源。故不提供恒等透传，空 diff 只作约定值。
 * 计数归零释放时同样按对象身份归还，不按值出现次数归还。
 *
 * <p><b>IDiff 差分数据的所有权单位</b>：{@code IDataType.diff} 产出的
 * {@link IDiff} 若是 {@link IDataOwnship}，其非 JVM 托管资源随 Oplog 的
 * DIFF 载荷、{@link DBDiffSequence#getSteps()} 与
 * {@link DBMemoryState#getTransitions()} 缓存流转。复合 diff 通过
 * {@link #create(IDiff, IDiff, Collection)} 携带底层凭据，由
 * {@link DataOwnship} 统一收集 / 交接 / 归还。
 *
 * <p>{@code IDataType.diff} 算出无变化时应返回 {@link #empty()}；
 * Clojure 求值内核据此不产出 {@code Oplog/diff}，无变化表达为
 * <b>零条 op</b> 而不是一条空 DIFF op，也不进落盘序列化。
 *
 * @param <T> 被变换的实例类型
 */
public final class DataDiff<T> {

    private final IDiff<T> applyDiff;
    private final IDiff<T> undoDiff;
    /** 复合 diff 携带的底层所有权凭据（身份去重）；简单 diff 为 null。 */
    private final Set<IDataOwnship> credentials;

    private DataDiff(IDiff<T> applyDiff, IDiff<T> undoDiff,
                     Set<IDataOwnship> credentials) {
        this.applyDiff = applyDiff;
        this.undoDiff = undoDiff;
        this.credentials = credentials;
    }

    public static <V> DataDiff<V> create(IDiff<V> applyDiff, IDiff<V> undoDiff) {
        return new DataDiff<>(
                Objects.requireNonNull(applyDiff, "applyDiff"),
                Objects.requireNonNull(undoDiff, "undoDiff"), null);
    }

    /**
     * 建立<b>复合 diff</b>：apply/undo 载荷本身之外，另外携带它归并 /
     * 包装过的底层凭据。缓存与序列把多个 {@link DataDiff} 折成一个变换时
     * 用这个构造器，保证淘汰复合体时能一次归还全部底层所有权，不按
     * 出现次数重复归还。
     */
    public static <V> DataDiff<V> create(IDiff<V> applyDiff, IDiff<V> undoDiff,
                                         Collection<IDataOwnship> credentials) {
        Set<IDataOwnship> cs = credentials == null || credentials.isEmpty()
                ? null : DataOwnship.newSet();
        if (cs != null) cs.addAll(credentials);
        return new DataDiff<>(
                Objects.requireNonNull(applyDiff, "applyDiff"),
                Objects.requireNonNull(undoDiff, "undoDiff"), cs);
    }

    /** 无变化的显式表示：两个载荷都缺席，apply / undo 都是恒等变换。 */
    public static <T> DataDiff<T> empty() {
        // 三参私有构造器：凭据为 null，无变化不是所有权单位
        return new DataDiff<T>(null, null, null);
    }

    public boolean isEmpty() {
        return applyDiff == null && undoDiff == null;
    }

    public IDiff<T> applyDiff() {
        return applyDiff;
    }

    public IDiff<T> undoDiff() {
        return undoDiff;
    }

    /** 复合 diff 携带的底层凭据；不可变视图，简单 diff 为 null。 */
    public Set<IDataOwnship> getCredentials() {
        return credentials == null ? null : Collections.unmodifiableSet(credentials);
    }

    /** 正向变换；无变化时原样返回入参。 */
    public T apply(T t) {
        return applyDiff == null ? t : applyDiff.apply(t);
    }

    /** 反向变换；无变化时原样返回入参。 */
    public T undo(T t) {
        return undoDiff == null ? t : undoDiff.apply(t);
    }
}
