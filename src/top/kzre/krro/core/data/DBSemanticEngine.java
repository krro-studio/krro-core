package top.kzre.krro.core.data;

import clojure.lang.Keyword;

/**
 * 语义分割引擎：随 {@link DBSpec} 装配，<b>一个 DBSpec 一个引擎</b>。
 *
 * <p><b>唯一能力</b>是 {@link #partition(DataItem)}：吃整棵顶层值树，给出
 * 「路径前缀集合 → 组」的一个划分。语义块是<b>路径级</b>的事，不是实例
 * 内部——实例／IProxy 是叶子数据，只声明 {@link IDataType#foldable()}；
 * 组内分割由类型自己承担。引擎必须认识整个 DB 的路径空间，因此是独立
 * 接口，不是 {@code IDataType} 的能力；语义分割不是唯一的，看项目工作流
 * （按职能分组 / 按对象分组 / 静态路径模式退化特例）。
 *
 * <p><b>纯函数约束</b>：无状态、无 IO、无时钟 / 随机，同一值树必得同一
 * 划分，不改入参。远程两端挂同一引擎才能按组比对。分组是<b>乐观边界</b>：
 * 只回答「哪些路径可以并行」，不回答「合起来内容是否成立」；跨块的内容
 * 依赖由上层领域逻辑（编辑权限、工作流约定、领域校验、可适配 resolve）
 * 管理，内核不预判、不感知，也没有组间依赖图。
 *
 * <p>引擎不是压缩动作，<b>不进 1..9 序号</b>，不改变
 * {@code DBManager} / {@code DBSession} 方法面，不参与恢复层与 pull/push
 * 路由。合并时以 <b>LCA 位置的值树</b>为基准调一次，两分支共用一份划分。
 */
public interface DBSemanticEngine {

    /**
     * 按值树计算路径划分。分组结果必须是<b>一个划分</b>：不重叠、覆盖
     * 值树全部路径；违约由调用方转普通 error / {@code Result.failure}，
     * 不猜、不补分组。
     */
    DBSemanticPartition partition(DataItem valueTree);

    /**
     * 无引擎（3 参 {@link DBSpec}）时的默认：<b>整体一组</b>。
     * 仍可合并，但任何两分支都触及同一组，退化为全冲突。
     */
    DBSemanticEngine WHOLE = valueTree -> DBSemanticPartition.whole();

    /** 默认组的 groupId。 */
    Keyword WHOLE_GROUP = Keyword.intern("whole");
}
