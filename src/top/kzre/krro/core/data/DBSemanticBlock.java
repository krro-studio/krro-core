package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 一个语义块 = 组标识 + 若干路径前缀。纯数据类、不可变。
 *
 * <p>路径前缀与 {@link Oplog#getPath()} 同形态（opaque 的键序列），引擎
 * 只沿路径结构走、不进实例内部、不物化 IProxy 叶子。组 id 用
 * {@link Keyword}，与 {@link IDataType#typeKey()} 同一命名空间风格。
 */
public final class DBSemanticBlock {
    private final Keyword groupId;
    private final Set<List<Object>> pathPrefixes;

    public DBSemanticBlock(Keyword groupId, Set<List<Object>> pathPrefixes) {
        this.groupId = Objects.requireNonNull(groupId, "groupId");
        Objects.requireNonNull(pathPrefixes, "pathPrefixes");
        Set<List<Object>> copy = new LinkedHashSet<>();
        for (List<Object> p : pathPrefixes) {
            copy.add(Collections.unmodifiableList(
                    new ArrayList<>(Objects.requireNonNull(p, "path prefix"))));
        }
        this.pathPrefixes = Collections.unmodifiableSet(copy);
    }

    public Keyword getGroupId() {
        return groupId;
    }

    public Set<List<Object>> getPathPrefixes() {
        return pathPrefixes;
    }

    /** 该块是否覆盖 path：存在某个前缀是 path 的前缀（含空前缀覆盖全部）。 */
    public boolean covers(List<Object> path) {
        Objects.requireNonNull(path, "path");
        for (List<Object> pre : pathPrefixes) {
            if (pre.size() <= path.size() && path.subList(0, pre.size()).equals(pre)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof DBSemanticBlock)) return false;
        DBSemanticBlock b = (DBSemanticBlock) o;
        return groupId.equals(b.groupId) && pathPrefixes.equals(b.pathPrefixes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(groupId, pathPrefixes);
    }
}
