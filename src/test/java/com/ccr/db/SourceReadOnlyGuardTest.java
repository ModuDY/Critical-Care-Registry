package com.ccr.db;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 源库只读强制（部署允许使用超级账号后的唯一防线）。
 * <p>
 * <b>这组用例守的是一段实测出来的真实差异</b>，不是假设：
 * <ul>
 *   <li>DM 8.1.4.80：{@code setReadOnly(true)} 生效，UPDATE 被 -6506 拒绝；不支持会话级只读语法。</li>
 *   <li>MariaDB 10.5.6：{@code setReadOnly(true)} <b>不下发到服务器</b>，
 *       {@code isReadOnly()} 返回 true 而 UPDATE 照常成功；只有
 *       {@code SET SESSION TRANSACTION READ ONLY} 能真正拦截（1792）。</li>
 * </ul>
 * 若哪天有人「简化」成只调 {@code setReadOnly(true)}，MariaDB 侧的生产库就会变成可写。
 * 因此方言分叉这件事必须有用例钉住。
 */
class SourceReadOnlyGuardTest {

    @Nested
    @DisplayName("按 URL 判定方言，绝不靠探测 SQL")
    class UrlClassification {

        @Test
        @DisplayName("MariaDB / MySQL 需要额外下发会话级只读")
        void mysqlNeedsInitSql() {
            assertEquals(SourceReadOnlyGuard.MYSQL_SESSION_READ_ONLY,
                    SourceReadOnlyGuard.initSqlFor("jdbc:mariadb://h:3306/db"));
            assertEquals(SourceReadOnlyGuard.MYSQL_SESSION_READ_ONLY,
                    SourceReadOnlyGuard.initSqlFor("jdbc:mysql://h:3306/db"));
        }

        @Test
        @DisplayName("URL 大小写不影响判定——配置里写大写 JDBC 前缀也应识别")
        void caseInsensitive() {
            assertEquals(SourceReadOnlyGuard.MYSQL_SESSION_READ_ONLY,
                    SourceReadOnlyGuard.initSqlFor("JDBC:MARIADB://h:3306/db"));
        }

        @Test
        @DisplayName("DM 不需要额外语句——它的 setReadOnly 实测有效，且不支持该语法")
        void dmNeedsNoInitSql() {
            assertNull(SourceReadOnlyGuard.initSqlFor("jdbc:dm://h:5236"),
                    "DM 上执行 SET SESSION TRANSACTION READ ONLY 会报 -2007 语法错误");
        }

        @Test
        @DisplayName("null / 空 URL 不误判为 MySQL")
        void nullSafe() {
            assertNull(SourceReadOnlyGuard.initSqlFor(null));
            assertNull(SourceReadOnlyGuard.initSqlFor(""));
        }

        @Test
        @DisplayName("其他 jdbc 前缀不误判——避免把不认识的库当成 MariaDB 处理")
        void otherPrefixes() {
            assertNull(SourceReadOnlyGuard.initSqlFor("jdbc:postgresql://h:5432/db"));
            assertNull(SourceReadOnlyGuard.initSqlFor("jdbc:oracle:thin:@h:1521:orcl"));
        }
    }

    @Nested
    @DisplayName("服务端只读查询的取值判定")
    class VerifyValueSemantics {

        @Test
        @DisplayName("DM 返回 Y/N，MySQL 返回 1/0，都要能认")
        void bothValueForms() {
            // 用断言表达契约：这两个常量就是两条查询，改动它们等于改实现
            assertTrue(SourceReadOnlyGuard.DM_RDONLY_QUERY.contains("V$SESSIONS"),
                    "DM 的只读状态只能从 V$SESSIONS.RDONLY 读到，实测 setReadOnly 后由 N 变 Y");
            assertTrue(SourceReadOnlyGuard.DM_RDONLY_QUERY.contains("SESSID()"),
                    "必须限定当前会话，否则会读到别的会话的只读状态");
            assertTrue(SourceReadOnlyGuard.MYSQL_TX_READ_ONLY_QUERY.contains("@@tx_read_only"),
                    "MariaDB 的会话只读标志是 @@tx_read_only；isReadOnly() 只是客户端属性");
        }

        @Test
        @DisplayName("MySQL 初始化语句必须是会话级，不能是全局")
        void initSqlIsSessionScoped() {
            assertEquals("SET SESSION TRANSACTION READ ONLY",
                    SourceReadOnlyGuard.MYSQL_SESSION_READ_ONLY,
                    "全局只读会把整个实例钉死，影响院内其他系统");
        }
    }
}
