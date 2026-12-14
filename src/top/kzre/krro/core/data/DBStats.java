package top.kzre.krro.core.data;

/**
 * 迁移统计：供 {@link DBSession} 决策「从当前状态经 diff 序列转移」还是
 * 「从某个选定的 Checkpoint 同步查权威态更合适」。
 *
 * <p><b>决策的矛盾（本类存在的理由）</b>：两条路径的代价恰好互补，没有一方
 * 无条件占优——
 * <ul>
 *   <li><b>从当前状态转移</b>：要沿 {@code from → to} 应用完整 diff 序列，
 *       diff 数据长（{@code steps} 大、{@code blobBytes} 大），但<b>不需要
 *       整体取一次 Checkpoint</b>，没有全量读取开销。</li>
 *   <li><b>从选定的 Checkpoint 转移</b>：<b>必须整块取一次 Checkpoint</b>
 *       （{@code checkpointBytes} 的全量读 / 重建），但之后到达目标所需的
 *       diff 可能很短（{@code checkpointSteps} 小）。</li>
 * </ul>
 * 所以 {@link DBManager#stats} 要把两组代价都量化出来，让 Session 按当前
 * 数据分布选路；只看步数或只看 blob 大小都会选错。
 *
 * <p>普通不可变值类，DB 前缀、顶层文件；不含任何 AOF 内部形态，不含裸集合。
 */
public final class DBStats {

    /** 每步的固定权重，把"步数"折算到与字节同一量级，便于代价比较。 */
    public static final long STEP_WEIGHT = 1024L;

    /** from → to 之间需要应用的 diff 步数（当前状态路径的长度）。 */
    private final long steps;
    /** 这些 diff 涉及的 blob 字节总量（未物化时也可由权威侧统计）。 */
    private final long blobBytes;
    /** 从选定 Checkpoint 同步重建所需的 commit 步数（可能很短）。 */
    private final long checkpointSteps;
    /** 整块取一次 Checkpoint 的字节量：Checkpoint 路径的固定全量开销。 */
    private final long checkpointBytes;
    /** 树林里可用的 Checkpoint 数。 */
    private final long checkpointCount;

    public DBStats(long steps, long blobBytes, long checkpointSteps,
                   long checkpointBytes, long checkpointCount) {
        this.steps = steps;
        this.blobBytes = blobBytes;
        this.checkpointSteps = checkpointSteps;
        this.checkpointBytes = checkpointBytes;
        this.checkpointCount = checkpointCount;
    }

    public long getSteps() { return steps; }
    public long getBlobBytes() { return blobBytes; }
    public long getCheckpointSteps() { return checkpointSteps; }
    public long getCheckpointBytes() { return checkpointBytes; }
    public long getCheckpointCount() { return checkpointCount; }

    /** 当前状态经 diff 迁移的估算代价（步数折算 + diff 涉及的 blob 字节）。 */
    public long diffCost() { return steps * STEP_WEIGHT + blobBytes; }

    /** 从 Checkpoint 转移的估算代价（整块 Checkpoint + 之后较短的 diff）。 */
    public long checkpointCost() { return checkpointBytes + checkpointSteps * STEP_WEIGHT; }

    /**
     * 默认决策（只是启发式，Session 可取四个字段自行覆写阈值）：
     * Checkpoint 路径估算代价更低时选它，否则走当前状态的 diff 迁移。
     * 即承认上面的矛盾——diff 长但省全量读，Checkpoint 必全量读但 diff 短。
     */
    public boolean preferCheckpoint() {
        return checkpointCost() < diffCost();
    }
}
