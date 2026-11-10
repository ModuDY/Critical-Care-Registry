package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 出包页「选哪份数据集」的归属守卫（<b>不连库</b>）。
 *
 * <p><b>为什么这件事值得守：</b>出包页的口径条已经写明「在给哪个课题出包」，
 * 而数据集建议清单此前把全院数据集平铺在一起、只按创建时间倒序。于是用户在
 * 两个名字相近的编码之间凭空猜；猜错的代价由 {@code project.scope} 在预检时
 * 拦下来——拦得住，但在那之前每一次都靠眼力。
 *
 * <p>这与本轮补的「批次」是同一类问题：<b>系统手里已经有「这份数据集属于
 * 哪个课题、冻在哪一批」这两个事实，却没有把它摆到做选择的地方。</b>
 * 数据不缺，缺的是把数据放到决策点上。
 */
@DisplayName("出包页数据集归属")
class PackDatasetPickTest {

    private static final Path PACK = Path.of("src/main/resources/static/app/pack.html");
    private static final Path SERVICE = Path.of("src/main/java/com/ccr/web/DatasetService.java");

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
    @DisplayName("数据集清单必须带上批次，否则「同一批」在页面上根本认不出来")
    void listCarriesSnapshotBatch() {
        String src = read(SERVICE);
        assertTrue(src.contains("snapshot_batch"),
                "数据集清单的查询里没有 snapshot_batch：出包页只能看到行数，"
                        + "同一课题的多份数据集无法按「是否同一批」区分");
        assertTrue(src.contains("r.put(\"snapshotBatch\""),
                "查询取了批次却没放进返回体，等于没取");
    }

    @Test
    @DisplayName("本课题的数据集排在建议最前，且标注归属")
    void ownDatasetsComeFirst() {
        String fn = slice(read(PACK), "async function loadDatasets()", "\n        /**");
        assertTrue(fn.contains("r.projectCode === projectCode"),
                "建议清单没有按课题分流：本课题的数据集和别人的混在一起");
        assertTrue(fn.indexOf("mine.forEach") < fn.indexOf("others.forEach"),
                "分流了但顺序没变——「本课题优先」正是这一改动的全部意义");
        assertTrue(fn.contains("本课题"),
                "选项没有标明归属，用户仍要靠猜");
    }

    @Test
    @DisplayName("本课题一份都没有时要直说，并指向能修它的那一页")
    void emptyStatesAreExplained() {
        String fn = slice(read(PACK), "async function loadDatasets()", "\n        /**");
        assertTrue(fn.contains("本课题还没有建过数据集"),
                "「本课题 0 份」与「清单读取失败」是两件事，前者要指向建数据集的地方");
        assertTrue(fn.contains("会被口径校验拦下"),
                "要预告后果，否则用户仍会去选别人的数据集然后被预检拦住");
    }
}
