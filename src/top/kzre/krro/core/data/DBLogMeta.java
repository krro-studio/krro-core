package top.kzre.krro.core.data;

/**
 * <b>审计元信息的参数类</b>：{@link DBManager#commit} 与
 * {@link DBManager#checkpoint} 的额外参数，用来传 {@code message} /
 * {@code email} / {@code username} 这类额外元信息。
 *
 * <p>它不是变换 spec：只承载审计身份字段，不表达操作形态、不参与任何重建或
 * 一致性判定，因此与「一种形态一个方法、不用 spec 参数」的整理约定不冲突。
 * DBManager 收到本参数后按 {@link DBLog} V1 规格生成对应 {@link DBLog.Kind}
 * 的审计记录，编进同一条 AOF 物理记录（共享整条 CRC），并在操作成功时由
 * 结果类的 {@code getLog()} 返回该 {@link DBLog}。
 *
 * <p><b>CHECKPOINT 的 message 必填</b>：Checkpoint 是可定位的版本，没有
 * message 的归档在工程上无法辨识，仿 git 的 tag / commit message 约定。
 * 构造归档元信息必须走 {@link #checkpoint(String, String, String)}；
 * COMMIT / HEAD / COMPACT 不强制，可用 {@link #empty()} 或 {@link #of}。
 *
 * <p>规格本身三个字段均可空；但 CHECKPOINT 动作在准入上强制 message。
 * 顶层唯一定义、{@code DB} 前缀、不可变、无泛型。
 */
public final class DBLogMeta {
    private final String message;
    private final String email;
    private final String username;

    public DBLogMeta(String message, String email, String username) {
        this.message = message;
        this.email = email;
        this.username = username;
    }

    /** 不带任何身份信息的空元信息。 */
    public static DBLogMeta empty() { return new DBLogMeta(null, null, null); }

    public static DBLogMeta of(String message, String email, String username) {
        return new DBLogMeta(message, email, username);
    }

    /**
     * CHECKPOINT 专用工厂：<b>message 必填且非空白</b>，否则立即抛
     * {@link IllegalArgumentException}。email / username 仍可空。
     */
    public static DBLogMeta checkpoint(String message, String email, String username) {
        if (!hasText(message)) {
            throw new IllegalArgumentException("CHECKPOINT 必须带非空 message");
        }
        return new DBLogMeta(message, email, username);
    }

    /** message 是否为非空白文本；CHECKPOINT 的准入判据。 */
    public boolean hasMessage() { return hasText(message); }

    private static boolean hasText(String s) { return s != null && !s.trim().isEmpty(); }

    public String getMessage() { return message; }
    public String getEmail() { return email; }
    public String getUsername() { return username; }
}
