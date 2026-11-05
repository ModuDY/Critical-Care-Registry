package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 性能索引补丁的交付约束。
 *
 * <p><b>为什么这需要测试：</b>017_perf_index.sql 会在
 * {@code fact_observation}（1,812 万行 / 8 GB）上建索引，
 * 那是一次全表扫描 + 排序。它<b>必须按需执行</b>，绝不能：
 * <ul>
 *   <li>被加进 {@code install.sh} 的 {@code SQL_FILES}（部署时自动跑）；</li>
 *   <li>被拼进 {@code install-all.sql}（DBA 一条命令跑完所有初始化）。</li>
 * </ul>
 *
 * <p>这两条约束都无法靠「看一眼脚本」保证 —— 改动发生在
 * {@code install.sh} 与 {@code tools/pack.js} 里，
 * 而它们与 SQL 文件本身相距很远。一次不小心的「补进清单」，
 * 后果是某次部署在业务时段把 buffer pool 刷穿，
 * 且事后很难想到是「初始化脚本里带了一条建索引」。
 */
class PerfIndexScriptTest {

    private static final Path ROOT = Path.of(".");

    @Test
    @DisplayName("017 必须存在于两套方言下，且是真正的建索引语句")
    void scriptExistsBothDialects() throws Exception {
        for (String d : new String[]{"mysql", "dm"}) {
            Path p = ROOT.resolve("deploy/sql/" + d + "/017_perf_index.sql");
            assertTrue(Files.exists(p), "缺少 " + d + " 的 017 脚本: " + p);
            String sql = Files.readString(p, StandardCharsets.UTF_8);

            // 必须真的建索引，否则这份脚本毫无意义
            assertTrue(sql.contains("CREATE INDEX"), d + " 应含 CREATE INDEX");
            // 覆盖索引的关键：把 stay_id 并入，使 COUNT(DISTINCT stay_id) 不回表
            assertTrue(sql.contains("idx_fact_obs_item_stay"),
                    d + " 应含 fact_observation 的覆盖索引");
        }
    }

    @Test
    @DisplayName("017 不得出现在 install.sh 的自动执行清单 SQL_FILES 中")
    void notInInstallSqlFiles() throws Exception {
        String sh = Files.readString(ROOT.resolve("deploy/install.sh"),
                StandardCharsets.UTF_8);

        // 定位 SQL_FILES=( ... ) 块，只在块内检查
        int start = sh.indexOf("SQL_FILES=(");
        assertTrue(start > 0, "install.sh 里应存在 SQL_FILES 清单");
        int end = sh.indexOf(")", start);
        String block = sh.substring(start, end);

        assertFalse(block.contains("017_perf_index"),
                "017 是大表建索引脚本，绝不能被部署流程自动执行。"
                        + "它会扫 8 GB 表并长期占用 I/O");

        // 但也要求它被登记为可选脚本，否则运维不知道它存在
        assertTrue(sh.contains("OPTIONAL_SQL_FILES"),
                "install.sh 应显式登记可选脚本，让运维知道 017 存在但需手动执行");
    }

    @Test
    @DisplayName("pack.js 合成 install-all.sql 时必须排除不该自动跑的三类脚本")
    void packExcludesOptionalFromInstallAll() throws Exception {
        String js = Files.readString(ROOT.resolve("tools/pack.js"),
                StandardCharsets.UTF_8);

        // 排除清单由三类脚本组成，缺任何一类都会让 install-all.sql 变成危险文件：
        //   017 大表建索引   —— 一条命令就在 8GB 表上建索引
        //   018 真实 DELETE  —— 初始化脚本里出现删数据语句，存量库重跑会真删
        //   020 存量库升级   —— 重建整表，全新库跑它纯属浪费，存量库跑它要停 ETL
        //
        // 原先这里断言字面量 "OPTIONAL_SQL"，锁定的是变量名；
        // 改名后测试失败但语义没变。故改为断言「排除清单内容」与「filter 引用它」，
        // 这样以后再改名不会被误报，而漏掉某一类脚本仍会被抓住。
        assertTrue(js.contains("BUNDLE_EXCLUDED"),
                "pack.js 应定义 install-all.sql 的排除清单");
        assertTrue(js.contains("!BUNDLE_EXCLUDED.includes(f)"),
                "合成 install-all.sql 的 readdir 必须显式排除该清单");

        for (String script : new String[]{
                "017_perf_index.sql", "018_factor_batch_dedup.sql",
                "020_fact_pk_drop_batch.sql"}) {
            assertTrue(js.contains("'" + script + "'"),
                    "排除清单必须包含 " + script
                            + "，否则它会被拼进 install-all.sql 并被 DBA 一条命令执行");
        }
    }

    @Test
    @DisplayName("索引脚本必须写清代价与回滚方式——它不是纯收益")
    void documentsCostAndRollback() throws Exception {
        for (String d : new String[]{"mysql", "dm"}) {
            String sql = Files.readString(
                    ROOT.resolve("deploy/sql/" + d + "/017_perf_index.sql"),
                    StandardCharsets.UTF_8);
            // 加索引会拖慢装载，这个前提必须写在脚本里，
            // 否则运维只看到「优化」看不到代价，会直接在生产上跑
            assertTrue(sql.contains("DROP INDEX"),
                    d + " 必须给出回滚语句，否则加错了无法快速撤销");
            assertTrue(sql.contains("缓冲") || sql.contains("buffer")
                            || sql.contains("吞吐"),
                    d + " 必须说明加索引对装载吞吐的代价");
        }
    }
}
