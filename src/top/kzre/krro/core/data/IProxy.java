package top.kzre.krro.core.data;

/**
 * 磁盘延迟加载代理，表示尚未物化的 IDataType 实例。
 *
 * <p>引擎仅在 diff 与 apply 阶段调用 {@link #materialize()}；判定与
 * 取值统一经 {@link Databases#isProxy(Object)} / {@link Databases#realize(Object)}
 * 两个静态方法，不再走 Clojure 协议或函数；SPI 经 RT.var 注入。
 *
 * <p>{@code materialize()} 幂等：可重复调用且返回等价实例。是否缓存、
 * 缓存粒度与失效由注入的实现决定；调用方不得把物化结果回填到
 * {@link DataItem}，否则引用项判据失效。
 *
 * @param <T> 物化后得到的实例类型
 */
public interface IProxy<T> {
    T materialize();

    /**
     * 虚拟代理必须携带观测点,构造时候，由 DBManager 填充。
     */
    default DBSnapshotPointer pointer() {
        return null;
    }
}
