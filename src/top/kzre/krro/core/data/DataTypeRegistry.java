package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.*;

/**
 * IDataType 的双索引注册表。
 *
 * <p>{@link #typeFor(Object)} 按实例的 class 查，供 Clojure 引擎的
 * {@code data-type-for} 使用（O(1)）；{@link #getType(Keyword)} 按
 * {@link IDataType#typeKey()} 查，供 Kotlin 侧按 AOF 里的类型标识找回处理器。
 * 未命中直接返回 null，与「拿不到结果返回 null / 抛异常」的口径相容，
 * 不静默降级。
 *
 * <p>Clojure 侧 {@code Database} 的 {@code :data-types} 直接持有本实例，
 * 不再自建 map，保证两侧对同一批 IDataType 有同一份索引。
 */
public final class DataTypeRegistry {
    private final Map<Keyword, IDataType<?>> dataTypeMap = new HashMap<>();
    private final Map<Class<?>, IDataType<?>> classTypeMap = new HashMap<>();

    public DataTypeRegistry(List<IDataType<?>> types) {
        for (IDataType<?> dataType : types) {
            dataTypeMap.put(dataType.typeKey(), dataType);
            classTypeMap.put(dataType.typeClass(), dataType);
        }
    }

    public IDataType<?> getType(Keyword key) {
        return dataTypeMap.get(key);
    }

    public IDataType<?> typeFor(Object obj) {
        return classTypeMap.get(obj.getClass());
    }
}
