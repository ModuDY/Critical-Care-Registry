package com.ccr.web.home;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 运营内容长度校验的边界断言。
 *
 * <p><b>为什么要单测这两条上限</b>：它们的唯一用途是把「库层截断」换成
 * 「一句人话」。库层报错在不同方言上完全不一样 —— MySQL 是
 * {@code Data too long for column}，DM 是截断类 {@code -6169}，
 * 而现场看到的只是"保存失败：数据截断"，没人知道是标题太长。
 * 既然目的是文案，就该按文案断死。
 *
 * <p>另一条容易被忽略的事实：DM 侧 {@code VARCHAR(n)} 在
 * {@code LENGTH_IN_CHAR=0} 下按字节计，中文占 3 字节。所以「库里写 200」
 * 从来不等于「用户能填 200 字」。上限取 100 是按首页一行横幅的显示宽度定的。
 */
class HomeContentLimitTest {

    @Test
    @DisplayName("标题 100 字通过、101 字拒绝，文案带出当前字数")
    void titleBoundary() {
        assertNull(HomeService.checkTextLength("标".repeat(100), "正文"));
        String err = HomeService.checkTextLength("标".repeat(101), "正文");
        assertEquals("标题最多 100 字，当前 101 字", err);
    }

    @Test
    @DisplayName("正文 20000 字通过、20001 字拒绝，并提示长文该走哪里")
    void bodyBoundary() {
        assertNull(HomeService.checkTextLength("标题", "字".repeat(20000)));
        String err = HomeService.checkTextLength("标题", "字".repeat(20001));
        assertTrue(err != null && err.startsWith("正文最多 20000 字，当前 20001 字"),
                "实际：" + err);
        assertTrue(err.contains("文档"), "提示里要给出替代路径，否则用户只会删字：" + err);
    }

    @Test
    @DisplayName("正文为空/未填不报错：公告可以只有标题，链接类内容本来就没有正文")
    void nullBodyIsAllowed() {
        assertNull(HomeService.checkTextLength("标题", null));
    }

    @Test
    @DisplayName("标题先于正文报错：两个都超限时报标题，用户改完标题再改正文")
    void titleReportedFirst() {
        String err = HomeService.checkTextLength("标".repeat(101), "字".repeat(30000));
        assertTrue(err != null && err.startsWith("标题最多"), "实际：" + err);
    }
}
