package top.kzre.krro.core.data;

/**
 * 数据库数据也是一个 {@link DataItem}。
 *
 * <p>本接口是 {@link DataItemDiff} 的语义标记：标明该变换作用于数据库根
 * {@link DataItem}，即「数据库通过 diff 达到下一个状态」。没有新增方法，
 * 唯一执行入口仍是 {@code apply(DataItem)}。
 *
 * <p>Clojure 逻辑内核退化为实现这两个 Diff 接口：不再把 {@code Database} /
 * {@code DiffEntry} / {@code DiffHistory} 三个 record 抬成第一等跨桥入口，
 * 也不自行维护 ops 的执行形态；它们只是 {@link IDiff} 实现者的内部计算。
 * 权威链（idx / parentIdx）、当前 tip、checkpoint 与 transforms 由
 * {@link DBManager} 从 VFS 读回，值树变换只走本接口。
 */
public interface DatabaseDiff extends DataItemDiff {
}
