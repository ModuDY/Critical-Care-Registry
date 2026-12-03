package com.ccr.web.auth;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 角色-能力矩阵的契约测试。
 *
 * <p><b>为什么这张矩阵需要单测</b>：它的错法都是「静默」的。
 * 多给一项能力 → 某个角色能建数据集，而页面上看起来一切正常；
 * 少给一项 → 某个角色的按钮点了 403，而报错只会说「限管理员」。
 * 两者都不会在编译期或集成测试里暴露，只会被某个具体的人在某天撞到。
 *
 * <p>本测试逐个角色把能力清单全部断言一遍（不是只断言「关心的那几项」）：
 * 只断言 DATA_ENTRY 的话，将来有人「顺手」把 EXIT 打开给 ENTERER 也不会红。
 * 能力项数<b>不写成字面量</b>：每次新增一项都要回来改数字，改漏了就是一条
 * 永远为假的「覆盖度」断言 —— 断言本身成了维护负担，比不写更糟。
 */
class RolePolicyTest {

    @Test
    @DisplayName("ENTERER 只多一项 DATA_ENTRY，其余 10 项全 false")
    void entererOnlyHasDataEntry() {
        String r = "ENTERER";
        assertEquals("ENTERER", RolePolicy.normalize(r), "ENTERER 必须是可分配角色");
        assertEquals("数据录入员", RolePolicy.label(r));

        assertTrue(RolePolicy.can(r, RolePolicy.Capability.DATA_ENTRY));

        assertFalse(RolePolicy.can(r, RolePolicy.Capability.USER_MANAGE));
        assertFalse(RolePolicy.can(r, RolePolicy.Capability.PROJECT_WRITE));
        assertFalse(RolePolicy.can(r, RolePolicy.Capability.PROJECT_DELETE));
        assertFalse(RolePolicy.can(r, RolePolicy.Capability.DATASET_BUILD));
        assertFalse(RolePolicy.can(r, RolePolicy.Capability.DATASET_DELETE));
        assertFalse(RolePolicy.can(r, RolePolicy.Capability.EXPORT));
        assertFalse(RolePolicy.can(r, RolePolicy.Capability.PACK_CREATE));
        assertFalse(RolePolicy.can(r, RolePolicy.Capability.ETL_RUN));
        assertFalse(RolePolicy.can(r, RolePolicy.Capability.ACL_MANAGE));
        assertFalse(RolePolicy.can(r, RolePolicy.Capability.WRITE),
                "ENTERER 不是「VIEWER + 写」：它只能往一个受限入口写，不能建数据集/出包");
        assertFalse(RolePolicy.can(r, RolePolicy.Capability.LITERATURE_MANAGE),
                "文献导入改的是全院共用的参照库，不能随写权限一起下放");
    }

    @Test
    @DisplayName("ENTERER 排在角色下拉末尾（VIEWER 之后）")
    void entererAppendedLast() {
        assertEquals("ENTERER", RolePolicy.ROLES.get(RolePolicy.ROLES.size() - 1));
        assertEquals(6, RolePolicy.ROLES.size());
    }

    @Test
    @DisplayName("VIEWER 一项能力都没有（ENTERER 的唯一区别就是多了 DATA_ENTRY）")
    void viewerHasNothing() {
        for (RolePolicy.Capability cap : RolePolicy.Capability.values()) {
            assertFalse(RolePolicy.can("VIEWER", cap), "VIEWER 不该有 " + cap);
        }
    }

    @Test
    @DisplayName("ADMIN 拥有一切，含新增的 DATA_ENTRY")
    void adminHasAll() {
        for (RolePolicy.Capability cap : RolePolicy.Capability.values()) {
            assertTrue(RolePolicy.can("ADMIN", cap), "ADMIN 应有 " + cap);
        }
    }

    @Test
    @DisplayName("PI/RA 也有 DATA_ENTRY（他们本来就能建数据集，挡住只会催生绕路）")
    void piAndRaCanEnter() {
        assertTrue(RolePolicy.can("PI", RolePolicy.Capability.DATA_ENTRY));
        assertTrue(RolePolicy.can("RA", RolePolicy.Capability.DATA_ENTRY));
        assertFalse(RolePolicy.can("ANALYST", RolePolicy.Capability.DATA_ENTRY),
                "ANALYST 只做分析，不录入");
    }

    @Test
    @DisplayName("文献导入只有 ADMIN：连 PI 也没有（它改的是全院共用参照库）")
    void literatureManageIsAdminOnly() {
        assertTrue(RolePolicy.can("ADMIN", RolePolicy.Capability.LITERATURE_MANAGE));
        for (String r : new String[]{"PI", "RA", "ANALYST", "VIEWER", "ENTERER"}) {
            assertFalse(RolePolicy.can(r, RolePolicy.Capability.LITERATURE_MANAGE),
                    r + " 不该能导入文献：WRITE 管的是自己课题内的资产，"
                            + "而文献库导入一次全院检索结果都变，且没有回退路径");
        }
    }

    @Test
    @DisplayName("capabilities 快照覆盖全部能力，且键名就是枚举名")
    void capabilitiesSnapshot() {
        Map<String, Boolean> caps = RolePolicy.capabilities("ENTERER");
        assertEquals(RolePolicy.Capability.values().length, caps.size(),
                "快照必须覆盖全部能力，否则前端拿不到那一项、按钮永远不显示");
        assertEquals(Boolean.TRUE, caps.get("DATA_ENTRY"));
        assertEquals(Boolean.FALSE, caps.get("WRITE"));
        assertEquals(Boolean.FALSE, caps.get("EXPORT"));
        // 前端按枚举名取，不在前端维护第二份矩阵
        assertTrue(caps.containsKey("DATASET_BUILD"));
        // 新增项也必须真的下发，否则「上传 CSV」区块永远不显示 ——
        // 而管理员不会认为这是「权限没给」，只会认为「上传功能没做」
        assertEquals(Boolean.FALSE, caps.get("LITERATURE_MANAGE"));
        assertEquals(Boolean.TRUE, RolePolicy.capabilities("ADMIN").get("LITERATURE_MANAGE"));
    }

    @Test
    @DisplayName("历史角色 RESEARCHER 仍归一化为 RA（升级当天不能集体失权）")
    void researcherCompat() {
        assertEquals("RA", RolePolicy.normalize("RESEARCHER"));
        assertTrue(RolePolicy.can("RESEARCHER", RolePolicy.Capability.DATASET_BUILD));
    }

    @Test
    @DisplayName("未知角色降级为 VIEWER")
    void unknownFallsBackToViewer() {
        assertEquals("VIEWER", RolePolicy.normalize("SUPERMAN"));
        assertEquals("VIEWER", RolePolicy.normalize(null));
        assertEquals("VIEWER", RolePolicy.normalize("  "));
        assertFalse(RolePolicy.can("SUPERMAN", RolePolicy.Capability.WRITE));
    }
}
