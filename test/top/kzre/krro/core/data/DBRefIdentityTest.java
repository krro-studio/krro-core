package top.kzre.krro.core.data;

import clojure.lang.Keyword;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>M1 身份落类的 Java 契约测试</b>：值类语义、实体形状、装配层 refspec。
 * 不重复测 impl 侧注册表磁盘语义（那是 VfsDBManagerTest 的事）。
 */
@Execution(ExecutionMode.SAME_THREAD)
public class DBRefIdentityTest {

    private static DBSnapshotPointer at(long cm) {
        return DBSnapshotPointer.reliable(new CheckpointId(0L), new CommitId(cm), "sha-" + cm);
    }

    @Test
    public void refIdIsANameValueObjectNotAnIndex() {
        DBRefId a = DBRefId.of("alice");
        DBRefId same = new DBRefId("alice");
        DBRefId b = DBRefId.of("bob");
        assertEquals(a, same);
        assertEquals(a.hashCode(), same.hashCode());
        assertNotEquals(a, b);
        assertEquals(2, new java.util.HashSet<>(java.util.Arrays.asList(a, same, b)).size());
        assertEquals("alice", a.name());
        assertEquals("alice", a.toString());
        assertTrue(a.compareTo(b) < 0);
        assertEquals("default", DBRefId.DEFAULT.name());
        assertEquals(DBRefId.of("default"), DBRefId.DEFAULT);
    }

    @Test
    public void refIdRejectsIllegalNamesForTheLineFormat() {
        assertThrows(IllegalArgumentException.class, () -> new DBRefId(""));
        assertThrows(IllegalArgumentException.class, () -> new DBRefId("a\tb"));
        assertThrows(IllegalArgumentException.class, () -> new DBRefId("a\nb"));
        assertThrows(IllegalArgumentException.class, () -> new DBRefId("a\rb"));
        assertThrows(NullPointerException.class, () -> new DBRefId(null));
    }

    @Test
    public void refIsIdentityPlusPositionOnly() {
        DBRefId id = DBRefId.of("release");
        DBRef r = new DBRef(id, at(3));
        assertSame(id, r.getId());
        assertEquals(at(3), r.getPosition());
        DBRef moved = r.withPosition(at(9));
        assertSame(id, moved.getId(), "位置可变、身份不变");
        assertEquals(at(9), moved.getPosition());
        assertEquals(r, new DBRef(id, at(3)));
        assertNotEquals(r, moved);
        // 来源标签不属于实体：DBRef 只有 id 与 position 两个字段
        assertEquals(2, DBRef.class.getDeclaredFields().length);
        assertEquals("id", DBRef.class.getDeclaredFields()[0].getName());
        assertEquals("position", DBRef.class.getDeclaredFields()[1].getName());
    }

    @Test
    public void refSpecDefaultsToIdentityAndHonorsCustomMapping() {
        DBRefSpec identity = DBRefSpec.identity();
        assertTrue(identity.isIdentity());
        assertEquals(DBRefId.DEFAULT, identity.peerOf(DBRefId.DEFAULT));
        assertEquals(DBRefId.of("alice"), identity.peerOf(DBRefId.of("alice")));

        DBRefId remote = DBRefId.of("release");
        Map<DBRefId, DBRefId> m = new HashMap<>();
        m.put(DBRefId.DEFAULT, remote);
        DBRefSpec spec = new DBRefSpec(m);
        assertFalse(spec.isIdentity());
        assertEquals(remote, spec.peerOf(DBRefId.DEFAULT));
        assertEquals(DBRefId.of("alice"), spec.peerOf(DBRefId.of("alice")),
                "未配置映射按 identity 处理，不隐式创建");
        assertEquals(Collections.unmodifiableMap(m), spec.getMapping());
        assertThrows(UnsupportedOperationException.class,
                () -> spec.getMapping().put(DBRefId.of("x"), DBRefId.of("y")));
    }

    @Test
    public void refSpecIsAssemblyLevelNotInManagerContract() {
        // 当前身份是本地 DB 全局状态，不给 DBManager / DBSession 方法加身份参数
        for (java.lang.reflect.Method m : DBManager.class.getDeclaredMethods()) {
            for (Class<?> p : m.getParameterTypes()) {
                assertFalse(p == DBRefId.class || p == DBRefSpec.class,
                        "DBManager 方法不得收身份参数: " + m.getName());
            }
        }
        for (java.lang.reflect.Method m : DBSession.class.getDeclaredMethods()) {
            for (Class<?> p : m.getParameterTypes()) {
                assertFalse(p == DBRefId.class || p == DBRefSpec.class,
                        "DBSession 方法不得收身份参数: " + m.getName());
            }
        }
        Set<String> names = new java.util.HashSet<>();
        for (java.lang.reflect.Method m : DBManager.class.getDeclaredMethods()) names.add(m.getName());
        assertFalse(names.contains("refs"), "refspec 不进 DBManager 契约方法");
        assertTrue(DBRefSpec.class.getPackage().getName().equals("top.kzre.krro.core.data"));
        assertFalse(Keyword.intern("x").equals(DBRefId.of("x")), "身份不是 Keyword / 位置值");
    }
}
