package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 立题（pico）三项校验的守护（<b>不连库</b>）。
 *
 * <p>守的是这件事：「立题完成」的唯一内容是主终点 / 证据层级 / 不做这三项，
 * 而这三个字段必须先能写成结构化 evidence，才谈得上「完成」。
 * 若服务端接受一份缺项或根本不是 JSON 的 evidence，工作台就会出现
 * 「这一步已完成、三个输入框却是空的」——那正是这次改造要消掉的缺陷。
 *
 * <p>用直接断言文案里的缺失项名而不是断言整句：整句会随文案微调而碎，
 * 而「告诉用户还差哪几项」是这条校验唯一有意义的输出。
 */
class ProjectStepPicoTest {

    private static String ev(String outcome, String level, String avoid) {
        return "{\"outcome\":\"" + outcome + "\",\"level\":\"" + level + "\",\"avoid\":\"" + avoid + "\"}";
    }

    @Test
    @DisplayName("三项齐全：返回 null（合法）")
    void completeIsValid() {
        assertNull(ProjectService.picoEvidenceError(
                ev("差异的可加分解量表", "E1", "不得报两院 AKI 发生率差异")));
    }

    @Test
    @DisplayName("多出无关字段不影响判定")
    void extraKeysAreIgnored() {
        assertNull(ProjectService.picoEvidenceError(
                "{\"outcome\":\"x\",\"level\":\"E2\",\"avoid\":\"y\",\"extra\":123}"));
    }

    @Test
    @DisplayName("缺主终点：文案点名缺的是主终点")
    void missingOutcome() {
        String msg = ProjectService.picoEvidenceError(ev("", "E1", "不得做 A"));
        assertTrue(msg != null && msg.contains("主终点"), String.valueOf(msg));
        assertTrue(!msg.contains("证据层级"), "不应把没缺的项也报出来：" + msg);
    }

    @Test
    @DisplayName("缺「不做」：文案点名缺的是不做")
    void missingAvoid() {
        String msg = ProjectService.picoEvidenceError(ev("某个量", "E1", ""));
        assertTrue(msg != null && msg.contains("不做"), String.valueOf(msg));
    }

    @Test
    @DisplayName("缺两项：文案把两项都列出来")
    void missingTwo() {
        String msg = ProjectService.picoEvidenceError(ev("某个量", "", " "));
        assertTrue(msg != null && msg.contains("证据层级") && msg.contains("不做"),
                String.valueOf(msg));
    }

    @Test
    @DisplayName("字段值只有空白也算缺项")
    void blankValueCountsAsMissing() {
        String msg = ProjectService.picoEvidenceError(
                "{\"outcome\":\"   \",\"level\":\"E1\",\"avoid\":\"y\"}");
        assertTrue(msg != null && msg.contains("主终点"), String.valueOf(msg));
    }

    @Test
    @DisplayName("非字符串值（数字/对象）不算填了")
    void nonTextValueCountsAsMissing() {
        String msg = ProjectService.picoEvidenceError(
                "{\"outcome\":123,\"level\":{\"v\":\"E1\"},\"avoid\":\"y\"}");
        assertTrue(msg != null && msg.contains("主终点") && msg.contains("证据层级"),
                String.valueOf(msg));
    }

    @Test
    @DisplayName("不是 JSON：返回可读文案，不抛异常")
    void malformedJsonDoesNotThrow() {
        String msg = ProjectService.picoEvidenceError("outcome=某个量; level=E1");
        assertTrue(msg != null && msg.contains("JSON"), String.valueOf(msg));
    }

    @Test
    @DisplayName("JSON 但不是对象（数组）：拒绝并说明形态")
    void nonObjectJsonIsRejected() {
        String msg = ProjectService.picoEvidenceError("[\"x\",\"E1\",\"y\"]");
        assertTrue(msg != null && msg.contains("对象"), String.valueOf(msg));
    }

    @Test
    @DisplayName("空 evidence：三项全列为缺失")
    void emptyEvidenceListsAllThree() {
        String msg = ProjectService.picoEvidenceError("  ");
        assertTrue(msg != null
                        && msg.contains("主终点") && msg.contains("证据层级") && msg.contains("不做"),
                String.valueOf(msg));
    }

    @Test
    @DisplayName("null evidence 不抛空指针")
    void nullEvidenceIsRejected() {
        assertTrue(ProjectService.picoEvidenceError(null) != null);
    }
}
