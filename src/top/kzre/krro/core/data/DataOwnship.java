package top.kzre.krro.core.data;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <b>所有权凭据的收集与交接</b>：把 {@link IDataOwnship} 的
 * {@code shared()} / {@code release()} 接到两类有意义的数据上——
 * <b>IDiff 差分数据</b>与 <b>INSTANCE 实例数据</b>。
 *
 * <p><b>凭据面只有这两类</b>，其余（指针、日志、结果类、路径元数据、
 * {@link DBSnapshotPointer}）都不是所有权单位。收集<b>按对象身份</b>
 * 去重：结构共享下同一实例会出现在多个 op / 多个 path / old 与 new 两侧，
 * 计数必须按凭据算，不按出现次数算。
 *
 * <p><b>只走必经的遍历面，绝不递归值树</b>：
 * <ul>
 *   <li>Instance 凭据 = {@link Oplog} 顶层 {@link DataKind#INSTANCE} 载荷的
 *       {@code getData()}，以及读盘解包后的裸实例；值树内部的裸实例叶子
 *       由 Kotlin 编解码标准在写盘 / 读盘遍历时零开销承担，不在这里递归。</li>
 *   <li>Diff 凭据 = {@link Oplog#getDiff()} 的 {@link DataDiff} 载荷，以及
 *       {@link DBDiffSequence#getSteps()} / {@link DBMemoryState#getTransitions()}
 *       里缓存的 {@link DataDiff}。</li>
 * </ul>
 *
 * <p>用法：{@link #credentialsOf(Object)} 得到身份去重的集合，
 * {@link #sharedAll(Collection)} 只在向 {@link DBManager} 提交的同步交接点
 * 调用一次，{@link #releaseAll(Collection)} 在各释放点调用；{@link #minus}
 * 求「旧态有、新态没有」的差集，供 diff 丢弃与缓存淘汰点使用。
 */
public final class DataOwnship {

    private DataOwnship() {}

    /** 身份去重的凭据集合：同一对象只算一份持有者。 */
    public static Set<IDataOwnship> newSet() {
        return Collections.newSetFromMap(new IdentityHashMap<IDataOwnship, Boolean>());
    }

    /** 拷贝一份身份判据的凭据集合，供不可变内存态整体替换账本。 */
    public static Set<IDataOwnship> newSet(Collection<IDataOwnship> from) {
        Set<IDataOwnship> out = newSet();
        if (from != null) out.addAll(from);
        return out;
    }

    /**
     * 收集 {@code x} 里的所有权凭据。识别：
     * {@link IDataOwnship} 自身、{@link DataItem} 的 INSTANCE 载荷、
     * {@link Oplog}（old/new + diff 载荷）、{@link DataDiff}（apply/undo 载荷
     * 或它携带的底层凭据）、以及 ops / steps / transitions 这类必经集合。
     * 不递归 Clojure 持久化值树容器。
     */
    public static Set<IDataOwnship> credentialsOf(Object x) {
        Set<IDataOwnship> out = newSet();
        collect(x, out);
        return out;
    }

    private static void collect(Object x, Set<IDataOwnship> out) {
        if (x == null) return;
        if (x instanceof IDataOwnship) {
            out.add((IDataOwnship) x);
            return;
        }
        if (x instanceof DataItem) {
            DataItem it = (DataItem) x;
            if (it.getKind() == DataKind.INSTANCE) collect(it.getData(), out);
            return;
        }
        if (x instanceof Oplog) {
            Oplog op = (Oplog) x;
            collect(op.getOldItem(), out);
            collect(op.getNewItem(), out);
            collect(op.getDiff(), out);
            return;
        }
        if (x instanceof DataDiff) {
            DataDiff<?> d = (DataDiff<?>) x;
            if (d.isEmpty()) return;               // 无变化不是所有权单位
            Set<IDataOwnship> carried = d.getCredentials();
            if (carried != null) out.addAll(carried);
            collect(d.applyDiff(), out);
            if (d.undoDiff() != d.applyDiff()) collect(d.undoDiff(), out);
            return;
        }
        if (x instanceof Map) {
            for (Object v : ((Map<?, ?>) x).values()) collect(v, out);
            return;
        }
        if (x instanceof Iterable) {
            for (Object v : (Iterable<?>) x) collect(v, out);
        }
    }

    /** oldSide=Boolean.TRUE 只取 oldItem，FALSE 只取 newItem，null 两侧都取。 */
    public static Set<IDataOwnship> credentialsOfOps(List<Oplog> ops, Boolean oldSide) {
        Set<IDataOwnship> out = newSet();
        if (ops == null) return out;
        for (Oplog op : ops) {
            if (op == null) continue;
            if (!Boolean.FALSE.equals(oldSide)) collect(op.getOldItem(), out);
            if (!Boolean.TRUE.equals(oldSide)) collect(op.getNewItem(), out);
            if (oldSide == null) collect(op.getDiff(), out);
        }
        return out;
    }

    /** 只在向 DBManager 提交保存磁盘的同步交接点调用。 */
    public static void sharedAll(Collection<IDataOwnship> credentials) {
        for (IDataOwnship o : credentials) o.shared();
    }

    /** 释放点：归还一份持有者，归零由 {@link AbstractDataOwnship#onRelease()} 兑现。 */
    public static void releaseAll(Collection<IDataOwnship> credentials) {
        for (IDataOwnship o : credentials) o.release();
    }

    /** a 有、b 没有的凭据（身份判据）：diff 丢弃与缓存淘汰的差集。 */
    public static Set<IDataOwnship> minus(Set<IDataOwnship> a, Set<IDataOwnship> b) {
        Set<IDataOwnship> out = newSet();
        for (IDataOwnship o : a) if (!b.contains(o)) out.add(o);
        return out;
    }
}
