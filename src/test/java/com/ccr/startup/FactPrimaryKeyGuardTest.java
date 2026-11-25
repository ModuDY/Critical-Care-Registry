package com.ccr.startup;

import com.ccr.dialect.Dialect;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FactPrimaryKeyGuardTest {

    /**
     * 造一个「查询返回若干行 (表名, 主键列)」的连接。
     * <p>用 AtomicInteger 做游标而不是 thenReturn(a, b, c)：后者在行数变化时
     * 极易写错参数，且报错信息只会说「返回次数不足」，看不出是测试脚手架的问题。
     */
    private static Connection connReturning(Object[][] rows) throws Exception {
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);

        AtomicInteger idx = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> idx.incrementAndGet() < rows.length);
        when(rs.getString(1)).thenAnswer(inv -> rows[idx.get()][0]);
        when(rs.getString(2)).thenAnswer(inv -> rows[idx.get()][1]);
        return conn;
    }

    @Test
    void 主键含load_batch时报错() throws Exception {
        Connection conn = connReturning(new Object[][]{
                {"fact_score", "stay_id,score_code,score_time,src_record_id,load_batch"},
        });

        List<String> problems = FactPrimaryKeyGuard.violations(conn, Dialect.MYSQL, "zing_ccr_db_prod");

        assertEquals(1, problems.size());
        assertTrue(problems.get(0).contains("fact_score"), problems.get(0));
    }

    @Test
    void 主键已去load_batch时通过() throws Exception {
        Connection conn = connReturning(new Object[][]{
                {"fact_score", "stay_id,score_code,score_time,src_record_id"},
        });

        List<String> problems = FactPrimaryKeyGuard.violations(conn, Dialect.MYSQL, "zing_ccr_db_prod");

        assertTrue(problems.isEmpty(), problems.toString());
    }

    /**
     * 达梦未加引号时列名自动转大写，主键列会以 LOAD_BATCH 形式返回。
     * 若按小写精确匹配就会漏检 —— 而漏检正是这条校验最不该犯的错。
     */
    @Test
    void 达梦的大写主键列也要检出() throws Exception {
        Connection conn = connReturning(new Object[][]{
                {"FACT_OBSERVATION",
                        "STAY_ID,ITEM_ID,ITEM_TIME,SOURCE_TYPE,SRC_RECORD_ID,LOAD_BATCH"},
        });

        List<String> problems = FactPrimaryKeyGuard.violations(conn, Dialect.DM, "ZING_CCR_DB_PROD");

        assertEquals(1, problems.size());
        assertTrue(problems.get(0).contains("FACT_OBSERVATION"), problems.get(0));
    }

    /** 七张表里只有两张没迁移，就必须精确报这两张，不能只报第一张 */
    @Test
    void 多张表未迁移时逐张报出() throws Exception {
        Connection conn = connReturning(new Object[][]{
                {"fact_lab", "encounter_id,item_id,check_time,source_type,src_record_id,load_batch"},
                {"fact_score", "stay_id,score_code,score_time,src_record_id"},
                {"fact_input", "stay_id,item_id,item_time,src_record_id,load_batch"},
        });

        List<String> problems = FactPrimaryKeyGuard.violations(conn, Dialect.MYSQL, "zing_ccr_db_prod");

        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("fact_lab"), problems.get(0));
        assertTrue(problems.get(1).contains("fact_input"), problems.get(1));
    }

    @Test
    void 表不存在时静默放行() throws Exception {
        Connection conn = connReturning(new Object[][]{});

        List<String> problems = FactPrimaryKeyGuard.violations(conn, Dialect.MYSQL, "zing_ccr_db_prod");

        assertTrue(problems.isEmpty(), "表不存在应由建表复核负责，此处不该误报");
    }

    @Test
    void schema为空时不查库() throws Exception {
        Connection conn = mock(Connection.class);

        List<String> problems = FactPrimaryKeyGuard.violations(conn, Dialect.MYSQL, "  ");

        assertTrue(problems.isEmpty());
        // 必填项校验另有归属，这里不该擅自发一条查询
        verify(conn, never()).prepareStatement(anyString());
    }

    /**
     * 文案必须指出「跑 020 脚本」，并明确禁止用 DELETE 去凑。
     * 现场看到主键不一致时最容易做的错事就是删数据，
     * 而删掉的都是真实记录。
     */
    @Test
    void 文案要指出迁移脚本且禁止删数据() throws Exception {
        Connection conn = connReturning(new Object[][]{
                {"fact_medication", "stay_id,execute_time,src_record_id,load_batch"},
        });

        List<String> problems = FactPrimaryKeyGuard.violations(conn, Dialect.MYSQL, "zing_ccr_db_prod");

        String msg = problems.get(0);
        assertTrue(msg.contains("020_fact_pk_drop_batch.sql"), msg);
        assertTrue(msg.contains("DELETE"), msg);
        assertTrue(msg.contains("重复"), msg);
    }

    /**
     * 文案必须给出**交付包里真实存在**的路径。
     *
     * <p>【为什么这条断言值得单独写】原先文案只写 {@code deploy/sql/<方言>/}，
     * 那是源码仓库的位置；交付包解压后是 {@code zing-ccr/sql/<方言>/}，
     * 没有 {@code deploy/} 这一层。B 院现场照着报错去找脚本，得到「文件不存在」——
     * 一个必须人工执行的迁移，连脚本都定位不到。这种「路径写在文案里、但从没被验证过」
     * 的缺陷不会被任何编译或语法检查发现，只能靠断言钉住。
     *
     * <p><b>【断言为什么带着「交付包：」这个标签】</b>
     * 第一版我只写了 {@code msg.contains("sql/<方言>/020_....sql")}，结果注入旧文案
     * （只有 {@code deploy/sql/...}）后**仍然全绿** —— 因为
     * {@code "sql/<方言>/..."} 是 {@code "deploy/sql/<方言>/..."} 的子串。
     * 这与本项目此前踩过的「测试解析比被测代码宽松 → 假绿」是同一个坑：
     * 断言的判据必须比缺陷更严，否则它只是在证明「字符串里出现过这几个字」。
     * 带上标签后，两条路径各自锚定在自己的说明词后面，缺一条就红。
     */
    @Test
    void 文案要给出交付包内真实存在的脚本路径() throws Exception {
        Connection conn = connReturning(new Object[][]{
                {"fact_input", "stay_id,item_id,item_time,src_record_id,load_batch"},
        });

        String msg = FactPrimaryKeyGuard.violations(conn, Dialect.DM, "ZING_CCR_DB_PROD").get(0);

        // 交付包布局（打包时 deploy/ 平铺到包根，sql/ 在顶层）
        assertTrue(msg.contains("交付包：sql/<方言>/020_fact_pk_drop_batch.sql"), msg);
        // 源码仓库布局。两种都要写，只留一种必然让另一边的读者找不到文件。
        assertTrue(msg.contains("源码仓库：deploy/sql/<方言>/020_fact_pk_drop_batch.sql"), msg);
    }

    @Test
    void 两种方言走各自的系统视图() throws Exception {
        Connection mysqlConn = connReturning(new Object[][]{});
        FactPrimaryKeyGuard.violations(mysqlConn, Dialect.MYSQL, "zing_ccr_db_prod");
        ArgumentCaptor<String> mysqlSql = ArgumentCaptor.forClass(String.class);
        verify(mysqlConn).prepareStatement(mysqlSql.capture());
        assertTrue(mysqlSql.getValue().contains("KEY_COLUMN_USAGE"), mysqlSql.getValue());

        Connection dmConn = connReturning(new Object[][]{});
        FactPrimaryKeyGuard.violations(dmConn, Dialect.DM, "ZING_CCR_DB_PROD");
        ArgumentCaptor<String> dmSql = ArgumentCaptor.forClass(String.class);
        verify(dmConn).prepareStatement(dmSql.capture());
        assertTrue(dmSql.getValue().contains("ALL_CONS_COLUMNS"), dmSql.getValue());
        assertTrue(dmSql.getValue().contains("CONSTRAINT_TYPE"), dmSql.getValue());
    }

    @Test
    void 表清单与迁移脚本覆盖同样7张表() {
        assertEquals(7, FactPrimaryKeyGuard.FACT_TABLES.size());
        assertTrue(FactPrimaryKeyGuard.FACT_TABLES.contains("fact_observation"));
        assertTrue(FactPrimaryKeyGuard.FACT_TABLES.contains("fact_lab"));
        assertTrue(FactPrimaryKeyGuard.FACT_TABLES.contains("fact_bloodgas"));
        assertTrue(FactPrimaryKeyGuard.FACT_TABLES.contains("fact_score"));
        assertTrue(FactPrimaryKeyGuard.FACT_TABLES.contains("fact_input"));
        assertTrue(FactPrimaryKeyGuard.FACT_TABLES.contains("fact_output"));
        assertTrue(FactPrimaryKeyGuard.FACT_TABLES.contains("fact_medication"));
    }
}
