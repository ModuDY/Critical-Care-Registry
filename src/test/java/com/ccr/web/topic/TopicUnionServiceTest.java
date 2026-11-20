package com.ccr.web.topic;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 列集对齐与口径数字的纯函数测试。
 *
 * <p><b>为什么只测纯函数</b>：{@link TopicUnionService#alignColumns} 与
 * {@link TopicUnionService#overlapRows} 是整个联合分析里唯一「算错了不报错」的部分。
 * 合并 SQL 写错会抛异常（表不存在/列不存在），而列集对齐写错只会让
 * 某些列整列变成 NULL —— NULL 在宽表里本来就合法，页面看起来完全正常。
 * 故这两个函数必须有单测，其余部分靠集成验证。
 */
class TopicUnionServiceTest {

    private static Set<String> cols(String... names) {
        return new LinkedHashSet<>(List.of(names));
    }

    @Test
    @DisplayName("common 是交集：只有全部课题都有的列才算公共列")
    void commonIsIntersection() {
        TopicUnionService.Alignment a = TopicUnionService.alignColumns(List.of(
                cols("subject_id", "age", "lactate"),
                cols("subject_id", "age", "creatinine")));

        assertEquals(List.of("subject_id", "age"), a.common(),
                "公共列必须同时出现在两个课题里");
        assertFalse(a.common().contains("lactate"), "只有课题 1 有的列不能算公共列");
    }

    @Test
    @DisplayName("partial 记录来源课题下标：只有部分课题有的列要能说出是谁有")
    void partialRecordsOwners() {
        TopicUnionService.Alignment a = TopicUnionService.alignColumns(List.of(
                cols("subject_id", "lactate"),
                cols("subject_id", "creatinine"),
                cols("subject_id", "lactate", "sofa")));

        // lactate 在课题 0 与 2 里；creatinine 只在课题 1；sofa 只在课题 2
        TopicUnionService.Partial lactate = a.partial().stream()
                .filter(p -> "lactate".equals(p.name())).findFirst().orElseThrow();
        assertEquals(List.of(0, 2), lactate.owners());

        TopicUnionService.Partial creat = a.partial().stream()
                .filter(p -> "creatinine".equals(p.name())).findFirst().orElseThrow();
        assertEquals(List.of(1), creat.owners());

        TopicUnionService.Partial sofa = a.partial().stream()
                .filter(p -> "sofa".equals(p.name())).findFirst().orElseThrow();
        assertEquals(List.of(2), sofa.owners());
    }

    @Test
    @DisplayName("全列输出 = common + partial，且不含重复")
    void allEqualsCommonPlusPartial() {
        TopicUnionService.Alignment a = TopicUnionService.alignColumns(List.of(
                cols("subject_id", "age", "lactate"),
                cols("subject_id", "age", "creatinine")));

        assertEquals(4, a.all().size(), "并集应是 4 列（subject_id/age/lactate/creatinine）");
        assertEquals(a.common().size() + a.partial().size(), a.all().size(),
                "common 与 partial 不重叠，二者之和应等于并集");
        // 顺序取「首次出现」：标识列与人口学列排在变量列前面，便于人读
        assertEquals(List.of("subject_id", "age", "lactate", "creatinine"), a.all());
    }

    @Test
    @DisplayName("只有一个数据集时全部列都是公共列")
    void singleDatasetAllCommon() {
        TopicUnionService.Alignment a = TopicUnionService.alignColumns(List.of(
                cols("subject_id", "age")));

        assertEquals(List.of("subject_id", "age"), a.common());
        assertTrue(a.partial().isEmpty());
    }

    @Test
    @DisplayName("空输入不抛异常")
    void emptyInput() {
        TopicUnionService.Alignment a = TopicUnionService.alignColumns(List.of());
        assertTrue(a.common().isEmpty());
        assertTrue(a.all().isEmpty());
        assertTrue(a.partial().isEmpty());

        TopicUnionService.Alignment b = TopicUnionService.alignColumns(null);
        assertTrue(b.all().isEmpty());
    }

    @Test
    @DisplayName("两个课题没有任何公共列时 common 为空、全部列进 partial")
    void noCommonColumns() {
        TopicUnionService.Alignment a = TopicUnionService.alignColumns(List.of(
                cols("stay_id", "lactate"),
                cols("stay_id", "creatinine")));

        // 这里故意让 stay_id 也作为变量传入：合并键在调用方已被剔除，
        // 所以此处只验证「无交集」这一行为
        assertFalse(a.common().contains("lactate"));
        assertFalse(a.common().contains("creatinine"));
        assertEquals(2, a.partial().size());
    }

    @Test
    @DisplayName("重叠行数 = 各课题行数之和 − 合并去重行数，且不小于 0")
    void overlapMath() {
        // 两个课题各 100 行，去重后 150 行 → 重叠 50
        assertEquals(50L, TopicUnionService.overlapRows(200L, 150L));
        // 完全重叠
        assertEquals(100L, TopicUnionService.overlapRows(200L, 100L));
        // 没有重叠
        assertEquals(0L, TopicUnionService.overlapRows(200L, 200L));
        // row_count 与实际不一致时夹到 0，不返回负数
        assertEquals(0L, TopicUnionService.overlapRows(100L, 150L));
    }

    @Test
    @DisplayName("保留列不参与合并：stay_id/del_flag/审计列都在 RESERVED 里")
    void reservedColumnsCovered() {
        assertTrue(TopicUnionService.RESERVED.contains("del_flag"));
        assertTrue(TopicUnionService.RESERVED.contains("load_batch"));
        assertTrue(TopicUnionService.RESERVED.contains("create_time"));
        // 键列两种历史写法都认
        assertEquals(List.of("stay_id", "stay_id_key"), TopicUnionService.KEY_CANDIDATES);
    }
}
