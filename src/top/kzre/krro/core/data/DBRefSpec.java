package top.kzre.krro.core.data;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * <b>refspec：本地具名身份 → 对端具名身份的映射</b>（M1-b，装配层规格）。
 *
 * <p>与 {@link DBCollabPolicy} 同处装配层、由 {@link DBCollab} 持有，不在
 * {@link DBManager} / {@link DBSession} 方法面，不给任何方法加身份参数。
 *
 * <p>默认 {@link #identity()} 即协作段首版定稿的「同名身份 ↔ 对端同名
 * 身份」简化：本地以哪个 {@code DBRefId} 操作是本地 DB 的全局状态、
 * 不显式声明，对端声明视图里按同名取键。可配置映射用于本地身份与托管端
 * 名字不同的场景（git refspec 的对应物），只影响<b>协作层取键</b>，
 * 不参与图内拓扑 + sha 定序。
 *
 * <p>映射是<b>取值时就地</b>的：缺失条目按 identity 处理，不做隐式创建、
 * 不改写注册表、不产生新的身份实体。
 */
public final class DBRefSpec {
    private static final DBRefSpec IDENTITY = new DBRefSpec(Collections.<DBRefId, DBRefId>emptyMap());

    private final Map<DBRefId, DBRefId> mapping;

    public DBRefSpec(Map<DBRefId, DBRefId> mapping) {
        Objects.requireNonNull(mapping, "mapping");
        for (Map.Entry<DBRefId, DBRefId> e : mapping.entrySet()) {
            Objects.requireNonNull(e.getKey(), "mapping key");
            Objects.requireNonNull(e.getValue(), "mapping value");
        }
        this.mapping = Collections.unmodifiableMap(new LinkedHashMap<>(mapping));
    }

    /** 同名身份 ↔ 对端同名身份，首版默认。 */
    public static DBRefSpec identity() { return IDENTITY; }

    /** 取对端身份；未配置映射即 identity。 */
    public DBRefId peerOf(DBRefId local) {
        Objects.requireNonNull(local, "local");
        DBRefId p = mapping.get(local);
        return p == null ? local : p;
    }

    public Map<DBRefId, DBRefId> getMapping() { return mapping; }

    public boolean isIdentity() { return mapping.isEmpty(); }
}
