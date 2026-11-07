package com.ccr.web.stats.export;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.AuthService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 图表导出接口：{@code /api/charts/{key}/export}。
 *
 * <p><b>四种格式：png / svg / pdf / csv。</b>前三种是图，第四种是绘图数据
 * （方案 §5.5 第 3 条「并支持导出绘图所用数据」）。数据与图<b>分别导出</b>
 * 而不是打包成一个 zip：zip 会被邮件网关拦截、需要解压才能看，
 * 而数据表常要直接贴进统计软件。
 *
 * <p><b>审计与数据集导出共用 {@code research_export} 表，但用区分编码。</b>
 * 理由是这张表的注释写着「对应 research_dataset.dataset_code」，而图表不属于
 * 任何数据集。三条路都考虑过：
 * <ul>
 *   <li>新建 {@code research_chart_export} 表 —— 审计分散在两张表，
 *       查「这个月谁外发了什么」要 UNION，而审计的价值正在于一处可查全。</li>
 *   <li>把 dataset_code 写成图表 key（如 {@code los}）—— 会和真实数据集编码
 *       混淆，事后无法区分「导的是数据集 los 还是图表 los」。</li>
 *   <li><b>写成 {@code chart:los} 前缀形式</b> —— 同一张表、同一个查询入口，
 *       前缀又能一眼分辨来源。本版采用这条，并把 file_format 写为
 *       {@code chart-png} 这类形式，使格式列同样可区分。</li>
 * </ul>
 *
 * <p><b>必须先写审计再写字节。</b>与数据集导出一致：一旦开始写字节，
 * 状态码就改不了了；而「导出中途客户端断开」恰恰是最需要留痕的情形。
 *
 * <p><b>接收方与用途必填。</b>图表看起来「只是张图、不含患者数据」，
 * 但柱高本身来自真实病例数——一张 6,623 例的分布图能反推出科室规模与
 * 病种构成，仍属对外披露信息。故与数据集导出一致的留痕要求。
 */
@RestController
@RequestMapping("/api/charts")
public class ChartExportController {

    private static final Logger log = LoggerFactory.getLogger(ChartExportController.class);

    /** 图与数据都允许的格式 */
    private static final java.util.Set<String> FORMATS =
            java.util.Set.of("png", "svg", "pdf", "csv");

    /**
     * 导出批次号生成器。
     *
     * <p><b>为什么不能只用「秒级时间戳」：</b>用户一次点「导出全部」会连发
     * 十二个请求（三张图 × 四种格式），它们在同一秒内到达。
     * {@code research_export} 上 {@code export_code} 有唯一键
     * （{@code uq_research_export_code}），秒级批次号必然碰撞。
     *
     * <p>本系统的处置是「审计写不进去就不导」，于是碰撞的后果不是丢记录，
     * 而是<b>十二个请求里只有第一个成功、其余全部 500</b>——现象很像
     * 「导出功能坏了」，而实际只是编码碰撞。这个缺陷只有并发导出才会暴露，
     * 单次手工点一次永远正常。
     *
     * <p>修正为「秒级时间 + 三位毫秒 + 进程内序号」：时间保证跨进程不撞，
     * 序号保证同毫秒内不撞。序号只要求单机唯一（本系统单实例部署），
     * 故用 {@link java.util.concurrent.atomic.AtomicInteger} 即可，不必上 UUID
     * ——UUID 会让批次号不可读，而批次号是要被抄进审计报告对着看的。
     */
    private static final java.util.concurrent.atomic.AtomicInteger SEQ =
            new java.util.concurrent.atomic.AtomicInteger();

    private static String nextExportCode() {
        int seq = SEQ.incrementAndGet() % 1000;
        return "CH" + DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")
                .withZone(ZoneId.systemDefault())
                .format(Instant.now())
                + String.format("%03d", seq);
    }

    private final ChartExportService exporter;
    private final DataSourceRegistry registry;
    private final AuthService auth;
    private final String db;

    public ChartExportController(ChartExportService exporter,
                                 DataSourceRegistry registry,
                                 AuthService auth,
                                 DataSourceProperties props) {
        this.exporter = exporter;
        this.registry = registry;
        this.auth = auth;
        this.db = props.getResearch().getSchemas().getResearch();
    }

    /** 导出能力说明：三种格式、尺寸、dpi、字体策略。前端在下载前展示 */
    @GetMapping("/export-options")
    public Map<String, Object> options() {
        return exporter.options();
    }

    /**
     * 导出一张图。
     *
     * <p><b>不做 {@code @RequestParam defaultValue} 给格式兜底：</b>格式写错时
     * 应明确报错而不是悄悄给 PNG。用户以为导出的是 pdf、拿到的却是 png，
     * 这种错在投稿被退回时才发现。
     */
    @GetMapping("/{key}/export")
    public void export(@PathVariable String key,
                       @RequestParam(defaultValue = "") String format,
                       @RequestParam(defaultValue = "") String recipient,
                       @RequestParam(defaultValue = "") String purpose,
                       HttpServletRequest req,
                       HttpServletResponse resp) throws IOException {
        requireWriter(req);

        String fmt = format == null ? "" : format.trim().toLowerCase();
        if (!FORMATS.contains(fmt)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "不支持的导出格式「" + format + "」，仅支持 "
                            + String.join(" / ", FORMATS));
        }
        // 接收方与用途必填，与数据集导出同一条纪律
        if (recipient == null || recipient.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "请填写数据接收方：导出留痕是审计要求，不是可选项");
        }
        if (purpose == null || purpose.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "请填写数据用途：导出留痕是审计要求，不是可选项");
        }

        // 第 1 步：全部准备（取数 + 排版 + 渲染）在写字节之前完成
        ChartExportService.Built built;
        byte[] bytes;
        try {
            built = exporter.build(key);
            bytes = exporter.render(built, fmt);
        } catch (ChartExportService.ExportRefused e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            log.error("图表导出渲染失败：{}", key, e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "图表渲染失败：" + e.getMessage());
        }

        // 第 2 步：先写审计
        String exportCode = nextExportCode();
        AuthService.Session session = session(req);
        String user = session.user();
        try {
            insertAudit(exportCode, key, fmt, bytes.length, recipient, purpose,
                    user, clientIp(req));
        } catch (SQLException e) {
            // 审计写不进去就不导。与数据集导出同一原则：
            // 「导了但没记录」正是事后无法追溯的那种情况
            log.error("图表导出审计写入失败：{}", key, e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "写入导出审计失败，已取消导出：" + e.getMessage());
        }

        // 第 3 步：响应头
        String ascii = key + "." + fmt;
        String utf8Name = built.title() + "." + fmt;
        resp.setContentType(ChartExportService.contentType(fmt));
        resp.setHeader("Content-Disposition",
                "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''"
                        + URLEncoder.encode(utf8Name, StandardCharsets.UTF_8)
                                .replace("+", "%20"));
        // 让前端能显示「本次导出批次」，与数据集导出一致
        resp.setHeader("X-Export-Code", exportCode);
        resp.setHeader("X-Chart-Key", key);
        resp.setHeader("X-Chart-Format", fmt);
        resp.addHeader("Access-Control-Expose-Headers",
                "X-Export-Code, X-Chart-Key, X-Chart-Format, Content-Disposition");
        resp.setContentLength(bytes.length);
        resp.getOutputStream().write(bytes);
        resp.getOutputStream().flush();
    }

    /** 限 ADMIN / RESEARCHER：导出是数据外发，VIEWER 不该能把数据带走 */
    private void requireWriter(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!"ADMIN".equals(s.role()) && !"RESEARCHER".equals(s.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "导出限管理员或研究者角色，当前角色：" + s.role()
                            + "。只读账号不能把数据带走。");
        }
    }

    /**
     * 取会话。未登录时抛 401。
     *
     * <p>拦截器本应已拦下，这里是第二道防线——本控制器的导出动作是数据外发，
     * 宁可多一次判空。会话由 {@code AuthInterceptor} 写入 request attribute。
     */
    private AuthService.Session session(HttpServletRequest req) {
        Object attr = req.getAttribute("ccr.session");
        if (!(attr instanceof AuthService.Session s)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "未登录或会话已过期");
        }
        return s;
    }

    private void insertAudit(String exportCode, String key, String format, long bytes,
                             String recipient, String purpose, String user, String ip)
            throws SQLException {
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO " + db + ".research_export "
                             + "(export_code, dataset_code, table_name, row_count, "
                             + " column_count, file_format, file_size, recipient, purpose, "
                             + " desensitize_note, export_by, export_ip, del_flag, "
                             + " create_by, create_time) "
                             + "VALUES (?,?,?,0,0,?,?,?,?,?,?,?,'0',?,?)")) {
            ps.setString(1, exportCode);
            // 【dataset_code 写 chart:key 的原因见类注释第 2 段】
            ps.setString(2, "chart:" + key);
            // table_name 留空字符串而不是 NULL：该列可空，但空串能表达
            // 「本导出不来自任何物理表」，NULL 会与「没填」混淆
            ps.setString(3, "");
            // file_format 同样加前缀，使格式列也能与数据集导出区分
            ps.setString(4, "chart-" + format);
            ps.setLong(5, bytes);
            ps.setString(6, recipient);
            ps.setString(7, purpose);
            ps.setString(8, "图表不含患者级标识符；柱高为聚合计数，无个体数据");
            ps.setString(9, user);
            ps.setString(10, ip);
            ps.setString(11, user);
            ps.setTimestamp(12, Timestamp.from(Instant.now()));
            ps.executeUpdate();
        }
    }

    private static String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String first = xff.split(",")[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        return req.getRemoteAddr();
    }

    /** 供自检输出：本接口支持的图与格式 */
    public static Map<String, Object> capabilities() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("charts", ChartExportService.KEYS);
        m.put("formats", FORMATS);
        m.put("dpi", PngBackend.TARGET_DPI);
        return m;
    }
}
