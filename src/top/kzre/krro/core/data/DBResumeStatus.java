package top.kzre.krro.core.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * <b>S2-b / {@code resumeStatus(dbid, token)} 的纯读诊断结果</b>：对应
 * {@code git status} 借 {@code .git/rebase-merge} 目录显示
 * rebase-in-progress 那一层「这次挂起现在还有效吗」。
 *
 * <p><b>挂起态仍在外部</b>：DB 内零状态，不知道外部有没有一次未决议的
 * 挂起；所以不给 {@link DBStatusResult} 加 {@code pending}，而是外部
 * 拿 {@link DBResumeToken} 来问。本结果纯只读、零写、不查外部缓存、
 * 不重建值树（那是 {@code resume} 的事）。
 *
 * <ul>
 *   <li>{@link #getReasons()}：{@link DBCollabRules#resumeValid} 给出的
 *       拒绝原因列表（{@code LEASE_STALE} / {@code HEAD_MOVED} /
 *       {@code MISSING_NODE:<key>} / {@code GROUPS_CHANGED}），空即有效；</li>
 *   <li>{@link #getRemoteNow()}：对端声明视图当前的对端身份位置；</li>
 *   <li>{@link #getMissingKeys()}：令牌涉及的 LCA / 远程拓扑键里、
 *       本地拓扑已不存在的那些键（纯拓扑诊断，与
 *       {@code MISSING_NODE} 原因同源）。</li>
 * </ul>
 *
 * <p>纯数据类、不可变、不内嵌 {@code Result}、不落盘、不产凭据。
 */
public final class DBResumeStatus {
    private final boolean valid;
    private final List<String> reasons;
    private final DBSnapshotPointer remoteNow;
    private final Set<String> missingKeys;

    public DBResumeStatus(boolean valid, List<String> reasons,
                          DBSnapshotPointer remoteNow, Set<String> missingKeys) {
        this.valid = valid;
        this.reasons = Collections.unmodifiableList(new ArrayList<>(
                reasons == null ? Collections.<String>emptyList() : reasons));
        this.remoteNow = remoteNow;
        this.missingKeys = Collections.unmodifiableSet(new LinkedHashSet<>(
                missingKeys == null ? Collections.<String>emptySet() : missingKeys));
    }

    /** 拒绝原因列表为空即合法重入；不扩 {@link DBFlowVerdict} 八值。 */
    public boolean isValid() { return valid; }
    public List<String> getReasons() { return reasons; }
    public DBSnapshotPointer getRemoteNow() { return remoteNow; }
    public Set<String> getMissingKeys() { return missingKeys; }
}
