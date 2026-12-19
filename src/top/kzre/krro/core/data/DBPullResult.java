package top.kzre.krro.core.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * <b>协作门面 {@code pull} 三出口统一载荷</b>：快进 / 自动落地 / 外部挂起。
 *
 * <p>纯数据类；失败态一律不可观测，由 {@code Result} 容器带内交付。
 *
 * <p><b>S1 结构化摘要</b>：{@link #getFetchSummary()}（本次信息到达的
 * {@link DBAbsorbResult}）、{@link #getHeadFrom()} / {@link #getHeadTo()}
 * 与 verdict / notices 并列补充；旧 4 参构造器委托空值，不伪造能力。
 * {@code deliver} 与 {@code abandon} 不经 fetch，摘要为 null。
 */
public final class DBPullResult {
    private final DBFlowVerdict verdict;
    private final DBSuspendTicket ticket;
    private final DBLandResult landResult;
    private final List<String> notices;
    private final DBAbsorbResult fetchSummary;
    private final DBSnapshotPointer headFrom;
    private final DBSnapshotPointer headTo;

    /** 旧 4 参构造器保留：委托空摘要。 */
    public DBPullResult(DBFlowVerdict verdict, DBSuspendTicket ticket,
                        DBLandResult landResult, List<String> notices) {
        this(verdict, ticket, landResult, notices, null, null, null);
    }

    public DBPullResult(DBFlowVerdict verdict, DBSuspendTicket ticket,
                        DBLandResult landResult, List<String> notices,
                        DBAbsorbResult fetchSummary,
                        DBSnapshotPointer headFrom, DBSnapshotPointer headTo) {
        this.verdict = verdict;
        this.ticket = ticket;
        this.landResult = landResult;
        this.notices = Collections.unmodifiableList(new ArrayList<>(
                notices == null ? Collections.<String>emptyList() : notices));
        this.fetchSummary = fetchSummary;
        this.headFrom = headFrom;
        this.headTo = headTo;
    }

    public DBFlowVerdict getVerdict() { return verdict; }
    /** 仅 INTERSECTING / SUSPENDED 出口非空。 */
    public DBSuspendTicket getTicket() { return ticket; }
    /** 仅 LANDED 出口非空。 */
    public DBLandResult getLandResult() { return landResult; }
    /** 降级事实同时走 msg/error 唯一持久出口；这里只留摘要供调用方核对。 */
    public List<String> getNotices() { return notices; }
    /** 本次 pull 的 fetch 结果摘要；仅三出口路径非空。 */
    public DBAbsorbResult getFetchSummary() { return fetchSummary; }
    /** 动作前的本地 HEAD。 */
    public DBSnapshotPointer getHeadFrom() { return headFrom; }
    /** 动作后的本地 HEAD（快进 = want；落地 = land 的 refPosition；挂起 = 原 HEAD）。 */
    public DBSnapshotPointer getHeadTo() { return headTo; }
}
