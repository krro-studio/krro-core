package top.kzre.krro.core.data;

/**
 * <b>合并前置不可判定</b>：LCA 歧义、祖先链不完整、折叠段内位置无法经
 * COMPACT 日志旧→新映射解析、跨 CHECKPOINT。走 {@code Result.failure}
 * 带内交付，与 {@link DBFoldNonLinearException} /
 * {@link DBStorageCorruptException} / {@link DBHeadCheckpointProtectedException}
 * 平级，不进 I/O 故障体系。
 */
public class DBMergeUnresolvableException extends RuntimeException {
    public DBMergeUnresolvableException(String message) { super(message); }
}
