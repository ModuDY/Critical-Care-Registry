package com.ccr.web;

import java.util.List;
import java.util.Map;

/**
 * 页面占位数据。
 * <p>
 * <b>这不是真实数据，也不是伪装成真实的假数据</b>——每个响应都带
 * {@code "placeholder": true}，前端界面必须显示「演示数据」标识。
 * <p>
 * 存在的唯一目的：让「登录 → 各页面」的流程能被完整测试。
 * 接入真实数据时逐个替换本类方法实现即可，接口签名保持稳定。
 */
final class PlaceholderData {

    private PlaceholderData() {
    }

    static Map<String, Object> projects() {
        return Map.of(
                "placeholder", true,
                "rows", List.of(
                        Map.of("name", "脓毒症早期乳酸清除率与预后", "owner", "张医生",
                                "stage", "数据准备", "progress", 60, "status", "进行中"),
                        Map.of("name", "ARDS 俯卧位通气时长效应", "owner", "李医生",
                                "stage", "统计分析", "progress", 85, "status", "进行中"),
                        Map.of("name", "AKI 早期预测模型构建", "owner", "王医生",
                                "stage", "方案设计", "progress", 30, "status", "进行中"),
                        Map.of("name", "机械通气脱机失败因素分析", "owner", "赵医生",
                                "stage", "已完成", "progress", 100, "status", "已结题")));
    }

    /** 供设置页展示部署形态（这些是真实运行值，不是占位） */
    static Map<String, Object> runtime(String mode, String dialect, long uptimeSec, int sessions) {
        return Map.of(
                "placeholder", false,
                "mode", mode,
                "dialect", dialect,
                "uptimeSeconds", uptimeSec,
                "activeSessions", sessions);
    }
}
