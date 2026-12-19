package top.kzre.krro.core.data;

import java.util.Date;
import java.util.Objects;

/**
 * DB 操作日志：<b>审计值对象</b>，只描述「谁在哪个指针位置做了什么」。
 *
 * <p>与 {@link Oplog} 完全不同：Oplog 序列经 {@link DataItemDiff} 包装后
 * 参与重建；DBLog 不参与任何重建或一致性判定，DBManager 原样保真、
 * 只写不解释。
 *
 * <p><b>本类不承担编码责任</b>：core 不是实际读写磁盘的一方，在这里放
 * version / encode / decode 起不到跨版本兼容作用——兼容由 DBManager 实现侧
 * 按布局版本选出的 Codec 保证（见 impl 侧 {@code DBCodecV1} /
 * {@code DBLogCodecV1}：MAGIC、版本、大端 UTF-8、可空 string、
 * {@code commit == -1} 表示 CHECKPOINT 基线位置等都属于编码标准）。
 * 本类只表达值与 {@link Kind}，没有版本、没有编解码、没有 MAGIC。
 *
 * <p><b>操作成功后返回本对象</b>：DBManager 上四类会写记录的操作
 * （COMMIT / CHECKPOINT / HEAD / 历史压缩 COMPACT）完成后，成功结果类一律
 * 携带本次写下的 {@link DBLog}（{@code getLog()}）；失败则 {@code error}
 * 承载原因、不带日志。{@code message} / {@code email} / {@code username}
 * 由调用方经参数类 {@link DBLogMeta} 传入，不散落在各方法签名里。
 *
 * <p>审计身份（email / username / message）由装配层或写日志的一方填；
 * 允许为 null，规格不要求必填。{@code pointer} 与 {@code kind}、
 * {@code timestamp} 必填。
 */
public final class DBLog {

    private final DBSnapshotPointer pointer;
    private final Kind kind;
    private final String message;
    private final String email;
    private final String username;
    private final Date timestamp;

    private DBLog(DBSnapshotPointer pointer, Kind kind, String message,
                  String email, String username, Date timestamp) {
        this.pointer = Objects.requireNonNull(pointer, "pointer");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.timestamp = new Date(Objects.requireNonNull(timestamp, "timestamp").getTime());
        this.message = message;
        this.email = email;
        this.username = username;
    }

    public DBSnapshotPointer getPointer() { return pointer; }
    public Kind getKind() { return kind; }
    public String getMessage() { return message; }
    public String getEmail() { return email; }
    public String getUsername() { return username; }
    /** 防御性拷贝：审计值类不可变。 */
    public Date getTimestamp() { return new Date(timestamp.getTime()); }

    public static Builder builder() { return new Builder(); }

    /** DBManager 本身的操作日志类型：四类会写记录的动作。 */
    public enum Kind {
        /** 数据在 diff 后，往当前数据插入新的变换数据。 */
        COMMIT(0),
        /** 产出 Checkpoint。 */
        CHECKPOINT(1),
        /** 头指针设置。 */
        HEAD(2),
        /** 历史压缩（Compaction）：提交记录 历史节点的丢弃 / 融并 / 移动等重写。 */
        COMPACT(3);

        private final int value;

        Kind(int value) { this.value = value; }

        public int getValue() { return value; }

        /** 编码标准把 int 还原成 Kind；不属于编解码职责，只是枚举查表。 */
        public static Kind of(int value) {
            for (Kind k : values()) if (k.value == value) return k;
            return null;
        }
    }

    /** 构造审计值；timestamp 缺省为 now，pointer / kind 必填。 */
    public static final class Builder {
        private DBSnapshotPointer pointer;
        private Kind kind;
        private String message;
        private String email;
        private String username;
        private Date timestamp;

        public Builder pointer(DBSnapshotPointer p) { this.pointer = p; return this; }
        public Builder kind(Kind k) { this.kind = k; return this; }
        public Builder message(String s) { this.message = s; return this; }
        public Builder email(String s) { this.email = s; return this; }
        public Builder username(String s) { this.username = s; return this; }
        public Builder timestamp(Date d) { this.timestamp = d; return this; }

        /** 一次性填入参数类 {@link DBLogMeta} 的三个身份字段。 */
        public Builder meta(DBLogMeta m) {
            if (m != null) {
                this.message = m.getMessage();
                this.email = m.getEmail();
                this.username = m.getUsername();
            }
            return this;
        }

        public DBLog build() {
            Objects.requireNonNull(pointer, "DBLog pointer 必填");
            Objects.requireNonNull(kind, "DBLog kind 必填");
            Date ts = timestamp == null ? new Date() : timestamp;
            return new DBLog(pointer, kind, message, email, username, ts);
        }
    }
}
