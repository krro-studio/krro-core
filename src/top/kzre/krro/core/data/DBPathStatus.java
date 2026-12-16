package top.kzre.krro.core.data;

/**
 * 路径失效判据的三态答案：给定 {@code path} 与观测点指针，
 * 「从观测点到当前 HEAD 的这段迁移是否触及该路径」。
 *
 * <p><b>这是失效判据，不是值相等判定</b>。值相等必须物化两端比对，那是
 * 求值过程的事；本层只有结构元数据，因此答案是保守的：
 * {@link #CHANGED} 允许 {@code A → B → A} 这类 false positive（多付一次
 * 物化），换取 <b>false negative 为零</b>——{@link #UNCHANGED} 一定没触及。
 *
 * <p>{@link #UNKNOWN} 是<b>能力边界，不是失败</b>：观测点不可靠、跨
 * CHECKPOINT、或 DBManager 不提供该段的路径元数据时出现。它不进
 * 不套 Result 容器、不附带步数或异常：刷盘失败、参数非法、查询失败乃至
 * 内部异常统一由本态承担，调用方必须按 {@code CHANGED} 处理（重新物化），
 * 把它当成 {@code UNCHANGED} 就是静默脏数据。
 */
public enum DBPathStatus {
    /** 这段迁移一定没触及该路径：放心复用求值过程里缓存的物化值。 */
    UNCHANGED,
    /** 触及了（可能变了，也可能变回原值）：重新物化，观测点更新为当前 HEAD。 */
    CHANGED,
    /** 无法判定：同 {@link #CHANGED} 处理，禁止静默降级。 */
    UNKNOWN
}
