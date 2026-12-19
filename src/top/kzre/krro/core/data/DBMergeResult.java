package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * <b>C 段合并成功载荷</b>：独立于 {@link DBCompactResult} /
 * {@link DBRecoverResult} / {@link DBPurgeResult}——合并不进 1..9 压缩序号，
 * 也不属于恢复层装配窗口或创建后运维。
 *
 * <p>纯数据类，三态只在 {@code Result} 容器里；失败态载荷一律不可观测。
 * 「合并了两支」这个事实由 {@link #getLog()} 的
 * {@link DBLog.Kind#COMPACT} 承载（角色等同 git reflog），不写第二条日志，
 * 也不在 {@link DBCommitNode} 上加"融合过"标记。
 */
public final class DBMergeResult {
    private final DBSnapshotPointer newCommit;
    private final DBSnapshotPointer current;
    private final DBSnapshotPointer other;
    private final Set<Keyword> participatingGroups;
    private final DBLog log;

    public DBMergeResult(DBSnapshotPointer newCommit, DBSnapshotPointer current,
                         DBSnapshotPointer other, Set<Keyword> participatingGroups,
                         DBLog log) {
        this.newCommit = newCommit;
        this.current = current;
        this.other = other;
        this.participatingGroups = Collections.unmodifiableSet(
                new LinkedHashSet<>(participatingGroups == null
                        ? Collections.<Keyword>emptySet() : participatingGroups));
        this.log = log;
    }

    /** 合并落成的新 COMMIT 位置，也是推进后的当前身份 HEAD。 */
    public DBSnapshotPointer getNewCommit() { return newCommit; }

    public DBSnapshotPointer getCurrent() { return current; }

    /** 另一支的位置；仍作为旁支保留、不即时删。 */
    public DBSnapshotPointer getOther() { return other; }

    /** 两条净变换涉及的语义块组 id 集合。 */
    public Set<Keyword> getParticipatingGroups() { return participatingGroups; }

    public DBLog getLog() { return log; }
}
