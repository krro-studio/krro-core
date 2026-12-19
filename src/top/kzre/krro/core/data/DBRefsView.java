package top.kzre.krro.core.data;

import clojure.lang.Keyword;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <b>{@link DBWorkspace#refs(Keyword)} 的纯读结果（S0）</b>：对应 git
 * {@code ls-remote} / {@code remote show} / {@code for-each-ref} /
 * {@code FETCH_HEAD}，把「对端有哪些具名身份、各自在哪」摊给调用方。
 * 纯数据类，不内嵌 {@code Result}、不写盘、不刷新注册表。
 *
 * <p><b>S0 的诚实边界</b>：{@link #getLocal()} 只含<b>当前身份 → HEAD 位置</b>
 * 一条——core 能可靠给出的仅此而已；完整的 LOCAL 注册表读口（装配层元数据）
 * 留 S1，不伪造。{@link #getRemote()} 是对端 {@code published()} 的全量声明，
 * 不受 {@link DBFetchSpec#isSingleRef()} 影响。
 */
public final class DBRefsView {
    private final Map<DBRefId, DBSnapshotPointer> remote;
    private final Map<DBRefId, DBSnapshotPointer> local;

    public DBRefsView(Map<DBRefId, DBSnapshotPointer> remote,
                      Map<DBRefId, DBSnapshotPointer> local) {
        this.remote = Collections.unmodifiableMap(new LinkedHashMap<>(
                remote == null ? Collections.<DBRefId, DBSnapshotPointer>emptyMap() : remote));
        this.local = Collections.unmodifiableMap(new LinkedHashMap<>(
                local == null ? Collections.<DBRefId, DBSnapshotPointer>emptyMap() : local));
    }

    /** 对端发布的全部 LOCAL 具名身份与位置。 */
    public Map<DBRefId, DBSnapshotPointer> getRemote() { return remote; }
    /** 本端当前身份 → HEAD 位置（S0 单条）。 */
    public Map<DBRefId, DBSnapshotPointer> getLocal() { return local; }
}
