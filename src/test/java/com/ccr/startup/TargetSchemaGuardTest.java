package com.ccr.startup;

import com.ccr.config.DataSourceProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 目标 schema 命名约束测试。
 * <p>
 * 核心用例直接复刻那次真实错误：为了让自检通过，把目标 schema 填成存量库
 * {@code zing_sci_db_prod}。这次必须被挡住。
 */
class TargetSchemaGuardTest {

    private DataSourceProperties legalConfig() {
        DataSourceProperties ds = new DataSourceProperties();
        ds.getIcu().setSchema("zing_icu_db_prod");
        ds.getDoctor().setSchema("zing_doctor_db_prod");
        ds.getResearch().getSchemas().setStg("icu_stg");
        ds.getResearch().getSchemas().setCore("icu_core");
        ds.getResearch().getSchemas().setDerived("icu_derived");
        ds.getResearch().getSchemas().setResearch("icu_research");
        return ds;
    }

    @Test
    @DisplayName("合法配置无违规项")
    void legalConfigPasses() {
        assertTrue(TargetSchemaGuard.violations(legalConfig()).isEmpty());
    }

    @Test
    @DisplayName("真实事故复刻：目标 schema 填成存量库 zing_sci_db_prod 必须被拒")
    void rejectsReusingExistingResearchDatabase() {
        DataSourceProperties ds = legalConfig();
        ds.getResearch().getSchemas().setStg("zing_sci_db_prod");

        List<String> v = TargetSchemaGuard.violations(ds);
        assertFalse(v.isEmpty(), "把目标 schema 指向存量库必须报错");
        assertTrue(v.stream().anyMatch(s -> s.contains("zing_sci_db_prod")),
                "报错必须点名错误的 schema，实际: " + v);
        assertTrue(v.stream().anyMatch(s -> s.contains("不是本系统自建")),
                "报错必须说明原因，实际: " + v);
    }

    @Test
    @DisplayName("目标 schema 与源库同名必须被拒（读写同一 schema 会污染源数据）")
    void rejectsTargetSameAsSource() {
        DataSourceProperties ds = legalConfig();
        ds.getResearch().getSchemas().setCore("zing_icu_db_prod");

        List<String> v = TargetSchemaGuard.violations(ds);
        assertTrue(v.stream().anyMatch(s -> s.contains("与源库 schema 同名")), "实际: " + v);
    }

    @Test
    @DisplayName("四个目标 schema 重复必须被拒")
    void rejectsDuplicatedTargets() {
        DataSourceProperties ds = legalConfig();
        ds.getResearch().getSchemas().setCore("icu_stg");

        List<String> v = TargetSchemaGuard.violations(ds);
        assertTrue(v.stream().anyMatch(s -> s.contains("重复")), "实际: " + v);
    }

    @Test
    @DisplayName("目标 schema 为空值必须被拒")
    void rejectsBlankTarget() {
        DataSourceProperties ds = legalConfig();
        ds.getResearch().getSchemas().setDerived("");

        assertFalse(TargetSchemaGuard.violations(ds).isEmpty());
    }
}
