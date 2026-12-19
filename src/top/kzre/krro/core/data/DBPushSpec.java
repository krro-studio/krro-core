package top.kzre.krro.core.data;

/**
 * <b>S3：投递规格（「推什么、怎么推」的显式值对象）</b>：挂 SDK / 门面层，
 * 不进 {@link DBManager} / {@link DBSession} 方法面。
 *
 * <p>对应 git {@code push --dry-run} / {@code --atomic} /
 * {@code --force-with-lease} 的租约语义。<b>无 force 字段</b>：非快进
 * 一律拒绝、不覆盖他人工作，这是全项目的硬约束，不做成可配置项。
 *
 * <p><b>S3-a 的能力边界</b>：{@link #getLease()} 已接入判据与闭环；
 * {@code dryRun} / {@code atomic} 字段形状先落，<b>接线归 S3-b</b>，
 * 本批 {@code DBWorkspace.push} 不读取它们，不抢跑。
 *
 * <p>纯值对象，不可变、不内嵌 {@code Result}、不持有句柄、不写盘。
 */
public final class DBPushSpec {

    private final DBSnapshotPointer lease;
    private final boolean dryRun;
    private final boolean atomic;

    public DBPushSpec(DBSnapshotPointer lease, boolean dryRun, boolean atomic) {
        this.lease = lease;
        this.dryRun = dryRun;
        this.atomic = atomic;
    }

    public static DBPushSpec defaults() {
        return new DBPushSpec(null, false, false);
    }

    /** 期望远程位置（{@code --force-with-lease} 租约）；null ⇒ 不校验新鲜度。 */
    public static DBPushSpec of(DBSnapshotPointer lease) {
        return new DBPushSpec(lease, false, false);
    }

    /** S3-b：只出判据、不投递。 */
    public static DBPushSpec dryRun() {
        return new DBPushSpec(null, true, false);
    }

    public DBSnapshotPointer getLease() { return lease; }
    public boolean isDryRun() { return dryRun; }
    public boolean isAtomic() { return atomic; }
}
