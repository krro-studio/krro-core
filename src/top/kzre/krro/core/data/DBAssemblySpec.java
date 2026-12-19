package top.kzre.krro.core.data;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * <b>S2-b / {@code specs(dbid)} 的只读规格快照</b>：对应 {@code git config}
 * 里 {@code pull.rebase} / {@code fetch.prune} 那一层「这次装配按什么规则跑」。
 *
 * <p><b>实例级、只读、不可变</b>：查的是 {@link DBWorkspace} 持有的
 * {@link DBLocal} 规格，不引进程级全局；调整仍走装配口
 * {@code DBCollab.setPolicy} / {@code setRefSpec}，<b>不给任何动作加
 * policy / refId 参数</b>，当前身份仍是本地 DB 全局状态、不显式声明。
 * 此前「运行时可查改」的「改」按此收窄为<b>可查不可调</b>。
 *
 * <p>{@link #getAdmits()} 是准入表快照（动作名 → 是否准入），由共享判据
 * {@link DBCollabRules#admits} 对六个组合动作逐个求出；客户端 SDK 执行与
 * 服务器责任接口校验共用同一套判据，不各写一份。
 *
 * <p>纯数据类、不内嵌 {@code Result}、不持有句柄、不写盘、不产凭据。
 */
public final class DBAssemblySpec {
    private final DBCollabPolicy policy;
    private final DBRefSpec refSpec;
    private final DBFetchSpec defaultFetchSpec;
    private final Map<String, Boolean> admits;

    public DBAssemblySpec(DBCollabPolicy policy, DBRefSpec refSpec,
                          DBFetchSpec defaultFetchSpec, Map<String, Boolean> admits) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.refSpec = Objects.requireNonNull(refSpec, "refSpec");
        this.defaultFetchSpec = Objects.requireNonNull(defaultFetchSpec, "defaultFetchSpec");
        this.admits = Collections.unmodifiableMap(new LinkedHashMap<>(
                admits == null ? Collections.<String, Boolean>emptyMap() : admits));
    }

    public DBCollabPolicy getPolicy() { return policy; }
    public DBRefSpec getRefSpec() { return refSpec; }
    /** 默认规格快照；{@link DBFetchSpec} 未覆写 equals，按字段读，不做引用比较。 */
    public DBFetchSpec getDefaultFetchSpec() { return defaultFetchSpec; }
    /** 六个组合动作的准入快照；缺键视为未登记。 */
    public Map<String, Boolean> getAdmits() { return admits; }
}
