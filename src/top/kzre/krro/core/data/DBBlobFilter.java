package top.kzre.krro.core.data;

/**
 * <b>载荷过滤模式（S0）</b>：{@link DBFetchSpec} 的取值之一，对应 git
 * {@code --filter=blob:none} / {@code blob:limit=} / {@code tree:} 的分类。
 *
 * <p><b>S0 只接受 {@link #NONE}</b>：其余模式需要「引用已记录、字节待取」的
 * promisor 代理与惰性取能力（S3 / G3）。在那些能力落类之前，携带非
 * {@code NONE} 的规格会被门面明确拒绝，<b>不伪造「字节待取」态</b>、
 * 不静默按全量处理。
 *
 * <p>枚举只表达「载荷选择」，不参与图内拓扑 + sha 定序，不进
 * {@link DBManager} / {@link DBSession} 方法面，不新增形态序号与所有权路径。
 */
public enum DBBlobFilter {
    /** 交付最终状态引用的 blob 字节（S0 唯一可用模式）。 */
    NONE,
    /** 不交付 blob，仅记录引用；需 promisor 惰性取，S3 实施。 */
    BLOB_NONE,
    /** 只交付小于 {@link DBFetchSpec#getBlobLimit()} 的 blob；S3 实施。 */
    BLOB_LIMIT,
    /** 只交付容器骨架，不交付实例载荷；S3 实施。 */
    TREE;

    /** S0 是否可用；门面据此做准入，不猜不补。 */
    public boolean supportedInS0() { return this == NONE; }
}
