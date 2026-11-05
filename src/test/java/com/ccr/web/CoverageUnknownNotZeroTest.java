package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「未统计」不得被渲染成「0」。
 *
 * <p><b>为什么需要这个测试（2026-11-05 实测）：</b>
 * 用户看到血气 35 项全部「覆盖 0 / 6623，共 0 条记录」，
 * 而同一页面另一处显示 {@code fact_bloodgas} 有 182,395 条 PaO2/FiO2 记录。
 * 两者自相矛盾，且<b>页面上没有任何错误提示</b>。
 *
 * <p>根因在 {@code VariableService} 的一行三元表达式：
 * <pre>
 *   long covered = cov == null ? 0 : cov[0];
 *   long rows    = cov == null ? 0 : cov[1];
 * </pre>
 * {@code cov == null} 有两种完全相反的含义：
 * <ol>
 *   <li>SQL 跑成功、结果里确实没有该 item_id → <b>这个变量真的一行都没有</b>；</li>
 *   <li>该 item_id 所在批次超时/报错 → <b>我们根本不知道它有多少行</b>。</li>
 * </ol>
 * 原实现把 ② 也填成 0，于是「没查成」被显示成「确实没数据」。
 * 一个失败的批次会让整批指标看起来「全都没采」，而这正是本项目
 * 反复要避免的失效模式：<b>把未知显示成一个确定的值</b>。
 *
 * <p><b>本测试的边界：</b>它是源码与前端行为的静态约束，不连库。
 * 它保证「区分两种 0」的机制不会被后续改动无意删掉，
 * 但无法验证真实 SQL 的执行结果 —— 那仍需真库联调。
 */
class CoverageUnknownNotZeroTest {

    private static final Path SERVICE =
            Path.of("src/main/java/com/ccr/web/VariableService.java");
    private static final Path PAGE =
            Path.of("src/main/resources/static/app/variables.html");

    private static String read(Path p) throws Exception {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("后端必须把失败批次的 item_id 单独带出，不能只返回空 map")
    void failedBatchIdsAreTracked() throws Exception {
        String code = read(SERVICE);

        assertTrue(code.contains("failedIds"), "必须记录哪些 item_id 未统计到");
        assertTrue(code.contains("CoverageResult"),
                "覆盖率结果需要区分 data 与 failedIds 两部分");
        assertTrue(code.contains("failed.addAll(batch)"),
                "批次失败时必须把该批全部 id 记为未统计，而不是静默跳过");

        // 反例：不允许「未统计」在没有 notCounted 标记的情况下落到 else 分支。
        // 注意不能简单断言 "cov == null ? 0" 不存在 —— 该写法在「确认查过、
        // 确实没有」的 else 分支里是合法的（此时 0 就是事实）。
        // 要断言的是：填 0 之前必须先排除 failedIds。
        int guard = code.indexOf("res.failedIds().contains(id)");
        int zeroFill = code.indexOf("long covered = cov == null ? 0 : cov[0];");
        assertTrue(guard >= 0, "必须先判断该 id 是否属于失败批次");
        assertTrue(zeroFill >= 0, "正常分支仍需按 0 填充");
        assertTrue(guard < zeroFill,
                "顺序错了：必须先排除失败批次，再填 0。"
                        + "否则「未统计」会被伪装成「确实没数据」。");
    }

    @Test
    @DisplayName("未统计项必须输出 notCounted 标记，且不带 0 值")
    void notCountedIsFlagged() throws Exception {
        String code = read(SERVICE);

        assertTrue(code.contains("row.put(\"notCounted\", true)"),
                "未统计项要有显式标记，前端才能区别渲染");
        assertTrue(code.contains("row.put(\"covered\", null)"),
                "未统计项不能填 0 —— 0 是一个会被当真的确定值");
        assertTrue(code.contains("row.put(\"factRows\", null)"),
                "同理，行数也不能填 0");
    }

    @Test
    @DisplayName("前端遇到 notCounted 要显示「未统计」而不是 0")
    void frontendRendersUnknown() throws Exception {
        String page = read(PAGE);

        assertTrue(page.contains("it.notCounted"),
                "前端必须判断 notCounted 标记");
        assertTrue(page.contains("未统计"),
                "未统计项的文字要明确写「未统计」，不能显示 0");
        assertTrue(page.contains("不代表没有数据"),
                "必须说明「未统计 ≠ 没数据」，否则用户仍会误读");
    }
}
