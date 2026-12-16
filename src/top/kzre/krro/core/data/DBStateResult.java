package top.kzre.krro.core.data;

import java.util.Set;


/**
 * <b>成功载荷的纯数据类</b>：DBStateResult 的成功载荷字段（由 Result 容器承载）。
 *
 * <p>由 {@link top.kzre.krro.core.util.Result} 容器直接承载：API 返回
 * {@code Result<DBStateResult>}，成功态经 {@code getValue()} 取到本类实例，
 * 失败态由 {@code getException()} 表达、载荷不可观测。<b>本类不包容器、
 * 不转发 isSuccess / getError</b>，三态只在容器里有一份。
 */
public final class DBStateResult {
    private final DataItem state;
    private final DBSnapshotPointer head;
    private final Set<IDataOwnship> credentials;

    /**
     * <b>Kotlin 交付边界转移进来的所有权凭据</b>：{@code state} 载荷内部
     * 的裸 {@link IDataOwnship} 叶子（身份去重），由
     * {@code DBValueCodecV1.unwrapTree} 在解包遍历时零额外开销收集。
     * Session 的初始内存态账本据此登记，seed / 读盘产生的实例才有归还点。
     */
    public DBStateResult(DataItem state, DBSnapshotPointer head,
                         Set<IDataOwnship> credentials) {
        this.state = state;
        this.head = head;
        this.credentials = credentials == null
                ? DataOwnship.newSet() : DataOwnship.newSet(credentials);
    }

    /** 无凭据载荷的便捷构造（如纯标量 / 空 seed 的测试夹具）。 */
    public DBStateResult(DataItem state, DBSnapshotPointer head) {
        this(state, head, null);
    }

    public DataItem getState() { return state; }
    public DBSnapshotPointer getHead() { return head; }
    public Set<IDataOwnship> getCredentials() { return credentials; }
}
