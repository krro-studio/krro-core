package top.kzre.krro.core.data;

/**
 * <b>领域层决议后的整棵值树</b>：{@code deliver} 的入参。
 *
 * <p>冲突解决的基本形式是二选一，但实际经常需要「参考两边用新的方式
 * 得出语义块的新状态」——这个新方式是领域层，表达在本值树的构造里。
 * 外部不碰 ops、不碰提交形状、不碰所有权；DB 自己
 * {@code diffState(远程状态, 决议状态)} 再 {@code land}。
 *
 * <p>与挂起快照同样结构共享、构造便宜；不是补丁序列。
 */
public final class DBDecision {
    private final DataItem valueTree;

    public DBDecision(DataItem valueTree) { this.valueTree = valueTree; }

    public DataItem getValueTree() { return valueTree; }
}
