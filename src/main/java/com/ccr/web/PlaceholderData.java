package com.ccr.web;

import java.util.Map;

/**
 * 设置页运行态数据的组装。
 *
 * <p><b>类名保留 {@code PlaceholderData} 是历史原因，本类目前已不含任何占位数据。</b>
 * 原先这里还有个 {@code projects()} 返回 4 条写死的课题（张医生 60%、李医生 85%），
 * 危害在于它们看起来像真实在研课题 —— 评审的人会以为平台已被使用，
 * 而实际上一个课题都建不了。该方法已于 2026-11 随课题表落地删除，
 * 现由 {@link ProjectService} 读 {@code research_project} 提供。
 *
 * <p>若将来再无其他用途，本类可并入 {@code ApiController}；
 * 现在留着是因为它是「运行态四项」的唯一组装点，单独成类便于测试。
 */
final class PlaceholderData {

    private PlaceholderData() {
    }

    /**
     * 供设置页展示部署形态。
     *
     * <p>这四项<b>全是真实运行值</b>：{@code mode} 来自配置文件、
     * {@code dialect} 来自启动自检的指纹判定、{@code uptime} 来自 JVM MXBean、
     * {@code sessions} 来自会话表。故 {@code placeholder=false}。
     * 页面必须能区分「真实运行态」与「静态约定表」—— 后者在
     * {@code settings.html} 的「部署约束」区块，那是写死的架构约定，
     * 不代表当前实例的实际值（直连模式下「Docker 单容器」等描述并不成立）。
     */
    static Map<String, Object> runtime(String mode, String dialect, long uptimeSec, int sessions) {
        return Map.of(
                "placeholder", false,
                "mode", mode,
                "dialect", dialect,
                "uptimeSeconds", uptimeSec,
                "activeSessions", sessions);
    }
}
