package com.ccr.schedule;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 伦理到期扫描器里「不该依赖库」的那部分逻辑。
 *
 * <p><b>为什么只有纯函数与结构守卫</b>：{@code runOnce} 的主体是 SQL，
 * 真跑要连库（{@code research_project} 表 + 规则表 + 收件人表）。而这类扫描器
 * 写错时的症状与里程碑一样是「看起来正常」——
 * 窗口算错一天、漏了 {@code IS NOT NULL} 把没填到期日的课题全算成过期、
 * 或者 ctx 少放一个键导致通知静默丢弃，都不会抛异常。
 *
 * <p>这里覆盖三件不需要库就能判定的事：
 * <ul>
 *   <li>调度时刻计算（跨零点、已过时刻）；</li>
 *   <li>窗口常量（30 天而非里程碑的 7 天 —— 伦理续批流程以周计）；</li>
 *   <li><b>ctx 顶层必须含 projectCode</b>：这是已让两条规则变成死规则的真坑
 *       （{@code RULE-PACK-FAILED} 种子注释自述、{@code RULE-PACK-DONE} 由 8e0a61d 修复）。</li>
 * </ul>
 */
class EthicScannerTest {

    private static final Path ROOT = Path.of("").toAbsolutePath();

    // ------------------------------------------------------------------
    // 调度时刻
    // ------------------------------------------------------------------

    @Test
    @DisplayName("距下次扫描：今天未到 08:00 算今天，已过则算明天")
    void secondsUntilNextScan() {
        LocalDateTime before = LocalDateTime.of(2026, 12, 9, 7, 0);
        assertEquals(3600L, EthicScanner.secondsUntilNextScan(before), "07:00 → 08:00 应为 3600 秒");

        LocalDateTime exact = LocalDateTime.of(2026, 12, 9, 8, 0);
        assertEquals(86400L, EthicScanner.secondsUntilNextScan(exact),
                "正好 08:00 视为「已过」，应等到明天 08:00（86400 秒）");

        LocalDateTime after = LocalDateTime.of(2026, 12, 9, 9, 30);
        assertEquals(81000L, EthicScanner.secondsUntilNextScan(after), "09:30 → 次日 08:00 应为 81000 秒");

        // 跨月：12-31 23:00 → 次年 1-1 08:00
        LocalDateTime yearEnd = LocalDateTime.of(2026, 12, 31, 23, 0);
        assertEquals(32400L, EthicScanner.secondsUntilNextScan(yearEnd));
    }

    @Test
    @DisplayName("窗口是 30 天而不是里程碑的 7 天")
    void windowIsThirtyDays() {
        assertEquals(30, EthicScanner.DUE_WINDOW_DAYS,
                "伦理续批要排伦理委员会会议，流程以周计；7 天窗口来不及走完流程，"
                        + "等于「临期提醒」在流程上不可执行。");
    }

    @Test
    @DisplayName("扫描时刻与里程碑同为 08:00：上班时能看到")
    void scanAtEightAm() {
        assertEquals(8, EthicScanner.SCAN_AT.getHour());
        assertEquals(0, EthicScanner.SCAN_AT.getMinute());
    }

    // ------------------------------------------------------------------
    // ★ 结构守卫：ctx 顶层必须含 projectCode（已让两条规则变成死规则的真坑）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("emit 的 ctx 顶层必须放 projectCode —— 放 vars 里等于没放")
    void ctxHasProjectCodeAtTopLevel() throws IOException {
        String src = Files.readString(
                ROOT.resolve("src/main/java/com/ccr/schedule/EthicScanner.java"),
                StandardCharsets.UTF_8);

        int emitIdx = src.indexOf("private EmitOutcome emit(");
        assertTrue(emitIdx > 0, "找不到 emit 方法");
        String body = src.substring(emitIdx);

        // ctx.put("projectCode", ...) 必须出现在 ctx.put("vars", ...) 之前：
        // NotifyEngine.resolveReceivers(:451) 只从 ctx 顶层取，
        // 放在 vars 里会解析为空 → :292 判空 → unroutable++ → 0 条送达且无异常。
        int pcPos = body.indexOf("ctx.put(\"projectCode\"");
        int varsPos = body.indexOf("ctx.put(\"vars\"");
        assertTrue(pcPos > 0,
                "emit 的 ctx 顶层没有 projectCode！"
                        + "NotifyEngine.resolveReceivers(:451) 只从 ctx 顶层取它，"
                        + "缺了会解析为空、unroutable++、通知静默全部丢弃（无异常）。"
                        + "RULE-PACK-FAILED 与 RULE-PACK-DONE 都栽在这个坑里。");
        assertTrue(varsPos > pcPos,
                "projectCode 必须放在 ctx.put(\"vars\") 之前（顶层），"
                        + "放进 vars 里等于没放。");

        // 两个事件都要挂 receiverFallback：伦理过期是合规红线，
        // 「一个该收到的人都没有」不能静默算了
        assertTrue(body.contains("ctx.put(\"receiverFallback\", \"@admins\")"),
                "emit 必须挂 receiverFallback=@admins：伦理提醒的兜底不能省。");
    }

    @Test
    @DisplayName("bizCode 必须带到期日：续期后新一轮提醒不能被去重吞掉")
    void bizCodeCarriesExpireDate() throws IOException {
        String src = Files.readString(
                ROOT.resolve("src/main/java/com/ccr/schedule/EthicScanner.java"),
                StandardCharsets.UTF_8);

        int emitIdx = src.indexOf("private EmitOutcome emit(");
        String body = src.substring(emitIdx);

        int bizPos = body.indexOf("ctx.put(\"bizCode\"");
        assertTrue(bizPos > 0, "emit 必须设置 bizCode（去重键）");
        String line = body.substring(bizPos, body.indexOf('\n', bizPos));
        assertTrue(line.contains("expireDate"),
                "bizCode 必须包含到期日（projectCode + \":\" + expireDate）。"
                        + "批件续期后到期日会变，不带的话续期后的新一轮提醒会被当成重复触发吞掉。");
    }

    // ------------------------------------------------------------------
    // 扫描 SQL 的边界条件（漏了会发出假告警）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("扫描 SQL 必须同时排除：软删、无到期日、未批件")
    void scanSqlExcludesNonCandidates() throws IOException {
        String src = Files.readString(
                ROOT.resolve("src/main/java/com/ccr/schedule/EthicScanner.java"),
                StandardCharsets.UTF_8);

        String base = src.substring(src.indexOf("String base ="), src.indexOf("String sql ="));
        assertTrue(base.contains("del_flag = '0'"),
                "必须按 del_flag='0' 过滤：软删的课题不该再催办。");
        assertTrue(base.contains("ethic_expire_date IS NOT NULL"),
                "必须显式写 ethic_expire_date IS NOT NULL。"
                        + "NULL 的含义是「没填到期日」不是「已过期」，"
                        + "漏掉会把所有没填的课题算成过期，部署第一天就发出一屏假告警"
                        + "（告警疲劳的起点）。");
        assertTrue(base.contains("ethic_status = 'approved'"),
                "必须只扫 ethic_status='approved'：该列默认 'not_submitted'，"
                        + "未提交/驳回的课题即使到期日有值（脏数据）也不该催办。");
    }

    // ------------------------------------------------------------------
    // 048 规则种子
    // ------------------------------------------------------------------

    @Test
    @DisplayName("048 双方言都要有两条规则，且含存量库 UPDATE")
    void ruleSeedPresentInBothDialects() throws IOException {
        for (String file : new String[]{
                "deploy/sql/dm/048_ethic_notify_rules.sql",
                "deploy/sql/mysql/048_ethic_notify_rules.sql"}) {
            Path p = ROOT.resolve(file);
            assertTrue(Files.exists(p), file + " 不存在");
            String sql = Files.readString(p, StandardCharsets.UTF_8);

            assertTrue(sql.contains("'RULE-ETHIC-DUE'"), file + " 缺 RULE-ETHIC-DUE");
            assertTrue(sql.contains("'RULE-ETHIC-OVERDUE'"), file + " 缺 RULE-ETHIC-OVERDUE");
            assertTrue(sql.contains("'ETHIC_DUE'"), file + " 缺事件类型 ETHIC_DUE");
            assertTrue(sql.contains("'ETHIC_OVERDUE'"), file + " 缺事件类型 ETHIC_OVERDUE");

            // 事件类型必须与 EthicScanner.emit 传的一致，否则规则永不命中
            String java = Files.readString(
                    ROOT.resolve("src/main/java/com/ccr/schedule/EthicScanner.java"),
                    StandardCharsets.UTF_8);
            assertTrue(java.contains("emit(\"ETHIC_DUE\""), "EthicScanner 必须 emit ETHIC_DUE");
            assertTrue(java.contains("emit(\"ETHIC_OVERDUE\""), "EthicScanner 必须 emit ETHIC_OVERDUE");

            // 存量库迁移：030/034 的种子是 INSERT WHERE NOT EXISTS，已部署库不会重跑
            assertTrue(sql.contains("UPDATE zing_ccr_db_prod.job_notify_rule"),
                    file + " 缺存量库 UPDATE。INSERT ... WHERE NOT EXISTS 只对全新库生效，"
                            + "已部署过 030/034 的库不会重跑种子。");
            assertTrue(sql.contains("WHERE rule_code = 'RULE-ETHIC-DUE'"),
                    file + " UPDATE 必须带 rule_code 条件");
            // 幂等：条件里要比对旧值，重复执行不该重复更新
            assertTrue(sql.contains("AND (receivers"),
                    file + " UPDATE 的 WHERE 必须带旧值条件以保证幂等");

            // 过期是合规红线：URGENT + need_ack
            assertTrue(sql.contains("'URGENT'"), file + " ETHIC_OVERDUE 应为 URGENT");
            assertTrue(sql.contains("'1'") && sql.contains("need_ack"),
                    file + " ETHIC_OVERDUE 应开 need_ack=1：必须有人认领");
        }
    }

    @Test
    @DisplayName("048 不能含 || 拼接（MySQL 不支持，那是 Oracle/DM 语法）")
    void noOracleConcatOperator() throws IOException {
        for (String file : new String[]{
                "deploy/sql/dm/048_ethic_notify_rules.sql",
                "deploy/sql/mysql/048_ethic_notify_rules.sql"}) {
            String sql = Files.readString(ROOT.resolve(file), StandardCharsets.UTF_8);
            // 只查 SQL 语句部分，注释里出现「||」无妨
            String code = sql.lines()
                    .filter(l -> !l.trim().startsWith("--"))
                    .reduce("", (a, b) -> a + "\n" + b);
            assertFalse(code.contains("||"),
                    file + " 的语句里出现了 || 拼接。MySQL 的 || 是逻辑或，"
                            + "字符串拼接要用 CONCAT。030/034 的惯例是整行单字面量。");
        }
    }
}
