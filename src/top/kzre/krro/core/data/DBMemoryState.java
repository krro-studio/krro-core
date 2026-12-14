package top.kzre.krro.core.data;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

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

    public DBMemoryState(DataItem current, DBSnapshotPointer pointer,
                         Map<DBSnapshotPointer, DataDiff<DataItem>> transitions) {
        this.current = current;
        this.pointer = pointer;
        this.transitions = Collections.unmodifiableMap(new LinkedHashMap<>(transitions));
    }

    /** 初始态：以权威态与可靠 HEAD 指针构造，手中不持有任何 diff。 */
    public static DBMemoryState initial(DataItem current, DBSnapshotPointer pointer) {
        return new DBMemoryState(current, pointer,
                Collections.<DBSnapshotPointer, DataDiff<DataItem>>emptyMap());
    }

    public DataItem getCurrent() { return current; }
    public DBSnapshotPointer getPointer() { return pointer; }

    /** 手中持有的到 target 的 diff；没有返回 null，由 Session 向 DBManager 查。 */
    public DataDiff<DataItem> diffTo(DBSnapshotPointer target) {
        return transitions.get(target);
    }

    public boolean reachable(DBSnapshotPointer target) { return transitions.containsKey(target); }

    public Map<DBSnapshotPointer, DataDiff<DataItem>> getTransitions() { return transitions; }

    /** 派生新内存态：指针、当前状态、手中的 diff 集合整体替换，不改写入参。 */
    public DBMemoryState at(DataItem newCurrent, DBSnapshotPointer newPointer,
                            Map<DBSnapshotPointer, DataDiff<DataItem>> newTransitions) {
        return new DBMemoryState(newCurrent, newPointer, newTransitions);
    }

    /** 只升级指针（异步刷盘拿到 sha 后把内存指针升级为可靠指针）。 */
    public DBMemoryState withPointer(DBSnapshotPointer newPointer) {
        return new DBMemoryState(current, newPointer, transitions);
    }
}
