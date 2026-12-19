package top.kzre.krro.core.data;

/**
 * <b>已是快进</b>：{@code current ∈ ancestors(other)}，该走 D 段 pull 的
 * 「先拉后移」而不是合并。合并拒绝合并，职责归 D 段；不引入 force。
 */
public class DBMergeFastForwardException extends RuntimeException {
    public DBMergeFastForwardException(String message) { super(message); }
}
