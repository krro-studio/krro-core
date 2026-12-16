package top.kzre.krro.core.data;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Flyweight 共享的内存态：不可变，整体由 CAS 替换。
 *
 * <p><b>只管两样</b>：当前状态 {@code current}，以及从当前指针出发、手里已经
 * 持有的 {@link DataDiff} 双向 apply 能力（{@code transitions}）。
 * <b>不持有 checkpoint 根值</b>（那会造成双倍内存占用）、<b>不持有裸
 * version</b>（定位改用显式 {@link DBSnapshotPointer}）、不持有历史树林
 * （归 {@link DBManager}）。
 *
 * <p>定位用 {@link #getPointer()}：它是乐观锁的 CAS 期望，也是「用户读的是
 * 哪个状态」的唯一凭据。无 sha 时 {@link DBSnapshotPointer#isReliable()} 为
 * false，表示这只是内存态指针。
 *
 * <p><b>所有权账本</b>：{@link #getCredentials()} 是本内存态观测到的
 * {@link IDataOwnship} 凭据集合（身份去重），只由「ops 边界 / 读盘解包 /
 * transitions 缓存」登记，绝不递归值树。内存态整体由 CAS 替换，账本随
 * 之替换；{@link DBFlyweight#compareAndSet} 成功后对
 * {@code 旧账本 − 新账本} 统一 {@code release()}，于是 diff 完丢弃的
 * INSTANCE、缓存淘汰 / jump 替换掉的 IDiff 都落在同一个释放点。
 *
 * <p>{@code transitions} 的 value 语义为「从本状态到该邻居的
 * {@link DataDiff}」：{@code apply} 前进、{@code undo} 回退。查不到时
 * {@link #diffTo} 返回 null，由 Session 显式向 DBManager 查询——
 * 「无法通过 Diff 到达的状态显式查权威态、没持有的 Diff 从 DBManager 查」
 * 的判定就落在这里。
 */
public final class DBMemoryState {
    private final DataItem current;
    private final DBSnapshotPointer pointer;
    private final Map<DBSnapshotPointer, DataDiff<DataItem>> transitions;
    private final Set<IDataOwnship> credentials;

    public DBMemoryState(DataItem current, DBSnapshotPointer pointer,
                         Map<DBSnapshotPointer, DataDiff<DataItem>> transitions) {
        this(current, pointer, transitions, DataOwnship.newSet());
    }

    public DBMemoryState(DataItem current, DBSnapshotPointer pointer,
                         Map<DBSnapshotPointer, DataDiff<DataItem>> transitions,
                         Set<IDataOwnship> credentials) {
        this.current = current;
        this.pointer = pointer;
        this.transitions = Collections.unmodifiableMap(new LinkedHashMap<>(transitions));
        this.credentials = credentials == null
                ? DataOwnship.newSet() : DataOwnship.newSet(credentials);
    }

    /**
     * 初始态：以权威态与可靠 HEAD 指针构造，手中不持有任何 diff。
     * 所有权账本只登记<b>顶层</b> INSTANCE 凭据（O(1) 分派，不递归值树）——
     * seed / 读盘交付边界转移进来的那份由此归 session 持有。
     */
    public static DBMemoryState initial(DataItem current, DBSnapshotPointer pointer) {
        return initial(current, pointer, DataOwnship.credentialsOf(current));
    }

    /**
     * 初始态（带交付边界收集的凭据）：{@code credentials} 由 DBManager 的
     * Kotlin 解包遍历零开销给出，seed / 读盘转移进来的裸实例由此归 session
     * 持有；否则 diff 丢弃这批实例时账本里查不到，计数永远回不到零。
     */
    public static DBMemoryState initial(DataItem current, DBSnapshotPointer pointer,
                                        Set<IDataOwnship> credentials) {
        return new DBMemoryState(current, pointer,
                Collections.<DBSnapshotPointer, DataDiff<DataItem>>emptyMap(),
                credentials);
    }

    public DataItem getCurrent() { return current; }
    public DBSnapshotPointer getPointer() { return pointer; }

    /** 手中持有的到 target 的 diff；没有返回 null，由 Session 向 DBManager 查。 */
    public DataDiff<DataItem> diffTo(DBSnapshotPointer target) {
        return transitions.get(target);
    }

    public boolean reachable(DBSnapshotPointer target) { return transitions.containsKey(target); }

    public Map<DBSnapshotPointer, DataDiff<DataItem>> getTransitions() { return transitions; }

    /** 本内存态观测到的所有权凭据（不可变视图，身份去重）。 */
    public Set<IDataOwnship> getCredentials() {
        return Collections.unmodifiableSet(credentials);
    }

    /** 派生新内存态：指针、当前状态、手中的 diff 集合整体替换，不改写入参。 */
    public DBMemoryState at(DataItem newCurrent, DBSnapshotPointer newPointer,
                            Map<DBSnapshotPointer, DataDiff<DataItem>> newTransitions) {
        return new DBMemoryState(newCurrent, newPointer, newTransitions, credentials);
    }

    /** 派生新内存态并同步更新所有权账本（CAS 替换时差集由 Flyweight 归还）。 */
    public DBMemoryState at(DataItem newCurrent, DBSnapshotPointer newPointer,
                            Map<DBSnapshotPointer, DataDiff<DataItem>> newTransitions,
                            Set<IDataOwnship> newCredentials) {
        return new DBMemoryState(newCurrent, newPointer, newTransitions, newCredentials);
    }

    /** 只升级指针（异步刷盘拿到 sha 后把内存指针升级为可靠指针）。 */
    public DBMemoryState withPointer(DBSnapshotPointer newPointer) {
        // 只换指针：所有权账本原样保留（指针升级不丢弃任何凭据）
        return new DBMemoryState(current, newPointer, transitions, credentials);
    }
}
