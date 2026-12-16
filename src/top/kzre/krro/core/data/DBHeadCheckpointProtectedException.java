package top.kzre.krro.core.data;

/**
 * 整理的共同规则被触犯：用户指定的区域精确指向 HEAD 指针所在的 CHECKPOINT
 * 区域。此时不执行整理，由 {@code Result.failure(...)} 携带本异常返回。
 *
 * <p>顶层唯一定义、{@code DB} 前缀；是可判定的保护拒绝，调用方能与普通
 * I/O 故障区分开。
 */
public class DBHeadCheckpointProtectedException extends RuntimeException {

    private final DBSnapshotPointer head;
    private final DBSnapshotPointer specified;

    public DBHeadCheckpointProtectedException(DBSnapshotPointer head,
                                              DBSnapshotPointer specified) {
        super("HEAD 指针所在的 CHECKPOINT 区域受保护，不可作为整理目标");
        this.head = head;
        this.specified = specified;
    }

    public DBSnapshotPointer getHead() { return head; }
    public DBSnapshotPointer getSpecified() { return specified; }
}
