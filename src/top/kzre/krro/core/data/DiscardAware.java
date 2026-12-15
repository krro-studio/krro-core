package top.kzre.krro.core.data;

/**
 * 当 Diff 或者 INSTANCE 丢弃时候执行。
 * <br>
 * 当两个discard 钩子都被执行时候，数据项将彻底被丢第，无法观测，实例可以放心释放资源
 */
public interface DiscardAware {
   default void onDiscard(DBSession session){

   }

   default void onDiscard(DBManager manager){

   }
}
