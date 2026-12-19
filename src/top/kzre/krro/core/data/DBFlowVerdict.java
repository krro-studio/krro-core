package top.kzre.krro.core.data;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * <b>协作分流的判定枚举</b>：只读判据层（拓扑 + sha / net / 分组 /
 * 快进）给出的结论值，与恢复层 {@link DBCorruptReason}（九值、异常瘦、
 * 早退通知）分开，不混用。
 *
 * <p>判定只表达「图上能不能拼成一条链」，不表达内容是否成立——内容
 * 破坏归上层领域逻辑（依赖图不得回潮）。
 */
public enum DBFlowVerdict {
    /** 本地位置是远程位置的祖先：进度前进，纯指针移动即可。 */
    FAST_FORWARD,
    /** 两分支净变换落在不相交语义块：可并行合并（自动落地）。 */
    DISJOINT,
    /** 两分支净变换落在相交语义块：外部化挂起，等待决议。 */
    INTERSECTING,
    /** 挂起态：DB 内部零原语调用，材料已交付外部。 */
    SUSPENDED,
    /** 已由 {@code land} 落成一次新 COMMIT 并指向它。 */
    LANDED,
    /** 放弃本地进度，直接沿用远程进度（纯指针移动）。 */
    ABANDONED,
    /** push 反向快进成立。 */
    PUSHED,
    /** 非快进 / lease 漂移 / 其它可判定拒绝。 */
    REJECTED;

    /** 全部判定值，供自检与门面分流表核对。 */
    public static Set<DBFlowVerdict> all() {
        Set<DBFlowVerdict> s = new LinkedHashSet<>();
        Collections.addAll(s, values());
        return Collections.unmodifiableSet(s);
    }
}
