package com.ccr.web.notify;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 通知「收件人解析得出来」的结构守卫。
 *
 * <p><b>为什么需要这类测试：</b>2026-12-08 核实 10 条通知规则时发现，
 * {@code RULE-PACK-DONE} 与 {@code RULE-DQ-ALERT} 两条是真发不出去的 ——
 * 规则 {@code receivers} 配了 {@code @owner}/{@code @members}，
 * 但对应 emit 的 ctx 顶层没有 {@code projectCode}，
 * 于是 {@code NotifyEngine.resolveReceivers}（:451 取 projectCode、
 * :463 缺则记 note）每次解析出空列表，:292 判空后只把 {@code unroutable} 加一，
 * <b>通知一条都不发，而且不报错</b>。
 *
 * <p>这个缺陷的形状是「看起来全对」：规则表有数据、代码有 emit 调用、
 * 日志只有一条 warn、没有异常。所以不能靠"跑一下没报错"来验，
 * 只能把「ctx 必须带得出 projectCode」写成可判定的断言。
 *
 * <p><b>这里查源码文本而不是跑 emit</b>：真跑 emit 要真库（规则表、偏好表、
 * 收件人表三张），而这几条规则的正确性完全取决于"源码里有没有把这个键放进去"
 * 这个静态事实。文本守卫能第一时间在改坏时变红，且不需要起库。
 * 它的局限也很清楚 —— 只能防"键被删掉"，防不了"键放进去但值是空串"；
 * 后者由 {@code resolveReceivers} 自己的 isBlank 分支（:463）兜住。
 */
class NotifyReceiverRouteGuardTest {

    /** 仓库根：从 target/test-classes 往上两级 */
    private static final Path ROOT = Path.of("").toAbsolutePath().getParent() != null
            ? Path.of("").toAbsolutePath()
            : Path.of(".");

    private static String read(String relative) throws IOException {
        return Files.readString(ROOT.resolve(relative), StandardCharsets.UTF_8);
    }

    /** 取某个 emit("EVENT", ctx) 之前 3000 字符内的 ctx 构造段，够覆盖所有 ctx.put 与注释 */
    private static String ctxWindowBefore(String source, String eventType) {
        int idx = source.indexOf("emit(\"" + eventType + "\"");
        assertTrue(idx > 0, "源码里找不到 emit(\"" + eventType + "\")，请确认事件名未改");
        int from = Math.max(0, idx - 3000);
        return source.substring(from, idx);
    }

    @Test
    @DisplayName("PACK_DONE 的 ctx 必须带得出课题：有 projectCode 或退到 @admins")
    void packDoneCtxCanRoute() throws IOException {
        String src = read("src/main/java/com/ccr/web/stats/pack/PackService.java");
        String window = ctxWindowBefore(src, "PACK_DONE");

        boolean hasProjectCode = window.contains("ctx.put(\"projectCode\"");
        boolean hasFallback = window.contains("ctx.put(\"receiverFallback\"");
        assertTrue(hasProjectCode || hasFallback,
                "PACK_DONE 的 ctx 既没有 projectCode 也没有 receiverFallback。"
                        + "规则 RULE-PACK-DONE 的 receivers 是 @owner,@members，"
                        + "而 resolveReceivers 只从 ctx 顶层取 projectCode ——"
                        + "缺了它通知会静默全部丢弃（unroutable++，无异常）。"
                        + "补 store.projectCodeOf(datasetCode) 或 ctx.put(\"receiverFallback\", \"@admins\")。");

        if (hasProjectCode) {
            // 有 projectCode 就必须同时有 fallback 分支：project_code 在
            // research_dataset 里是可空列（015_research_project.sql:44），
            // 空时仍然发不出去，必须有兜底
            assertTrue(hasFallback,
                    "PACK_DONE 补了 projectCode 却没有 receiverFallback 兜底。"
                            + "research_dataset.project_code 允许为 NULL（015:44），"
                            + "空值时 @owner 仍解析为空、通知静默丢失。");

            // 【为什么还要验 if/else 形状】变异实验发现：把 ctx.put("projectCode")
            // 整行删掉、只留无条件的 receiverFallback，上面两条断言依然全过 ——
            // 因为通知确实还发得出去（全发给管理员），但课题成员从此收不到自己的包，
            // 语义已退化而测试无声。所以必须要求两者构成条件分支：
            //   if (projCode != null) { ctx.put("projectCode", ...); } else { ctx.put("receiverFallback", ...); }
            int pcPos = window.indexOf("ctx.put(\"projectCode\"");
            int fbPos = window.indexOf("ctx.put(\"receiverFallback\"");
            int elsePos = window.lastIndexOf("} else {");
            assertTrue(elsePos > 0 && elsePos < Math.min(pcPos, fbPos) + 200,
                    "PACK_DONE 的 projectCode 与 receiverFallback 必须写在 if/else 里"
                            + "（查得到课题就发给课题成员，查不到才退到 @admins）。"
                            + "若两者并列无条件执行，等于所有包就绪通知都退化成管理员广播，"
                            + "课题成员收不到 —— 通知仍算\"发出去了\"，缺陷不会被任何断言发现。");
        }
    }

    @Test
    @DisplayName("DQ_ALERT 的规则收件人不能是 @owner/@members（DqRunner 没有课题维度）")
    void dqAlertRuleReceiversNotOwner() throws IOException {
        // 双方言种子都必须改，只改一边等于只修一半环境
        for (String file : new String[]{
                "deploy/sql/dm/030_notify.sql",
                "deploy/sql/mysql/030_notify.sql"}) {
            String sql = read(file);
            Matcher m = Pattern.compile(
                    "SELECT\\s+'RULE-DQ-ALERT'[^;]*?;", Pattern.DOTALL).matcher(sql);
            assertTrue(m.find(), file + " 里找不到 RULE-DQ-ALERT 的插入语句");

            String stmt = m.group();
            assertFalse(stmt.contains("'@owner'"),
                    file + " 的 RULE-DQ-ALERT 仍配 '@owner'。"
                            + "DqRunner.emitAlert 的 ctx 只有 bizType/bizCode/actor，"
                            + "是全局质控扫描、没有 projectCode，@owner 永远解析为空。"
                            + "应配 '@admins'（与 RULE-ETL-FAILED 一致）。");
            assertFalse(stmt.contains("'@members'"),
                    file + " 的 RULE-DQ-ALERT 配了 '@members'，同样需要 projectCode，会解析为空。");
            assertTrue(stmt.contains("'@admins'"),
                    file + " 的 RULE-DQ-ALERT 收件人应为 '@admins'。");
        }
    }

    @Test
    @DisplayName("已有部署的库要靠 047 迁移修正，不能只改 030 种子")
    void dqFixMigrationExists() throws IOException {
        // 030 的种子是 INSERT ... WHERE NOT EXISTS，存量库不会重跑，
        // 只改种子等于"新装的库对、老库照旧发不出去"
        for (String file : new String[]{
                "deploy/sql/dm/047_notify_fix_dq_receivers.sql",
                "deploy/sql/mysql/047_notify_fix_dq_receivers.sql"}) {
            Path p = ROOT.resolve(file);
            assertTrue(Files.exists(p),
                    file + " 不存在。改了 030 种子只对全新库生效，"
                            + "已部署过 030 的库仍是 receivers='@owner'，需要 UPDATE 迁移脚本。");
            String sql = Files.readString(p, StandardCharsets.UTF_8);
            assertTrue(sql.contains("UPDATE"), file + " 应该是 UPDATE 语句");
            assertTrue(sql.contains("RULE-DQ-ALERT"), file + " 应针对 RULE-DQ-ALERT");
            assertTrue(sql.contains("'@admins'"), file + " 应收件人改为 '@admins'");
            // 幂等：重复执行不该重复更新
            assertTrue(sql.contains("AND receivers"), file + " WHERE 需要带旧值条件以保证幂等");
        }
    }
}
