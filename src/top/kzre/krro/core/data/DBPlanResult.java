package top.kzre.krro.core.data;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * <b>协作门面 {@code plan} 的 dry-run 只读分流载荷</b>。
 *
 * <p>在 quarantine 临时副本上判、判完丢弃：真图 / Ref / 日志 / 声明视图
 * 全不动（git {@code fetch --dry-run} / {@code ls-remote} 同口径）。
 */
public final class DBPlanResult {
    private final DBFlowVerdict verdict;
    private final Set<List<Object>> clashingPaths;
    private final DBSnapshotPointer want;
    private final Set<String> haveDigest;
    private final DBFetchPreview preview;

    /** 旧四参构造器保留：委托空预览，存量测试网零改动。 */
    public DBPlanResult(DBFlowVerdict verdict, Set<List<Object>> clashingPaths,
                        DBSnapshotPointer want, Set<String> haveDigest) {
        this(verdict, clashingPaths, want, haveDigest, DBFetchPreview.empty());
    }

    /** S0：带「将取什么」预览的完整构造器。 */
    public DBPlanResult(DBFlowVerdict verdict, Set<List<Object>> clashingPaths,
                        DBSnapshotPointer want, Set<String> haveDigest,
                        DBFetchPreview preview) {
        this.verdict = verdict;
        this.clashingPaths = Collections.unmodifiableSet(new LinkedHashSet<>(
                clashingPaths == null ? Collections.<List<Object>>emptySet() : clashingPaths));
        this.want = want;
        this.haveDigest = Collections.unmodifiableSet(new LinkedHashSet<>(
                haveDigest == null ? Collections.<String>emptySet() : haveDigest));
        this.preview = preview == null ? DBFetchPreview.empty() : preview;
    }

    public DBFlowVerdict getVerdict() { return verdict; }
    /** 相交语义块的路径，供外部领域层识别；空集表示不相交或快进。 */
    public Set<List<Object>> getClashingPaths() { return clashingPaths; }
    public DBSnapshotPointer getWant() { return want; }
    public Set<String> getHaveDigest() { return haveDigest; }
    /** dry-run 的「将取什么」；旧构造器返回空预览，不伪造能力。 */
    public DBFetchPreview getPreview() { return preview; }
}
