package top.kzre.krro.core.data;

/**
 * <b>折叠窗口不满足线性条件</b>：段内出现分支、跨 CHECKPOINT、或 HEAD
 * 落在窗口内却不是 {@code to}。折叠是历史折叠，线性是硬条件——<b>拒绝
 * 而不是跳过</b>（「遇分支即止」是 autoPrune 的渐进语义，不属于折叠）。
 *
 * <p>由 {@code Result.failure(...)} 带内交付，不向外抛异常、不执行整理。
 * 走 {@link RuntimeException} 系，<b>不进</b>实现层的 I/O 故障异常体系：
 * 与 I/O 故障区分；也与共同规则 2 的
 * {@link DBHeadCheckpointProtectedException}、恢复层的磁盘损坏异常平级、
 * 互不相干，调用方可按类型判定。
 */
public final class DBFoldNonLinearException extends RuntimeException {

    public DBFoldNonLinearException(String reason) {
        super(reason);
    }
}
