package top.kzre.krro.core.data;

/**
 * <b>一键清理的结果载荷</b>，独立于 {@link DBRecoverResult} /
 * {@link DBCompactResult}。
 *
 * <p>两步语义：先删所有损坏节点（完好子节点优先重连到最近完好祖先），
 * 再以全部完好 CHECKPOINT 为起点重算可达性，删掉「清理后无 CHECKPOINT
 * 溯源」的不可达 COMMIT。悬空 blob 只报告不删。
 *
 * <p>纯数据类，三态由 {@code Result} 容器表达，外层不包装。
 */
public final class DBPurgeResult {

    private final int deletedDamaged;
    private final int deletedUnreachable;
    private final int rehung;
    private final int remainingBranches;
    private final DBLog log;

    public DBPurgeResult(int deletedDamaged, int deletedUnreachable, int rehung,
                         int remainingBranches, DBLog log) {
        this.deletedDamaged = deletedDamaged;
        this.deletedUnreachable = deletedUnreachable;
        this.rehung = rehung;
        this.remainingBranches = remainingBranches;
        this.log = log;
    }

    public int getDeletedDamaged() { return deletedDamaged; }
    public int getDeletedUnreachable() { return deletedUnreachable; }
    public int getRehung() { return rehung; }
    public int getRemainingBranches() { return remainingBranches; }
    public DBLog getLog() { return log; }
}
