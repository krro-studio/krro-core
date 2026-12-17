package top.kzre.krro.core.data;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * <b>显式恢复的结果载荷</b>，独立于 {@link DBCompactResult}：压缩结果与恢复
 * 结果语义不同，硬塞进压缩结果会污染「九个形态 + 独立动作」的分类。
 *
 * <p>恢复动作只重写 HEAD 指针到 {@link #getTargetPointer()} 并写一条
 * HEAD / COMPACT 审计日志，<b>不动 CHECKPOINT 基线版本、不删 COMMIT 文件</b>；
 * {@link #getSkippedCommits()} 是被跳过（损坏点及之后）的提交数，
 * {@link #getAcceptedReasons()} 是本次知情同意实际生效的原因集合。
 *
 * <p>纯数据类，三态由 {@code Result} 容器表达，外层不包装。
 */
public final class DBRecoverResult {

    private final DBSnapshotPointer oldHead;
    private final DBSnapshotPointer targetPointer;
    private final Set<DBCorruptReason> acceptedReasons;
    private final int skippedCommits;
    private final String lostSegment;
    private final DBLog log;

    public DBRecoverResult(DBSnapshotPointer oldHead, DBSnapshotPointer targetPointer,
                           Set<DBCorruptReason> acceptedReasons, int skippedCommits,
                           String lostSegment, DBLog log) {
        this.oldHead = oldHead;
        this.targetPointer = targetPointer;
        this.acceptedReasons = Collections.unmodifiableSet(new HashSet<>(acceptedReasons));
        this.skippedCommits = skippedCommits;
        this.lostSegment = lostSegment;
        this.log = log;
    }

    public DBSnapshotPointer getOldHead() { return oldHead; }
    public DBSnapshotPointer getTargetPointer() { return targetPointer; }
    public Set<DBCorruptReason> getAcceptedReasons() { return acceptedReasons; }
    public int getSkippedCommits() { return skippedCommits; }
    public String getLostSegment() { return lostSegment; }
    public DBLog getLog() { return log; }
}
