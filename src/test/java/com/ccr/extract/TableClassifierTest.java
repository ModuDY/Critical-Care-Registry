package com.ccr.extract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 表分类与通道映射规则。 */
class TableClassifierTest {

    private final TableClassifier classifier = new TableClassifier();

    @Test
    @DisplayName("表名 ≤2 字符判为垃圾表——生产库里的测试残留（报告 §4.1）")
    void junkTable() {
        Classification c = classify("c", null, "id");

        assertEquals(TableCategory.JUNK, c.category());
        assertEquals(ExtractionMode.EXCLUDED, c.mode());
        assertTrue(c.excluded());
    }

    @Test
    @DisplayName("_scale 刻度线表必须排除，否则记录密度类 DQ 指标全部失真（报告 §4）")
    void scaleTableExcluded() {
        Classification c = classify("patient_observe_scale", null, "id", "item_value", "item_time");

        assertEquals(TableCategory.STRUCT_SCALE, c.category());
        assertEquals(ExtractionMode.EXCLUDED, c.mode());
    }

    @Test
    @DisplayName("注释含「刻度线」也判结构表——只靠后缀会漏掉命名不规范的刻度表")
    void scaleByComment() {
        Classification c = classify("patient_measure_axis", "患者-措施记录-刻度线", "id");

        assertEquals(TableCategory.STRUCT_SCALE, c.category());
    }

    @Test
    @DisplayName("_copy / _copy1 / _copy2 判冗余副本，全量接入会重复计数（报告 §6.2）")
    void copyTablesExcluded() {
        for (String t : new String[]{"patient_info_copy1", "patient_tube_copy2",
                "patient_advice_pda_copy"}) {
            Classification c = classify(t, null, "id");
            assertEquals(TableCategory.REDUNDANT_COPY, c.category(), t);
            assertEquals(ExtractionMode.EXCLUDED, c.mode(), t);
        }
    }

    @Test
    @DisplayName("config_ 字典表走全量快照")
    void dictConfigFullSnapshot() {
        Classification c = classify("config_observe_item", null, "id", "item_code", "item_name");

        assertEquals(TableCategory.DICT_CONFIG, c.category());
        assertEquals(ExtractionMode.FULL_SNAPSHOT, c.mode());
    }

    @Test
    @DisplayName("系统管理与日志表排除：sys_ 前缀、_log 后缀、QRTZ 调度表")
    void sysTablesExcluded() {
        assertEquals(TableCategory.SYS_MANAGE, classify("sys_user", null, "id").category());
        assertEquals(TableCategory.SYS_MANAGE, classify("patient_access_log", null, "id").category());
        assertEquals(TableCategory.SYS_MANAGE, classify("qrtz_triggers", null, "id").category());
    }

    @Test
    @DisplayName("有业务时间列走时间增量")
    void factWithBusinessTime() {
        for (String col : new String[]{"item_time", "check_time", "execute_time"}) {
            Classification c = classify("patient_observe_module_item_record", null, "id", col);
            assertEquals(ExtractionMode.INCREMENTAL_TIME, c.mode(), col);
            assertTrue(c.reason().contains(col), c.reason());
        }
    }

    @Test
    @DisplayName("只有审计时间 create_time 不算业务时间，仍走主键增量")
    void auditTimeIsNotBusinessTime() {
        Classification c = classify("patient_info", null, "id", "create_time", "update_time");

        assertEquals(ExtractionMode.INCREMENTAL_ID, c.mode(),
                "create_time 每张表都有，用它作高水位会让时间增量与主键增量无法区分");
    }

    @Test
    @DisplayName("_history 不得排除——它是追加写入的改值历史，正是科研要的时间序列（报告 §10.2）")
    void historyIsNotExcluded() {
        Classification c = classify("patient_observe_module_item_history", null,
                "id", "item_time");

        assertEquals(TableCategory.FACT, c.category());
        assertEquals(ExtractionMode.INCREMENTAL_TIME, c.mode());
    }

    @Test
    @DisplayName("_api 表不自动排除——是否与主表双写须院方确认（报告 §222）")
    void apiTableNeedsConfirmationButNotAutoExcluded() {
        Classification c = classify("patient_info_api", null, "id", "create_time");

        assertEquals(TableCategory.FACT, c.category(),
                "在双写未确认前自动排除，最坏结果是把唯一有数据的表漏掉");
        assertFalse(c.excluded());
    }

    @Test
    @DisplayName("排除规则优先于字典规则：同时命中时按排除处理，宁可少抽不可错抽")
    void exclusionWinsOverDict() {
        Classification c = classify("config_xxx_scale", null, "id");

        assertEquals(TableCategory.STRUCT_SCALE, c.category());
        assertEquals(ExtractionMode.EXCLUDED, c.mode());
    }

    @Test
    @DisplayName("源库表名大小写混用时判定不变")
    void caseInsensitive() {
        assertEquals(TableCategory.STRUCT_SCALE,
                classify("PATIENT_OBSERVE_SCALE", null, "id").category());
    }

    @Test
    @DisplayName("每个结论都带可追溯的依据，供对账时回答「这张表为什么没进来」")
    void everyClassificationHasReason() {
        Classification c = classify("patient_observe_scale", null, "id");

        assertNotNull(c.reason());
        assertFalse(c.reason().isBlank());
        assertTrue(c.reason().contains("§"), "依据应指回文档章节: " + c.reason());
    }

    private Classification classify(String name, String comment, String... cols) {
        return classifier.classify(new TableMeta(name, comment, Set.of(cols)));
    }
}
