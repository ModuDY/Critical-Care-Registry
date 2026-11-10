package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 课题队列快照里「批号」的入库规整（<b>不连库</b>）。
 *
 * <p><b>为什么一个 trim 值得单独测：</b>{@code research_project.snapshot_batch}
 * 的 {@code NULL} 与 {@code ""} 必须同义（都是「当时没有记录批次」），
 * 但库里它们是两个不同的值，而下游的判法是 {@code batch != null}。
 *
 * <p>若前端提交一个没填的输入框（{@code ""}）被原样写进去，下游会拿到一个
 * <b>空批号而不是 null</b>，于是拼出 {@code AND d.load_batch = ''}——
 * <b>一行都筛不出来，而且不报错</b>。页面上看到的是「这个课题的队列 0 例」，
 * 与「这位病人真的没有派生数据」长得一模一样，没有任何现象能指出
 * 真正的原因是批号是空串。
 *
 * <p>这条测试钉的不是函数，是那个后果。
 */
class ProjectCohortBatchTest {

    @Test
    @DisplayName("空输入框必须落成 NULL，不能落成空串")
    void blankBecomesNull() {
        // 前端没填 / 后端没解析出公共批次时，提交的都是空串
        assertNull(ProjectService.blankToNull(null));
        assertNull(ProjectService.blankToNull(""));
        assertNull(ProjectService.blankToNull("   "),
                "空白串与空串同义：都不该拼出 load_batch = ''");
    }

    @Test
    @DisplayName("真批号原样保留，只去首尾空白")
    void realBatchKept() {
        assertEquals("20261109", ProjectService.blankToNull("20261109"));
        assertEquals("20261109", ProjectService.blankToNull("  20261109  "),
                "批号来自接口响应，不该带空白，但也不能因此改动它的值");
        // 批号是字符串不是数字：前导零、字母混排都可能出现，
        // 任何「转成整数再转回来」的处理都会改写它
        assertEquals("full-20261101", ProjectService.blankToNull("full-20261101"));
    }
}
