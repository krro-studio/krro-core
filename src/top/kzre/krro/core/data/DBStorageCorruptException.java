package top.kzre.krro.core.data;

import clojure.lang.Keyword;

/**
 * <b>磁盘损坏：Session 创建不出来</b>。由 {@code Result.failure(...)} 带内
 * 交付，不向外抛；上层 {@code instanceof} 命中即读 {@link #getReason()}，
 * 走 {@code Databases.verify(dbid)} 重查全量清单，再以接受的
 * {@link DBCorruptReason} 集合调用 {@code Databases.recover}。
 *
 * <p><b>异常是瘦的</b>：只带 reason 枚举、dbid 与第一处线索。异常是早退的，
 * 有错就报、但不一定查出全部错误；<b>详细诊断报告必须额外重新查</b>
 * （{@link DBVerifyReport}），不塞进异常，也不在 {@link DBManager} 的
 * {@code Result} 之外再开第二通道。
 *
 * <p>走 {@link RuntimeException} 系，与 {@link DBFoldNonLinearException}、
 * {@link DBHeadCheckpointProtectedException} 三者平级、互不相干；
 * <b>不进</b>实现层的 I/O 故障异常体系，调用方可按类型判定。
 */
public final class DBStorageCorruptException extends RuntimeException {

    private final Keyword dbid;
    private final DBCorruptReason reason;
    private final String clue;

    public DBStorageCorruptException(Keyword dbid, DBCorruptReason reason, String clue) {
        super("磁盘损坏，无法创建 Session: " + reason + " (" + clue + ")");
        this.dbid = dbid;
        this.reason = reason;
        this.clue = clue;
    }

    public Keyword getDbid() { return dbid; }
    public DBCorruptReason getReason() { return reason; }
    /** 早退时已知的第一处线索，不构成全量诊断。 */
    public String getClue() { return clue; }
}
