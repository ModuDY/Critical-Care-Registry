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

    static Map<String, Object> kpis() {
        return Map.of(
                "placeholder", true,
                "items", List.of(
                        Map.of("label", "在研课题", "value", "12", "delta", "本月 +2", "icon", "课", "style", "i1"),
                        Map.of("label", "可用数据集", "value", "38", "delta", "覆盖 4 个专科", "icon", "据", "style", "i2"),
                        Map.of("label", "ICU 停留数", "value", "6,609", "delta", "2024-01 至今", "icon", "例", "style", "i3"),
                        Map.of("label", "数据质量分", "value", "82", "delta", "6 项 DQ 规则", "icon", "质", "style", "i4")));
    }

    static Map<String, Object> cohortRows() {
        return Map.of(
                "placeholder", true,
                "total", 6,
                "rows", List.of(
                        row("P0001", "男", "68", "ICU-01", "2024-03-02", "11", "重症肺炎", "存活"),
                        row("P0002", "女", "74", "ICU-02", "2024-03-05", "8", "脓毒症休克", "存活"),
                        row("P0003", "男", "55", "ICU-01", "2024-03-08", "21", "术后呼吸衰竭", "死亡"),
                        row("P0004", "女", "81", "ICU-03", "2024-03-11", "6", "心源性休克", "存活"),
                        row("P0005", "男", "62", "ICU-02", "2024-03-15", "16", "急性肾损伤", "存活"),
                        row("P0006", "女", "47", "ICU-01", "2024-03-18", "9", "重症胰腺炎", "存活")));
    }

    private static Map<String, Object> row(String id, String sex, String age, String unit,
                                          String admit, String los, String diag, String outcome) {
        return Map.of("patientId", id, "sex", sex, "age", age, "unit", unit,
                "admitDate", admit, "los", los, "diagnosis", diag, "outcome", outcome);
    }

    static Map<String, Object> variables() {
        return Map.of(
                "placeholder", true,
                "groups", List.of(
                        Map.of("name", "人口学", "count", 6, "items", List.of(
                                "性别", "年龄", "身高", "体重", "BMI")),
                        Map.of("name", "生命体征", "count", 5, "items", List.of(
                                "心率", "收缩压", "舒张压", "体温", "呼吸频率")),
                        Map.of("name", "实验室", "count", 7, "items", List.of(
                                "白细胞", "血红蛋白", "血小板", "肌酐", "血尿素氮", "乳酸", "白蛋白")),
                        Map.of("name", "评分", "count", 5, "items", List.of(
                                "SOFA", "APACHE II", "qSOFA", "GCS", "KDIGO 分期")),
                        Map.of("name", "治疗", "count", 4, "items", List.of(
                                "机械通气", "血管活性药", "CRRT", "俯卧位"))));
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

    static Map<String, Object> quality() {
        return Map.of(
                "placeholder", true,
                "score", 82,
                "rules", List.of(
                        Map.of("name", "主键唯一性", "passed", 5, "failed", 0),
                        Map.of("name", "时间顺序合理性", "passed", 5, "failed", 0),
                        Map.of("name", "数值域校验", "passed", 4, "failed", 1),
                        Map.of("name", "必填项完整性", "passed", 5, "failed", 0),
                        Map.of("name", "外键引用完整性", "passed", 5, "failed", 0),
                        Map.of("name", "重复记录检测", "passed", 4, "failed", 1)));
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
