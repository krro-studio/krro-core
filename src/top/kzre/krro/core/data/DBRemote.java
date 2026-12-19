package top.kzre.krro.core.data;

import top.kzre.krro.core.util.Result;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * <b>远程操作责任接口 = 客户端 SDK</b>：暴露「我们对远程能做的 API」，
 * <b>执行具体逻辑</b>。
 *
 * <p><b>纯能力接口（M2-a 第三步 c4 改正）</b>：自 c2 起<b>不再 extends</b>
 * {@code DBPeer}；只声明三个领域方法，不声明句柄、不放内部类、
 * <b>不挂 static 工厂</b>。具体实现是被封装的实现细节，构造责任归 impl
 * 装配层，由 {@link DBRemoteFactory} 按 url 产出本接口对象；接口同时承担
 * 构造责任是工程上的坏味道，本接口不承担。
 *
 * <p><b>当前只做本地（同地址空间）实现</b>：远程就是另一个 url 的本地仓库，
 * impl 侧具体类私有持有 {@link DBServer}（服务器责任接口，<b>用于校验</b>），
 * 三方法直连得出领域结果。真远程需要传输层（{@code DBTransport} 这一层
 * 术语），那是后续阶段**另外一个实现**，本阶段不铺开、不预留句柄、不在
 * SDK 接口上留真远程痕迹。
 *
 * <p><b>执行 vs 校验、共享领域知识</b>：本 SDK 与 {@code DBServer} 共用
 * {@link DBCollabRules} 一套判据与规格——have 摘要、祖先闭包差集、sha
 * 双口径、fast-forward / 反向快进、净变换融并、一份 partition 切组。差别
 * 只在用途：本接口用它决定 want / 组请求与 bundle / 分流 / 落地，
 * {@code DBServer} 用它校验 prerequisites 命中、bundle 逐项 sha 与 ref
 * 更新准入。同一条历史链两端不会给出不同判定。
 *
 * <p><b>位置边界</b>：远程上的 {@link DBManager} 是那个仓库自己的本地原语
 * 层，由 {@code DBServer} 在对端地址空间持有；本 SDK 不直接操作它
 * （<b>不暴露对端原语层</b>）。接收（push 的实际落盘）归
 * {@code DBServer.receive} 在对端完成：反向 fetch + fast-forward ref 更新，
 * 非快进即拒绝、不引入 force。
 *
 * <p>用户经 {@link DBWorkspace} 只看本接口与上层操作，看不到具体实现；
 * 两端跑同一套装配代码、各持各的 manager，差别只在
 * {@link DBCollabPolicy} 规格——一体两面。
 */
public interface DBRemote {

    /** 对端发布的 LOCAL 具名身份（领域结果）。 */
    Map<DBRefId, DBSnapshotPointer> refs();

    /** want/have 祖先闭包差集：从 want 回溯到命中任一 have 即止，不拉旁支。 */
    Set<DBSnapshotPointer> negotiate(DBSnapshotPointer want, Set<String> haveDigest);

    /** 由对端仓库组出的 {@link DBBundle}：含 prerequisites、节点、blob、声明视图。 */
    DBBundle fetch(Set<DBSnapshotPointer> missing);

    // ─────────────────── S0：按规格的重载 ───────────────────

    /**
     * <b>S1：会话级无状态协商（唯一新抽象）</b>。返回显式 {@link DBFetchPlan}，
     * boundary / declared / 精确字节都随 plan 走，不落在实现的可变字段里。
     * 对应 git {@code upload-pack} 把 negotiation state 放在会话而非仓库：
     * 两次调用各得独立 plan，交错协商不串味。
     *
     * <p>非 {@link DBBlobFilter#NONE} 明确抛异常：S0/S1 不伪造 promisor 的
     * 「字节待取」态。
     */
    DBFetchPlan negotiatePlan(DBFetchSpec spec, Set<String> haveDigest);

    /**
     * <b>S1：按会话 plan 组包</b>。默认只把 plan 的 missing 投影给旧签名，
     * 不伪造 boundary（旧签名本来就给不出）；本地同地址空间实现必须覆写
     * 本方法直连自己的 {@code DBServer.bundle(plan, spec)}，才能把
     * {@link DBFetchPlan#getBoundary()} / {@link DBFetchPlan#getDeclared()}
     * 精确随包交付。
     */
    default DBBundle fetch(DBFetchPlan plan, DBFetchSpec spec) {
        Objects.requireNonNull(plan, "plan");
        return fetch(new java.util.LinkedHashSet<>(plan.getMissing()),
                spec == null ? plan.getSpec() : spec);
    }

    /**
     * <b>S0：按 {@link DBFetchSpec} 协商</b>，S1 起降为<b>投影</b>：
     * 只返回 {@code negotiatePlan(...).getMissing()}。{@code want} 是
     * <b>对端身份选择</b>，由 plan 的抽象实现解析；{@code null} 表示当前
     * 身份（{@code DEFAULT}）。
     *
     * <p><b>委托方向</b>：plan 是超集、missing 是投影，故以 plan 为主；
     * {@code DBFetchSpec} 是纯值对象、只装身份不装位置，旧按位置签名
     * 仍无法反向转成规格，保留不动。
     */
    default Set<DBSnapshotPointer> negotiate(DBFetchSpec spec, Set<String> haveDigest) {
        return new java.util.LinkedHashSet<>(
                negotiatePlan(Objects.requireNonNull(spec, "spec"), haveDigest).getMissing());
    }

    /**
     * <b>S0：按规格组包</b>。默认委托旧抽象；本地同地址空间实现覆写它，
     * 把 {@code spec} 交给自己的 {@code DBServer} 决定载荷选择（G2）。
     */
    default DBBundle fetch(Set<DBSnapshotPointer> missing, DBFetchSpec spec) {
        Objects.requireNonNull(spec, "spec");
        return fetch(missing);
    }

    // ─────────────────── S3-a：投递闭环（唯一新抽象能力） ───────────────────

    /**
     * <b>S3-a / {@code send-pack} ↔ {@code receive-pack} 的对偶</b>：把
     * 客户端组出的 {@link DBBundle} 交给对端，返回服务器侧
     * {@code DBServer.receive} 的校验 + absorb 结果。
     *
     * <p><b>校验责任仍在服务器</b>：本方法只负责「送」，prerequisites 命中、
     * quarantine 逐项 sha、{@code Node.parent} 连通性、fast-forward 准入与
     * ref 更新全由对端地址空间的 {@code DBServer.receive} 承担。本地同地址
     * 空间实现转调私有持有的那个 {@code DBServer}；真远程实现走传输层，
     * 是后续阶段另外一个 {@code DBRemote} 实现，本阶段不铺开。
     *
     * <p>非快进即由对端拒绝、<b>不引入 force</b>；失败走
     * {@link Result#failure}，不返回半拉落盘的成功结论。
     */
    Result<DBAbsorbResult> upload(DBBundle bundle, DBSnapshotPointer want);

    /**
     * <b>S3-a：按上传 plan 从<u>客户端</u>仓库组包</b>（组包是实现的一部分）。
     * plan 是纯拓扑值对象（{@link DBCollabRules#bundleForUpload} 产出），
     * 物理字节由 impl 实现读，core 不认 codec、不认路径。
     *
     * <p>默认实现明确抛异常、<b>不伪造空字节骨架</b>；本地同地址空间实现
     * 覆写它，用本端 url 的读口（与对端 {@code DBServer} 同一个类，
     * 正是一体两面）按 plan 组包。
     */
    default DBBundle bundleForUpload(DBFetchPlan plan, DBFetchSpec spec) {
        throw new UnsupportedOperationException(
                "上传组包需 impl 装配层实现：core 不读物理字节");
    }
}
