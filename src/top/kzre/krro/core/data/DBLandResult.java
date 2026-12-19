package top.kzre.krro.core.data;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <b>{@link DBManager#land} 成功载荷</b>：在指定 parent 上写一次新提交并
 * 把当前身份 Ref 指向它。
 *
 * <p>统一三处落地：C 段 merge（parent = 当前 HEAD）/ 协作 rebase 落地
 * （parent = 远程位置）/ 决议落地（parent = 远程位置、ops = 状态差）。
 * 单 parent，不引入双 parent / branch 抽象；ops 属历史搬运，不 shared、
 * 不 release —— manager 侧唯一释放点仍是 {@code commit}。
 *
 * <p><b>旧→新位置映射落 {@link #getOldToNew()}，不进 COMPACT 日志</b>：
 * A 段核查已否决「给日志补映射字段」，日志只审计、不参与定序。
 */
public final class DBLandResult {
    private final DBSnapshotPointer newCommit;
    private final DBSnapshotPointer parent;
    private final DBSnapshotPointer refPosition;
    private final Map<DBSnapshotPointer, DBSnapshotPointer> oldToNew;
    private final DBLog log;

    public DBLandResult(DBSnapshotPointer newCommit, DBSnapshotPointer parent,
                        DBSnapshotPointer refPosition,
                        Map<DBSnapshotPointer, DBSnapshotPointer> oldToNew, DBLog log) {
        this.newCommit = newCommit;
        this.parent = parent;
        this.refPosition = refPosition;
        this.oldToNew = Collections.unmodifiableMap(new LinkedHashMap<>(
                oldToNew == null
                        ? Collections.<DBSnapshotPointer, DBSnapshotPointer>emptyMap() : oldToNew));
        this.log = log;
    }

    public DBSnapshotPointer getNewCommit() { return newCommit; }
    /** 允许不在 HEAD 链上；与 commit 的 parent 约束根本不同。 */
    public DBSnapshotPointer getParent() { return parent; }
    public DBSnapshotPointer getRefPosition() { return refPosition; }
    public Map<DBSnapshotPointer, DBSnapshotPointer> getOldToNew() { return oldToNew; }
    public DBLog getLog() { return log; }
}
