package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 变量页两处口径守卫：<b>批次要真的传下去，详情要真的有人调</b>（不连库）。
 *
 * <p><b>一、批次不能只报不用。</b>{@code ApiController.scopeArg()} 把课题的派生批次
 * 解析成 {@code ScopeArg.batch()}，{@code withScope()} 又把它写进响应体
 * （{@code snapshotBatch}）。但两个变量端点在 2026-11-10 之前只把 {@code arg.filter}
 * 交给服务，{@code arg.batch()} 一路没人用——于是出现「响应写着批次 20261109、
 * SQL 却没钉批次」：含 SOFA / APACHE II / KDIGO 区间的条件在
 * {@code CohortFilterSql} 里是子查询谓词，不钉批次就是跨批次取 MAX。
 * 页面会把这个批号当成事实展示，而它只是一个被丢弃的字符串。
 *
 * <p><b>二、详情接口不能没有消费者。</b>{@code /api/variables/{module}/detail}
 * 有完整的口径支持（{@code filter} + {@code projectCode}），但页面此前只调
 * {@code /stats}。一条没人走的路不会报错，只会在被重新接上时带着旧假设复活。
 */
@DisplayName("变量页口径守卫")
class VariableScopeGuardTest {

    private static final Path API = Path.of("src/main/java/com/ccr/web/ApiController.java");
    private static final Path PAGE = Path.of("src/main/resources/static/app/variables.html");

    static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("读不到 " + p, e);
        }
    }

    static String slice(String src, String from, String to) {
        int a = src.indexOf(from);
        assertTrue(a >= 0, "源码里找不到「" + from + "」——措辞变了就更新这条断言的锚点");
        int b = src.indexOf(to, a + from.length());
        assertTrue(b > a, "找不到结束锚点「" + to + "」");
        return src.substring(a, b);
    }

    @Test
    @DisplayName("覆盖率端点必须把课题批次交给服务，不能只写进响应")
    void statsPassesBatch() {
        String body = slice(read(API), "public Map<String, Object> variableStats", "\n    /**");
        assertTrue(body.contains("arg.batch()"),
                "stats 只传了 filter：响应体写着批次，而 SQL 没钉批次——"
                        + "含评分区间的条件会跨批次取 MAX");
    }

    @Test
    @DisplayName("详情端点同样要传批次")
    void detailPassesBatch() {
        String body = slice(read(API), "public Map<String, Object> variableDetail", "\n    /**");
        assertTrue(body.contains("arg.batch()"),
                "detail 只传了 filter：与覆盖率并排显示时，两者可能来自不同批次");
    }

    @Test
    @DisplayName("页面必须真的调详情接口，且与覆盖率共用同一份口径串")
    void pageConsumesDetailWithSameScope() {
        String src = read(PAGE);
        assertTrue(src.contains("/detail"),
                "页面没有调用详情接口：这条路径没有消费者，"
                        + "「点开一个变量看取值分布」在界面上根本做不到");
        // 口径串必须只有一处实现：两处各拼一遍，迟早出现「覆盖率按队列、详情按全库」
        int calls = src.split("scopeQs\\(\\)", -1).length - 1;
        assertTrue(calls >= 3,
                "口径串应只有一处实现并被 stats / detail 共用（函数定义 1 次 + 调用 ≥2 次），"
                        + "实际出现 " + calls + " 次");
        assertFalse(src.contains("'?filter=' + encodeURIComponent(filter)"),
                "页面里又出现了一处手拼的 filter 查询串——口径定义被复制了第二份");
    }
}
