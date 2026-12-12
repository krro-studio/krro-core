package top.kzre.krro.core.data;

/**
 * 磁盘延迟加载代理，表示尚未物化的 IDataType 实例。
 *
 * <p>引擎仅在 diff 与 apply 阶段调用 {@link #materialize()}；
 * 判定用 {@code instance? IProxy}，不再走 Clojure 协议。
 *
 * @param <T> 物化后得到的实例类型
 */
public interface IProxy<T> {
    T materialize();
}
