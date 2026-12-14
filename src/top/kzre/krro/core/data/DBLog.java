package top.kzre.krro.core.data;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Date;
import java.util.Objects;

/**
 * DB 操作日志：<b>{@code byte[] metadata} 的标准规格</b>，只起审计作用。
 * 与 {@link Oplog} 完全不同：Oplog 序列经 {@link DataItemDiff} 包装后参与
 * 重建；DBLog 不参与任何
 * 重建或一致性判定，DBManager 原样保真、只写不解释。
 *
 * <p><b>编码格式（V1，大端，固定 UTF-8）</b>：
 * <pre>
 * MAGIC        4 bytes  "KRDB"（Krro DB）
 * version      int      1
 * kind         int      {@link Kind#getValue()}
 * checkpoint   long     pointer.checkpoint.idNumber
 * commit       long     pointer.commit.idNumber；-1 = 基线位置（无 COMMIT）
 * sha          string   -1 = 无 sha（不可靠内存指针），否则 UTF-8 字节
 * timestamp    long     Date.getTime()，UTC epoch millis
 * message      string   -1 = 可空
 * email        string   -1 = 可空
 * username     string   -1 = 可空
 * </pre>
 * <p><b>{@code commit == -1} 表示指针落在 CHECKPOINT 基线位置</b>，见
 * {@link DBSnapshotPointer#isCheckpoint()}：不是伪造的空提交，解码得到
 * {@code commit == null} 的指针。CHECKPOINT 类日志的 pointer 通常正是它。
 * 正常 CommitId 的 idNumber 为非负数。
 *
 * <p>string = {@code int len}（{@code -1} 表示 null）+ {@code len} 字节 UTF-8；
 * 解码把 len 限制在 {@link #MAX_STRING_BYTES}，防止损坏指针造成巨量分配。
 * 尾部不允许有多余字节。
 *
 * <p><b>操作成功后返回本对象</b>：DBManager 上四类会写记录的操作
 * （COMMIT / CHECKPOINT / HEAD / 历史压缩 COMPACT）完成后，成功结果类一律
 * 携带本次写下的 {@link DBLog}（{@code getLog()}）；失败则 {@code error}
 * 承载原因、不带日志。{@code message} / {@code email} / {@code username}
 * 由调用方经参数类 {@link DBLogMeta} 传入，不散落在各方法签名里。
 *
 * <p><b>MAGIC 用固定 UTF-8 而非平台默认字符集</b>：草稿里的
 * {@code Charset.defaultCharset()} 会让同一份元数据在不同机器上编出不同字节，
 * 破坏封闭标量与 SHA 的确定性。version 由 {@link #version()} 给出，解码只认
 * V1；后续版本另起 {@code V2} 子类与自己的 Builder，不动本格式。
 *
 * <p><b>不再自带校验和</b>：metadata 编进 AOF 同一条物理记录、共享整条
 * CRC；再叠一层 checksum 是重复且不改变安全等级。magic / version / kind /
 * 长度 / 尾部字节的检查只用于把损坏的审计块与合法块区分开。
 *
 * <p>审计身份（email / username / message）由装配层或写日志的一方填；
 * 允许为 null，规格不要求必填。{@code pointer} 与 {@code kind}、
 * {@code timestamp} 必填。
 */
public abstract class DBLog {

    /** Krro DB 缩写；固定 UTF-8，不用平台默认字符集。 */
    public static final byte[] MAGIC = "KRDB".getBytes(StandardCharsets.UTF_8);
    public static final int V1_VERSION = 1;
    public static final int MAX_STRING_BYTES = 1 << 20;   // 1 MiB

    private final DBSnapshotPointer pointer;
    private final Kind kind;
    private final String message;
    private final String email;
    private final String username;
    private final Date timestamp;

    protected DBLog(DBSnapshotPointer pointer, Kind kind, String message,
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

    /** 规格版本；解码据此分派实现。 */
    public abstract int version();

    /** 按 V1 格式编码为标准 metadata 字节。 */
    public final byte[] encode() {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        DataOutputStream o = new DataOutputStream(bos);
        try {
            o.write(MAGIC);
            o.writeInt(version());
            o.writeInt(kind.getValue());
            o.writeLong(pointer.getCheckpoint().getIdNumber());
            o.writeLong(pointer.isCheckpoint() ? -1L
                    : pointer.getCommit().getIdNumber());
            writeString(o, pointer.getSha());       // null → 不可靠内存指针
            o.writeLong(timestamp.getTime());
            writeString(o, message);
            writeString(o, email);
            writeString(o, username);
            o.flush();
        } catch (IOException e) {
            throw new IllegalStateException("DBLog 编码失败", e);
        }
        return bos.toByteArray();
    }

    /** 解析标准 metadata；损坏、版本不符、尾部多余字节一律以结果类表达。 */
    public static DBLogResult decode(byte[] data) {
        if (data == null) {
            return DBLogResult.fail(new IllegalArgumentException("DBLog metadata 为 null"));
        }
        try {
            DataInputStream i = new DataInputStream(new ByteArrayInputStream(data));
            byte[] magic = new byte[MAGIC.length];
            i.readFully(magic);
            if (!Arrays.equals(MAGIC, magic)) {
                return DBLogResult.fail(new IllegalArgumentException("DBLog MAGIC 不符"));
            }
            int v = i.readInt();
            if (v != V1_VERSION) {
                return DBLogResult.fail(new IllegalArgumentException("不支持的 DBLog 版本: " + v));
            }
            int kv = i.readInt();
            Kind kind = Kind.of(kv);
            if (kind == null) {
                return DBLogResult.fail(new IllegalArgumentException("未知 DBLog.Kind: " + kv));
            }
            CheckpointId cp = new CheckpointId(i.readLong());
            long cmNum = i.readLong();
            if (cmNum < -1L) {
                return DBLogResult.fail(new IllegalArgumentException(
                        "DBLog commit id 非法: " + cmNum));
            }
            CommitId cm = cmNum == -1L ? null : new CommitId(cmNum);
            String sha = readString(i);
            long ts = i.readLong();
            String message = readString(i);
            String email = readString(i);
            String username = readString(i);
            if (i.available() != 0) {
                return DBLogResult.fail(new IllegalArgumentException("DBLog 尾部存在多余字节"));
            }
            DBSnapshotPointer pointer = sha == null
                    ? DBSnapshotPointer.memory(cp, cm)
                    : DBSnapshotPointer.reliable(cp, cm, sha);
            return DBLogResult.ok(new V1(pointer, kind, message, email, username, new Date(ts)));
        } catch (IOException e) {
            return DBLogResult.fail(e);
        }
    }

    private static void writeString(DataOutputStream o, String s) throws IOException {
        if (s == null) { o.writeInt(-1); return; }
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        if (b.length > MAX_STRING_BYTES) {
            throw new IOException("DBLog 字符串超限: " + b.length);
        }
        o.writeInt(b.length);
        o.write(b);
    }

    private static String readString(DataInputStream i) throws IOException {
        int len = i.readInt();
        if (len == -1) return null;
        if (len < 0 || len > MAX_STRING_BYTES) {
            throw new IOException("DBLog 字符串长度非法: " + len);
        }
        byte[] b = new byte[len];
        i.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    /** DBManager 本身的操作日志类型：四类会写记录的动作。 */
    public enum Kind {
        /** 数据在 diff 后，往当前数据插入新的变换数据。 */
        COMMIT(0),
        /** 产出 Checkpoint。 */
        CHECKPOINT(1),
        /** 头指针设置。 */
        HEAD(2),
        /** 历史压缩（Compaction）：AOF 历史节点的丢弃 / 融并 / 移动等重写。 */
        COMPACT(3);

        private final int value;

        Kind(int value) { this.value = value; }

        public int getValue() { return value; }

        public static Kind of(int value) {
            for (Kind k : values()) if (k.value == value) return k;
            return null;
        }
    }

    /** V1 实现：version = 1，经 {@link Builder} 构造，字段不可变。 */
    public static final class V1 extends DBLog {
        private V1(DBSnapshotPointer pointer, Kind kind, String message,
                   String email, String username, Date timestamp) {
            super(pointer, kind, message, email, username, timestamp);
        }

        @Override public int version() { return V1_VERSION; }

        public static Builder builder() { return new Builder(); }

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

            /** timestamp 缺省为 now；pointer / kind 必填，缺失明确报错。 */
            public V1 build() {
                Objects.requireNonNull(pointer, "DBLog.V1 pointer 必填");
                Objects.requireNonNull(kind, "DBLog.V1 kind 必填");
                Date ts = timestamp == null ? new Date() : timestamp;
                return new V1(pointer, kind, message, email, username, ts);
            }
        }
    }
}
