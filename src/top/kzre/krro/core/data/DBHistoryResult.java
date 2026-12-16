package top.kzre.krro.core.data;


/**
 * <b>成功载荷的纯数据类</b>：DBHistoryResult 的成功载荷字段（由 Result 容器承载）。
 *
 * <p>由 {@link top.kzre.krro.core.util.Result} 容器直接承载：API 返回
 * {@code Result<DBHistoryResult>}，成功态经 {@code getValue()} 取到本类实例，
 * 失败态由 {@code getException()} 表达、载荷不可观测。<b>本类不包容器、
 * 不转发 isSuccess / getError</b>，三态只在容器里有一份。
 *
 * <p><b>载荷是审计信息</b>：{@link DBHistoryForest} 只给 Checkpoint /
 * Commit 拓扑与指针可靠性，不含 {@link DataDiff} 等实际业务对象。
 */
public final class DBHistoryResult {
    private final DBHistoryForest forest;

    public DBHistoryResult(DBHistoryForest forest) {
        this.forest = forest;
    }

    public DBHistoryForest getForest() { return forest; }
}
