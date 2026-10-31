package com.ccr.startup;

import com.ccr.config.DataSourceProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 目标库命名约束测试。
 * <p>
 * 核心用例直接复刻那次真实错误：为了让自检通过，把目标 schema 填成存量库
 * {@code zing_sci_db_prod}。这次必须被挡住。
 * <p>
 * <b>单库方案下的新规则</b>：四层必须指向同一个库。这与旧的四库方案相反——
 * 旧规则要求四个 schema 互不相同（物理隔离），现在要求四层同名（否则数据分散到两个库）。
 */
class TargetSchemaGuardTest {

    private static final String TARGET = "zing_ccr_db_prod";

    private DataSourceProperties legalConfig() {
        DataSourceProperties ds = new DataSourceProperties();
        ds.getIcu().setSchema("zing_icu_db_prod");
        ds.getDoctor().setSchema("zing_doctor_db_prod");
        return ds;
    }

    @Test
    @DisplayName("默认配置即合法——单库方案下四个字段默认同值")
    void defaultConfigPasses() {
        assertTrue(TargetSchemaGuard.violations(new DataSourceProperties()).isEmpty(),
                "默认值应满足单库约束，实际: "
                        + TargetSchemaGuard.violations(new DataSourceProperties()));
    }

    @Test
    @DisplayName("真实事故复刻：目标库填成存量库 zing_sci_db_prod 必须被拒")
    void rejectsReusingExistingResearchDatabase() {
        DataSourceProperties ds = legalConfig();
        ds.getResearch().getSchemas().setStg("zing_sci_db_prod");

        List<String> v = TargetSchemaGuard.violations(ds);
        assertFalse(v.isEmpty(), "把目标库指向存量库必须报错");
        assertTrue(v.stream().anyMatch(s -> s.contains("zing_sci_db_prod")),
                "报错必须点名错误的库，实际: " + v);
        assertTrue(v.stream().anyMatch(s -> s.contains("不是本系统自建")),
                "报错必须说明原因，实际: " + v);
    }

    @Test
    @DisplayName("目标库与源库同名必须被拒（读写同一 schema 会污染源数据）")
    void rejectsTargetSameAsSource() {
        DataSourceProperties ds = legalConfig();
        ds.getResearch().getSchemas().setCore("zing_icu_db_prod");

        List<String> v = TargetSchemaGuard.violations(ds);
        assertTrue(v.stream().anyMatch(s -> s.contains("与源库 schema 同名")), "实际: " + v);
    }

    @Test
    @DisplayName("四层指向不同库必须被拒——半改状态会让数据分散到两个库")
    void rejectsInconsistentTargets() {
        DataSourceProperties ds = legalConfig();
        ds.getResearch().getSchemas().setCore("zing_ccr_db_other");

        List<String> v = TargetSchemaGuard.violations(ds);
        assertTrue(v.stream().anyMatch(s -> s.contains("必须指向同一个库")),
                "单库方案下四层必须同名；只有部分改了的情况最难发现，"
                        + "页面能跑但报表缺一半。实际: " + v);
    }

    @Test
    @DisplayName("四层全部同名不算重复——这是单库方案的正常形态")
    void sameValueIsNotDuplication() {
        DataSourceProperties ds = legalConfig();
        for (var setter : List.of("stg", "core", "derived", "research")) {
            switch (setter) {
                case "stg" -> ds.getResearch().getSchemas().setStg(TARGET);
                case "core" -> ds.getResearch().getSchemas().setCore(TARGET);
                case "derived" -> ds.getResearch().getSchemas().setDerived(TARGET);
                default -> ds.getResearch().getSchemas().setResearch(TARGET);
            }
        }
        assertTrue(TargetSchemaGuard.violations(ds).isEmpty(),
                "四层同库是单库方案的要求，不得报重复。实际: "
                        + TargetSchemaGuard.violations(ds));
    }

    @Test
    @DisplayName("目标库为空值必须被拒")
    void rejectsBlankTarget() {
        DataSourceProperties ds = legalConfig();
        ds.getResearch().getSchemas().setDerived("");

        assertFalse(TargetSchemaGuard.violations(ds).isEmpty());
    }
}
