package com.ccr.etl.stg;

import com.ccr.etl.Reconciliation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 取数范围（scope）的语义测试。
 *
 * <p>这些用例保护的是<b>对账的可读性</b>，而不是某项计算。
 * 背景：LIS 表 8,125 万行，本课题只用三项约 352 万行。
 * 若把白名单混进有效性过滤，每次对账都会报「7,773 万行被过滤」——
 * 一个数字巨大、永远存在、无法处理的告警。告警一旦常态化就被无视，
 * 而对账真正抓到问题（如少搬 88% 那次）时也就没人看了。
 */
class StgScopeTest {

    @Nested
    @DisplayName("scope 与 sourceFilter 的区分")
    class Separation {

        @Test
        @DisplayName("有无 scope 由 hasScope 判定，空串视为全表")
        void hasScope() {
            StgMapping all = new StgMapping("t", "s",
                    List.of(new StgMapping.Column("a", "a")), "del_flag = 0");
            assertFalse(all.hasScope(), "空 scope 表示全表，不能误判成「限定为空集」");

            StgMapping scoped = new StgMapping("t", "s",
                    List.of(new StgMapping.Column("a", "a")), "del_flag = 0", "", List.of(),
                    "lis_item_code IN ('502227')");
            assertTrue(scoped.hasScope());
        }

        @Test
        @DisplayName("scope 为 null 时归一为空串，不是 NPE")
        void nullScopeNormalized() {
            StgMapping m = new StgMapping("t", "s",
                    List.of(new StgMapping.Column("a", "a")), "del_flag = 0", "", List.of(), null);
            assertEquals("", m.scopeFilter());
            assertFalse(m.hasScope());
        }
    }

    @Nested
    @DisplayName("对账：范围外行数不进等式")
    class OutOfScopeNotInEquation {

        @Test
        @DisplayName("范围外行数再大也不影响 balanced")
        void hugeOutOfScopeStillBalanced() {
            // 源表 8,125 万，本次只取 352 万且全部入仓。
            // 若把范围外算进等式，这里会永远不通过。
            Reconciliation r = new Reconciliation("etl_stg_lis", "b1",
                    3_520_000, 3_520_000, 0, 0, List.of(),
                    77_730_000, "lis_item_code IN (...)");
            assertTrue(r.balanced(),
                    "范围外是有意不取，不该让对账失败: " + r.describeImbalance());
            assertEquals(0, r.unexplainedCount());
        }

        @Test
        @DisplayName("范围外行数出现在说明里，否则会被读成「去向不明」")
        void outOfScopeMentionedInDescription() {
            Reconciliation r = new Reconciliation("etl_stg_lis", "b1",
                    100, 100, 0, 0, List.of(), 9_900, "code IN ('502227')");

            String text = r.describeImbalance();
            assertTrue(text.contains("范围外") && text.contains("9,900")
                            || text.contains("范围外") && text.contains("9900"),
                    "必须写明范围外多少行，实得: " + text);
            assertTrue(text.contains("502227"), "应带出 scope 条件供核对: " + text);
        }

        @Test
        @DisplayName("无 scope 时说明里不出现范围外字样")
        void noScopeNoNoise() {
            Reconciliation r = new Reconciliation("t", "b1", 50, 50, 0, 0, List.of());
            assertFalse(r.describeImbalance().contains("范围外"),
                    "全表抽取不该凭空冒出范围说明");
        }

        @Test
        @DisplayName("范围外行数不能为负")
        void negativeOutOfScopeRejected() {
            assertThrows(IllegalArgumentException.class,
                    () -> new Reconciliation("t", "b1", 10, 10, 0, 0, List.of(), -5, "x"));
        }

        @Test
        @DisplayName("「范围外未知」不得以 0 呈现——必须留一条原因")
        void unknownOutOfScopeMustCarryReason() {
            // 全表 COUNT 在 8,125 万行上会超时，countOutOfScope 此时返回 -1。
            // StgExtractor 把 -1 折成 0 但【必须】补一条 reason——
            // 否则「范围外 0 行」会被读成「全表都取到了」，与事实恰好相反。
            Reconciliation folded = new Reconciliation("t", "b1", 10, 10, 0, 0,
                    List.of("范围外行数未能统计（全表 COUNT 超时），不代表范围外为空"),
                    0, "x");
            assertFalse(folded.reasons().isEmpty(),
                    "折成 0 时必须带原因，否则读者会以为范围外真的没有数据");
            assertTrue(folded.reasons().get(0).contains("不代表范围外为空"));
        }

        @Test
        @DisplayName("构造器显式拒绝负的范围外行数")
        void negativeRejected() {
            assertThrows(IllegalArgumentException.class,
                    () -> new Reconciliation("t", "b1", 10, 10, 0, 0, List.of(), -1, "x"),
                    "负数必须被拒绝，避免它进入等式");
        }
    }

    @Nested
    @DisplayName("LIS 白名单")
    class LisWhitelist {

        @Test
        @DisplayName("恰好三项，且每项都与其易混的近邻区分")
        void exactlyThreeCodes() {
            // 少一项会让 SOFA 某个器官整项缺失，多一项会白搬上百万行
            assertEquals(3, StgMappings.LIS_SOFA_CODES.size());

            // 血小板计数 502227，不是血小板比容 502228
            assertTrue(StgMappings.LIS_SOFA_CODES.contains("502227"));
            assertFalse(StgMappings.LIS_SOFA_CODES.contains("502228"),
                    "502228 是血小板比容（百分比），拿来当血小板计数会让 SOFA 凝血项全错");

            // 总胆红素 502330，不是直接 502331 / 间接 502332
            assertTrue(StgMappings.LIS_SOFA_CODES.contains("502330"));
            assertFalse(StgMappings.LIS_SOFA_CODES.contains("502331"),
                    "502331 是直接胆红素，SOFA 肝项要求总胆红素");
            assertFalse(StgMappings.LIS_SOFA_CODES.contains("502332"),
                    "502332 是间接胆红素");

            // 肌酐
            assertTrue(StgMappings.LIS_SOFA_CODES.contains("502338"));
        }

        /**
         * <b>B 院编码必须与 A 院完全不同——写死一方会让另一方静默抽 0 行。</b>
         * <p>
         * 实测 B 院是 200050 / 100010 / 100210，与 A 院的 502227 / 502330 / 502338
         * 没有任何交集。全量抽取时用 A 院编码跑 B 院，结果是
         * 「对账通过 0 = 0；范围外 22,825,989 行」——等式闭合、告警为零，
         * 而 fact_lab 从此永久为空，SOFA 凝血/肝/肾三项全缺。
         * <p>
         * 本用例同时守住三件事：两院编码不重合、B 院也是三项、按站点构造真的生效。
         */
        @Test
        @DisplayName("B 院 LIS 编码与 A 院无交集，且按站点构造真的换了 scope")
        void partnerSiteCodesAreDistinct() {
            assertEquals(3, StgMappings.LIS_SOFA_CODES_B.size(),
                    "B 院也必须恰好三项，否则 SOFA 某个器官整项缺失");

            for (String b : StgMappings.LIS_SOFA_CODES_B) {
                assertFalse(StgMappings.LIS_SOFA_CODES.contains(b),
                        "两院编码不应有交集，实测也没有：" + b
                                + " 同时出现在 A/B 两份清单里，说明有一份抄错了");
            }

            // 构造时必须真的用传入的编码，而不是内部又退回常量
            StgMapping b = StgMappings.lis(StgMappings.LIS_SOFA_CODES_B);
            assertEquals(3, b.scopeShards().size());
            for (int i = 0; i < StgMappings.LIS_SOFA_CODES_B.size(); i++) {
                assertTrue(b.shardScope(i).contains(StgMappings.LIS_SOFA_CODES_B.get(i)),
                        "第 " + i + " 片应包含 B 院编码 "
                                + StgMappings.LIS_SOFA_CODES_B.get(i) + "，实际: " + b.shardScope(i));
            }
            for (String a : StgMappings.LIS_SOFA_CODES) {
                assertFalse(b.scopeShards().toString().contains(a),
                        "用 B 院编码构造的映射里不该出现 A 院编码 " + a
                                + "——那意味着参数没被真正采用");
            }
        }

        @Test
        @DisplayName("编码为空时直接抛错，而不是退化成全表抽取")
        void emptyCodesRejected() {
            assertThrows(IllegalArgumentException.class, () -> StgMappings.lis(java.util.List.of()),
                    "空编码若退化成「不加 scope」，LIS 上亿行会让整表抽取永远跑不完；"
                            + "而且错得静默——调用方以为配了范围");
            assertThrows(IllegalArgumentException.class, () -> StgMappings.lis(null));
        }

        @Test
        @DisplayName("scope 用精确 code 而非 LIKE 模糊匹配")
        void scopeUsesExactCodes() {
            StgMapping lis = StgMappings.lis();
            assertTrue(lis.hasScope(), "LIS 必须限定范围：全表 8,125 万行，COUNT 都超时");
            assertTrue(lis.hasShards(), "code 条件在分片里");
            // 分片条件与公共 scope 都不能出现 LIKE
            for (String shard : lis.scopeShards()) {
                assertFalse(shard.contains("LIKE"),
                        "LIKE '%胆红素%' 会同时命中直接与间接胆红素，把三项混成一项；"
                                + "且实测该模式不走索引、必然 Socket timeout");
                assertTrue(shard.contains("lis_item_code"),
                        "范围条件必须落在 lis_item_code 上才能命中 idx_pili_lic_ct");
            }
        }

        @Test
        @DisplayName("scope 必须带时间窗——无窗计数实测超时")
        void scopeCarriesTimeWindow() {
            // 不加时间窗时：血小板单项 140 万行、三项合计约 350 万行，
            // 在 8,125 万行的表上 COUNT 直接 Socket timeout（实测）。
            // 加 check_time >= '2024-10-01' 后命中 idx_pili_lic_ct 第二键，2 秒返回。
            StgMapping lis = StgMappings.lis();
            assertTrue(lis.scopeFilter().contains("check_time"),
                    "缺时间窗会让抽取在千万行上超时，实得: " + lis.scopeFilter());
            assertTrue(lis.scopeFilter().contains(StgMappings.LIS_SCOPE_FROM));
        }

        @Test
        @DisplayName("时间窗起点是方案主队列起点 2024-10")
        void windowMatchesCohortStart() {
            // 与方案里 A 院完整队列起点一致。更早的检验没有可归属的停留，
            // 搬进来只会变成孤儿行，且要多扫数百万行。
            assertEquals("2024-10-01", StgMappings.LIS_SCOPE_FROM);
        }

        @Test
        @DisplayName("LIS 不在 STG 过滤 del_flag——实测慢 77–260 倍")
        void lisSkipsDelFlagInStg() {
            // 干净连接、同一数据、同行数，唯一差别是 WHERE 里有没有 del_flag：
            //   502227  无 1.3 秒 / 带 334 秒（260 倍）
            //   502330  无 3.1 秒 / 带 241 秒（ 77 倍）
            //   502338  无 2.6 秒 / 带 232 秒（ 90 倍）
            // 行数完全相同说明几乎无已删除行：过滤什么都没排除，却极贵。
            // 故搬到 CORE 层（FactLabLoader.readChunk 按 src_del_flag 过滤）。
            StgMapping lis = StgMappings.lis();
            assertTrue(lis.sourceFilter().isEmpty(),
                    "LIS 的 STG 阶段不能过滤 del_flag，实得: " + lis.sourceFilter());
            assertFalse(lis.scopeFilter().contains("del_flag"),
                    "scope 里也不能带 del_flag，否则同样要付数百秒");
        }

        @Test
        @DisplayName("例外必须有人接住：CORE 层真的在过滤 src_del_flag")
        void lisFiltersDelFlagInCore() throws Exception {
            // 「换到 CORE 过滤」不等于「不过滤」。若 CORE 忘了，
            // 源侧已删除的检验会静默进入 fact_lab，而 CORE 以上再无检查点。
            String src = java.nio.file.Files.readString(java.nio.file.Paths.get(
                    "src/main/java/com/ccr/core/FactLabLoader.java"));
            assertTrue(src.contains("src_del_flag = '0'"),
                    "FactLabLoader.readChunk 必须按 src_del_flag 过滤");
            assertTrue(src.contains("countSrcDeleted"),
                    "被排除的已删除行必须计入对账过滤数，否则差额永远悬空");
        }

        @Test
        @DisplayName("LIS 按 code 分片——IN 三项会把 ref 变 range 而超时")
        void lisShardsByCode() {
            // 同一份数据、同一索引，形状差一点就决定成败：
            //   单项 + 时间窗 + del_flag=0 → 各 9 秒级成功
            //   IN 三项 + 时间窗 + del_flag=0 → Socket timeout（range，预估 776 万行）
            // 分片让每片保持 ref 形状。
            StgMapping lis = StgMappings.lis();
            assertTrue(lis.hasShards(), "LIS 必须分片，否则 IN 三项会超时");
            assertEquals(StgMappings.LIS_SOFA_CODES.size(), lis.scopeShards().size(),
                    "每个 code 一片");
            for (String shard : lis.scopeShards()) {
                assertTrue(shard.contains("lis_item_code ="),
                        "分片条件必须是等值（ref），不能是 IN（range）: " + shard);
                assertFalse(shard.contains(" IN "), "分片内不得再用 IN");
            }
        }

        @Test
        @DisplayName("分片 scope 合并后仍含公共时间窗")
        void shardScopeKeepsCommonWindow() {
            // 分片只切 code，时间窗必须留在公共 scope 里。
            // 若时间窗进了分片条件并被漏掉，单片会变成「该 code 全时段」，
            // 回表量暴涨数倍，超时又回来了。
            StgMapping lis = StgMappings.lis();
            for (int i = 0; i < lis.scopeShards().size(); i++) {
                String s = lis.shardScope(i);
                assertTrue(s.contains("check_time"), "分片 " + i + " 丢了时间窗: " + s);
                assertTrue(s.contains(StgMappings.LIS_SCOPE_FROM));
            }
        }

        @Test
        @DisplayName("第 n 片的 scope 只含该片 code，不串到别的片")
        void shardIsolatedByCode() {
            StgMapping lis = StgMappings.lis();
            for (int i = 0; i < lis.scopeShards().size(); i++) {
                String mine = StgMappings.LIS_SOFA_CODES.get(i);
                String s = lis.shardScope(i);
                assertTrue(s.contains(mine), "分片 " + i + " 应含 " + mine);
                for (int j = 0; j < StgMappings.LIS_SOFA_CODES.size(); j++) {
                    if (j != i) {
                        assertFalse(s.contains(StgMappings.LIS_SOFA_CODES.get(j)),
                                "分片 " + i + " 串进了第 " + j + " 片的 code");
                    }
                }
            }
        }

        @Test
        @DisplayName("分片序号越界时明确报错，不静默返回空条件")
        void shardIndexOutOfBounds() {
            StgMapping lis = StgMappings.lis();
            // 静默返回空条件会让越界片变成「不带 code 的全表扫」，
            // 结果是超时或者搬进一堆无关数据。
            assertThrows(IllegalArgumentException.class, () -> lis.shardScope(-1));
            assertThrows(IllegalArgumentException.class,
                    () -> lis.shardScope(StgMappings.LIS_SOFA_CODES.size()));
        }

        @Test
        @DisplayName("LIS 用 check_time 作游标——源表 id 是随机 UUID")
        void lisCursorIsCheckTime() {
            // 实测同一 code、同一时间窗内 id 与时间毫无相关：
            //   ORDER BY id ASC  前三行 check_time = 2026-06 / 2026-10 / 2025-04
            //   ORDER BY id DESC 首行   check_time = 2026-02
            // id 是 32 位随机串而非自增序列：按它推进既无法利用索引顺序
            // （每批都要扫并排序整个 range，最终 Socket error），也不代表真实进度。
            StgMapping lis = StgMappings.lis();
            assertFalse(lis.usesDefaultCursor(),
                    "LIS 不能用 id 游标，实得: " + lis.cursorColumn());
            assertEquals("check_time", lis.cursorColumn(),
                    "check_time 在 idx_pili_lic_ct 内，分片固定 code 后天然有序");
        }

        @Test
        @DisplayName("LIS 批量降到 5,000——5 万一批实测 34.5 秒超窗口")
        void lisChunkReduced() {
            // 实测 INSERT ... LIMIT 50000 一批 34.5 秒，A 院单语句窗口约 15 秒
            // → 每批都 Socket error。5,000 一批约 3.3 秒。
            assertEquals(5_000, StgMappings.lis().chunkSize());

            // 其余表保持默认：它们只在本库内搬，不跨源库 range 扫描。
            // 全局调小会让本来 1 分钟搬完的表变成 10 分钟。
            assertEquals(50_000, StgMappings.patientInfo().chunkSize(),
                    "其余表不应被一并调小");
        }
    }

    @Nested
    @DisplayName("清理必须分批且独立连接")
    class ChunkedDelete {

        @Test
        @DisplayName("单条 DELETE 十几万行会超时，故必须带 LIMIT")
        void deleteUsesLimit() throws Exception {
            // 实测：LIS 分片一次删 15 万行 Socket timeout，20,000 行约 1–2 秒。
            // 清理失败意味着整个抽取连第一条 INSERT 都进不去，
            // 且残留行留在表里，下次重跑撞 uq_stg_lis_src——形成无法自愈的循环。
            String src = java.nio.file.Files.readString(java.nio.file.Paths.get(
                    "src/main/java/com/ccr/etl/stg/StgExtractor.java"));
            assertTrue(src.contains("DELETE_CHUNK"), "清理必须分批");
            assertTrue(src.contains("LIMIT \" + DELETE_CHUNK"), "MySQL 分支必须带 LIMIT");
        }

        @Test
        @DisplayName("清理必须用独立连接——否则与外层长事务争锁")
        void deleteUsesOwnConnection() throws Exception {
            // 实测报 Lock wait timeout exceeded：外层连接持有「清理→搬完整表」事务，
            // 内层每批新连接写同一张表，两者争同一批行。
            String src = java.nio.file.Files.readString(java.nio.file.Paths.get(
                    "src/main/java/com/ccr/etl/stg/StgExtractor.java"));
            assertTrue(src.contains("delConn"),
                    "清理必须用独立连接并提交，否则锁等待必然超时");
            assertTrue(src.contains("c.setAutoCommit(true)"),
                    "外层连接必须显式自动提交，否则它是横跨整表搬迁的长事务");
        }
    }
}
