package top.kzre.krro.core.data;

/**
 * <b>磁盘损坏的原因枚举：恢复层的知情同意单位</b>。
 *
 * <p>早退通道（{@link DBStorageCorruptException} / {@code msg/error}）只带
 * 一个本枚举值与第一处线索，<b>不保证查出全部错误</b>；全量清单只由
 * {@link DBManager#verify} 的 {@link DBVerifyReport} 只读重查产出。
 *
 * <p>强制恢复时上层把「我接受的原因」以 {@code Set<DBCorruptReason>} 传给
 * {@link DBManager#recover}，由实现层重新确认当前实际诊断是它的子集
 * （TOCTOU 防护）——不允许拿泛泛的「修一下」覆盖没理解、没接受的损坏类型。
 *
 * <p>九个值按三档判定归类：
 * <ul>
 *   <li>Ⅰ 加载期自愈候选：{@link #COMMIT_CHAIN_BROKEN} /
 *       {@link #PAYLOAD_INVALID}</li>
 *   <li>Ⅱ 非致命、带病加载：{@link #AUDIT_DAMAGED} /
 *       {@link #ORPHAN_REFERENCE} / {@link #BLOB_DANGLING}</li>
 *   <li>Ⅲ 强制恢复：{@link #BASELINE_CORRUPT} /
 *       {@link #HEAD_UNLOCATABLE} / {@link #AMBIGUOUS_TOPOLOGY}</li>
 *   <li>{@link #LAYOUT_UNSUPPORTED} 进枚举以参与知情同意的表达，但
 *       {@code recover} 明确拒绝——属装配 / 迁移问题，混进恢复等于承诺
 *       codec 迁移。</li>
 * </ul>
 */
public enum DBCorruptReason {
    /** HEAD 可达链上 COMMIT 缺失 / 截断 / CRC 或 sha 坏。 */
    COMMIT_CHAIN_BROKEN,
    /** DataKind ordinal 越界、注册类型缺失、ops 形态非法。 */
    PAYLOAD_INVALID,
    /** CHECKPOINT 基线坏或全部基线坏，无重建起点。 */
    BASELINE_CORRUPT,
    /** head 文件坏 / 缺失，无法判定 HEAD。 */
    HEAD_UNLOCATABLE,
    /** idNumber 冲突、parent 成环、多个候选无法定唯一。 */
    AMBIGUOUS_TOPOLOGY,
    /** layout / codec 版本不兼容；recover 明确拒绝。 */
    LAYOUT_UNSUPPORTED,
    /** DBLog CRC 坏 / 条缺失 / 顺序断裂；不阻断加载。 */
    AUDIT_DAMAGED,
    /** 孤儿 COMMIT、树林分离残留、origin 指向不存在 COMMIT。 */
    ORPHAN_REFERENCE,
    /** 旁支 blob 缺失 / CRC 坏 / 悬空 IProxy 引用。 */
    BLOB_DANGLING
}
