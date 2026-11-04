package com.ccr.web.cohort;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fromBody} 入口的解析行为。
 *
 * <p><b>为什么要单独测这一条入口：</b>数据集构建接口从请求体的嵌套字段取
 * {@code filter}，走的是对象路径而非 {@code ?filter=} 字符串路径。
 * 如果两条路径各自解析，将来加一个字段时很容易只改一处，
 * 于是某个入口悄悄认了未知字段却没报错 —— 而「拼错的字段名被静默跳过」
 * 正是 {@link CohortFilterParser} 开头列出的头号危险。
 */
class CohortFilterBodyParseTest {

    @Test
    @DisplayName("null 表示不筛选，而不是报错")
    void nullMeansNoFilter() {
        CohortFilter f = CohortFilterParser.fromBody(null);

        assertTrue(f.isEmpty(), "null 应等价于「不筛选」");
    }

    @Test
    @DisplayName("空 Map 同 null，都是不筛选")
    void emptyMapMeansNoFilter() {
        assertTrue(CohortFilterParser.fromBody(Map.of()).isEmpty());
    }

    @Test
    @DisplayName("Map 里的字段被正确取出，与字符串入口结果一致")
    void mapParsesSameAsString() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ageMin", 18);
        body.put("ageMax", 65);
        body.put("genders", List.of("女"));
        body.put("sofaMin", 8);

        CohortFilter fromMap = CohortFilterParser.fromBody(body);
        // 同一份条件的字符串形态必须解析出同样的结果，否则两个接口的
        // 「按 SOFA≥8 筛」会筛出不同的人
        CohortFilter fromString = CohortFilterParser.parse(
                "{\"ageMin\":18,\"ageMax\":65,\"genders\":[\"女\"],\"sofaMin\":8}");

        assertEquals(fromString.ageMin(), fromMap.ageMin());
        assertEquals(fromString.ageMax(), fromMap.ageMax());
        assertEquals(fromString.sofaMin(), fromMap.sofaMin());
        assertEquals(fromString.genders(), fromMap.genders());
    }

    @Test
    @DisplayName("未知字段照样报错——对象入口不得成为绕过白名单的后门")
    void unknownFieldStillRejected() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agMin", 18); // 拼错：少了 e

        CohortFilterParser.InvalidFilterException ex = assertThrows(
                CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.fromBody(body));

        assertTrue(ex.getMessage().contains("agMin"), ex.getMessage());
    }

    @Test
    @DisplayName("区间颠倒照样报错，不静默交换")
    void invertedRangeRejected() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ageMin", 80);
        body.put("ageMax", 20);

        CohortFilterParser.InvalidFilterException ex = assertThrows(
                CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.fromBody(body));

        assertTrue(ex.getMessage().contains("年龄"), ex.getMessage());
    }

    @Test
    @DisplayName("字符串入口传入对象字面量也能用")
    void stringInputStillWorks() {
        CohortFilter f = CohortFilterParser.fromBody("{\"kdigoMin\":1}");

        assertEquals(1, f.kdigoMin());
    }

    @Test
    @DisplayName("非 Map 非 String 的类型明确报错，而不是猜")
    void wrongTypeRejected() {
        CohortFilterParser.InvalidFilterException ex = assertThrows(
                CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.fromBody(List.of(1, 2, 3)));

        assertTrue(ex.getMessage().contains("JSON 对象"), ex.getMessage());
    }
}
