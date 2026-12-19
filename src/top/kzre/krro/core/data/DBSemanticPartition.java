package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 引擎输出的<b>一个划分</b>：若干 {@link DBSemanticBlock}，块间不重叠、
 * 合起来覆盖值树全部路径。纯数据类、不可变、只读。
 *
 * <p>分组是乐观边界：只回答「哪些路径可以并行」，不回答「合起来内容
 * 是否成立」。合并的图上冲突判据是「两分支净 ops 的组集合是否相交」，
 * 由调用方（C 段）按拓扑 + sha 定序后判定；本类不实现合并、不给
 * {@code Result}、不提供组间依赖图或内容不变式校验。
 */
public final class DBSemanticPartition {
    private final List<DBSemanticBlock> blocks;

    public DBSemanticPartition(List<DBSemanticBlock> blocks) {
        Objects.requireNonNull(blocks, "blocks");
        for (DBSemanticBlock b : blocks) Objects.requireNonNull(b, "block");
        this.blocks = Collections.unmodifiableList(new ArrayList<>(blocks));
    }

    /** 无引擎时的整体一组：空前缀覆盖值树全部路径。 */
    public static DBSemanticPartition whole() {
        Set<List<Object>> root = new LinkedHashSet<>();
        root.add(Collections.emptyList());
        return new DBSemanticPartition(Collections.singletonList(
                new DBSemanticBlock(DBSemanticEngine.WHOLE_GROUP, root)));
    }

    public List<DBSemanticBlock> getBlocks() {
        return blocks;
    }

    public Set<Keyword> groupIds() {
        Set<Keyword> ids = new LinkedHashSet<>();
        for (DBSemanticBlock b : blocks) ids.add(b.getGroupId());
        return Collections.unmodifiableSet(ids);
    }

    /**
     * path 恰属一个组；0 个或多个组覆盖都是<b>引擎违约</b>，直接抛，
     * 由调用方转普通 error / {@code Result.failure}，不猜、不补分组。
     */
    public Keyword groupOf(List<Object> path) {
        Objects.requireNonNull(path, "path");
        Keyword hit = null;
        for (DBSemanticBlock b : blocks) {
            if (b.covers(path)) {
                if (hit != null) {
                    throw new IllegalArgumentException(
                            "语义划分重叠: " + path + " 同时落在 "
                                    + hit + " 与 " + b.getGroupId());
                }
                hit = b.getGroupId();
            }
        }
        if (hit == null) {
            throw new IllegalArgumentException("语义划分未覆盖路径: " + path);
        }
        return hit;
    }

    /**
     * 只读核对划分性质：沿值树走一遍全部叶子路径，逐条 {@link #groupOf}。
     * 违约返回 false，不写值树、不产生凭据、不触发 autoPrune、不写日志。
     * 这是引擎／划分边界的校验工具，不属于 Clojure 求值内核的递归求值。
     */
    public boolean validate(DataItem valueTree) {
        if (valueTree == null) return false;
        try {
            for (List<Object> p : leafPaths(valueTree.getData())) groupOf(p);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static List<List<Object>> leafPaths(Object tree) {
        List<List<Object>> out = new ArrayList<>();
        walk(tree, new ArrayList<>(), out);
        return out;
    }

    private static void walk(Object cur, List<Object> prefix, List<List<Object>> out) {
        if (cur == null) {
            out.add(new ArrayList<>(prefix));
            return;
        }
        if (cur instanceof clojure.lang.IPersistentMap) {
            clojure.lang.IPersistentMap m = (clojure.lang.IPersistentMap) cur;
            for (Object e : m) {
                clojure.lang.IMapEntry me = (clojure.lang.IMapEntry) e;
                prefix.add(me.getKey());
                walk(me.getValue(), prefix, out);
                prefix.remove(prefix.size() - 1);
            }
            return;
        }
        if (cur instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) cur).entrySet()) {
                prefix.add(e.getKey());
                walk(e.getValue(), prefix, out);
                prefix.remove(prefix.size() - 1);
            }
            return;
        }
        if (cur instanceof List) {
            List<?> l = (List<?>) cur;
            for (int i = 0; i < l.size(); i++) {
                prefix.add(i);
                walk(l.get(i), prefix, out);
                prefix.remove(prefix.size() - 1);
            }
            return;
        }
        // 标量 / 裸类型化实例 / IProxy 叶子：值形态、原样保留，不进实例内部
        out.add(new ArrayList<>(prefix));
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof DBSemanticPartition)) return false;
        return blocks.equals(((DBSemanticPartition) o).blocks);
    }

    @Override
    public int hashCode() {
        return blocks.hashCode();
    }
}
