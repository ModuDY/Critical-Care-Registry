package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 变量字典覆盖层：让「显示名 / 单位 / 分组 / 排序 / 是否启用」可配置。
 *
 * <p><b>【这张表为什么必须存在】</b>
 * {@code dim_item} 的 {@code item_name} 与 {@code item_unit} 是抽取层从源库
 * 原样搬过来的，读起来是「PLT」「×10^9/L」「10^9/L」这种给工程师看的串，
 * 同一指标还常有两种单位写法。研究者在本项目里挑变量时看到的就是这一份，
 * 于是每次都得靠猜。这不是抽取能修的（源库就那样），只能加一层人工定稿的
 * 显示字典。
 *
 * <p><b>【为什么是覆盖层，不是第二份字典】</b>
 * 本表<b>只覆盖 {@code dim_item} 已有变量的显示属性，不新增变量</b>。
 * 理由见 038 脚本文件头：凭空加一行只有编码的配置，页面上就会出现一个
 * 点开就报错的变量；而两套并行真相要靠人工比对谁多谁少 ——
 * 那正是本项目一直在消灭的形态。
 *
 * <p><b>【白名单为什么必须在写入侧拦，而不是运行期兜底】</b>
 * {@code fact_table} / {@code value_column} 决定覆盖率去查哪张表、取哪一列。
 * 若允许自由填写，填错一个表名的后果不是报错，而是<b>一张空表上的
 * 「覆盖 0 / 6623」</b>——看起来像「这个指标一条数据都没有」，
 * 而真相是表名拼错了。空结果比异常更难被发现，所以必须挡在写入前，
 * 并回传可选值让人当场改对。白名单来源是 {@link VariableCatalog} 的
 * 模块→事实表映射（那是装载器常量的真实映射，不是猜的）。
 *
 * <p><b>【DB 配置优先、代码兜底】</b>
 * 表不存在或表内无数据时，本类的每个读方法都返回空集合，
 * {@link VariableService#list()} 的输出与改动前<b>逐字段相同</b>。
 * 这条不是客套话：038 未执行的现场必须能把变量字典照常打开，
 * 否则一次未执行的迁移脚本会变成一个打不开的页面。
 */
@Service
public class VariableDefService {

    private static final Logger log = LoggerFactory.getLogger(VariableDefService.class);

    /** 本功能依赖的脚本编号。降级提示里必须点名它，否则运维不知道要跑哪一份 */
    static final String SCRIPT = "038_variable_def.sql";

    /** 表名（与 038 脚本一致） */
    static final String TABLE = "research_variable_def";

    /**
     * 取值列白名单。
     *
     * <p><b>只有一个值</b>：所有事实表的数值列统一叫 {@code item_value}
     * （见 {@link VariableCatalog#NUMERIC_COLUMN} 的实测纠正）。
     * 允许配置这一列的意义不是「让你改成别的」，而是让填错的人
     * 当场得到「可选值只有 item_value」这句话，而不是等到覆盖率算出 0。
     */
    static final List<String> VALUE_COLUMNS = List.of(VariableCatalog.NUMERIC_COLUMN);

    private final DataSourceRegistry registry;
    private final String db;

    public VariableDefService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    // ================================================================
    // 白名单
    // ================================================================

    /**
     * 允许配置的模块。唯一来源是 {@link VariableCatalog} 的模块→事实表映射。
     *
     * <p>不在 {@code VariableCatalog} 里的模块（measure / doc / crrt / ecmo…）
     * 一律拒绝：它们<b>没有对应事实表</b>，配进去只会在覆盖率页显示
     * 「暂无对应事实表」，等于让人以为已经接上了。
     */
    static List<String> modules() {
        Set<String> out = new LinkedHashSet<>();
        for (String key : VariableCatalog.asMap().keySet()) {
            // 键形如 "io:i" / "io:o"，模块名是冒号前那一段
            int colon = key.indexOf(':');
            out.add(colon < 0 ? key : key.substring(0, colon));
        }
        return new ArrayList<>(out);
    }

    /** 该模块允许的事实表。io 有两个方向（入量 / 出量），其余模块各一张 */
    static List<String> factTables(String module) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, VariableCatalog.Grain> e : VariableCatalog.asMap().entrySet()) {
            String key = e.getKey();
            int colon = key.indexOf(':');
            String mod = colon < 0 ? key : key.substring(0, colon);
            if (mod.equals(module) && !out.contains(e.getValue().factTable())) {
                out.add(e.getValue().factTable());
            }
        }
        return out;
    }

    /** 该模块（及 io 方向）的默认事实表：留空时按它补全，与代码里的覆盖率口径一致 */
    static String defaultFactTable(String module, String ioType) {
        VariableCatalog.Grain g = VariableCatalog.grain(module, ioType);
        return g == null ? null : g.factTable();
    }

    /** 该模块默认的 io 方向（非 io 模块为 null） */
    static String defaultIoType(String module) {
        return "io".equals(module) ? "i" : null;
    }

    // ================================================================
    // 数据模型
    // ================================================================

    /**
     * 一条覆盖配置。
     *
     * @param enabled   {@code false} 时该变量从变量清单隐藏（行仍在库里，随时可恢复）
     * @param factTable 已补全默认值（非 null）；配置值与代码默认值不同时见 {@link #mismatch}
     */
    record Def(long id, String module, String code, String displayName, String unit,
               String groupName, boolean enabled, Integer sortNo, String factTable,
               String valueColumn, String ioType, String remark,
               String updateBy, Timestamp updateTime) {

        /** 键：{@code module|code}。与清单侧的行键一致，避免两处各拼一套 */
        String key() {
            return module + "|" + code;
        }

        /**
         * 配置的事实表是否与代码里的口径不一致。
         *
         * <p>不一致<b>不改运行期行为</b>（覆盖率仍按 {@link VariableCatalog} 与
         * {@code dim_item.io_type} 选表），但要在管理页标出来：
         * 让人看到「你以为配了出量表，实际算的是入量表」，
         * 而不是让两个说法并存、谁也不知道哪个生效。
         */
        boolean mismatch() {
            String expected = defaultFactTable(module, ioType);
            return expected != null && factTable != null && !expected.equals(factTable);
        }
    }

    // ================================================================
    // 读
    // ================================================================

    /**
     * 全量配置，键 {@code module|code}。
     *
     * <p><b>失败一律返回空 Map，绝不抛异常</b>：038 未执行时这张表不存在，
     * 抛出去会让变量字典页整页 500 —— 一次未执行的迁移脚本变成打不开的页面，
     * 是比「配置没生效」严重得多的事故。调用方拿到空集合后自然走代码兜底。
     */
    public Map<String, Def> loadDefsSafe() {
        Map<String, Def> m = new LinkedHashMap<>();
        String sql = "SELECT id, module, var_code, display_name, unit, group_name,"
                + " enabled, sort_no, fact_table, value_column, io_type, remark,"
                + " update_by, update_time"
                + " FROM " + db + "." + TABLE + " WHERE del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                Def d = toDef(rs);
                m.put(d.key(), d);
            }
        } catch (SQLException e) {
            // 表不存在是**预期内**的情形（038 未执行）：只 warn 一次，不刷栈
            log.warn("变量定义读取失败，按「无配置」处理（变量字典回落到代码默认）: {}",
                    e.getMessage());
            return new LinkedHashMap<>();
        }
        return m;
    }

    private Def toDef(ResultSet rs) throws SQLException {
        String module = rs.getString("module");
        String ioType = rs.getString("io_type");
        String factTable = rs.getString("fact_table");
        if (factTable == null || factTable.isBlank()) {
            factTable = defaultFactTable(module, ioType);
        }
        String valueColumn = rs.getString("value_column");
        if (valueColumn == null || valueColumn.isBlank()) {
            valueColumn = VariableCatalog.NUMERIC_COLUMN;
        }
        Object sortNo = rs.getObject("sort_no");
        return new Def(rs.getLong("id"), module, rs.getString("var_code"),
                rs.getString("display_name"), rs.getString("unit"), rs.getString("group_name"),
                "1".equals(rs.getString("enabled")),
                sortNo == null ? null : ((Number) sortNo).intValue(),
                factTable, valueColumn, ioType, rs.getString("remark"),
                rs.getString("update_by"), rs.getTimestamp("update_time"));
    }

    /**
     * 覆盖一行的显示属性。
     *
     * <p><b>{@code def == null} 时一行不改</b>——这就是「代码兜底」的落点：
     * 没有配置的变量，输出与改动前逐字段相同。
     *
     * <p><b>为什么不改 {@code type}</b>：本表没有类型字段，变量类型仍由
     * {@code dim_item.is_number} 三态判定（数值 / 文本 / 未声明）。
     * 让「改了单位就顺手改类型」会让两个字段互相污染，而类型是覆盖率与
     * 建模可用性的判据，不能被一次显示层改动带偏。
     *
     * <p><b>空串等于不覆盖</b>：运营想把单位清空时，应删掉这条配置让字典原值
     * 回来；「配成空串 = 抹掉源库单位」会让一次误保存变成不可见的数据改动。
     */
    static void applyDef(Map<String, Object> row, Def def) {
        if (row == null || def == null || !def.enabled()) {
            return;
        }
        if (def.displayName() != null && !def.displayName().isBlank()) {
            row.put("name", def.displayName());
        }
        if (def.unit() != null && !def.unit().isBlank()) {
            row.put("unit", def.unit());
        }
        row.put("varSource", "DEF");
        if (def.groupName() != null && !def.groupName().isBlank()) {
            row.put("group", def.groupName());
        }
        if (def.sortNo() != null) {
            row.put("sortNo", def.sortNo());
        }
    }

    /**
     * 管理页清单。
     *
     * <p>与 {@link VariableService#list()} 分开：那一份是<b>给研究者看的变量字典</b>
     * （按模块分桶、只含启用项），本方法给<b>管理员看的配置台账</b>
     * （逐条配置、含未启用项、含 dim_item 里找不到的编码）。
     * 合成一个接口会让「字典里为什么没有这一项」变成要在两个页面之间对账的问题。
     */
    public Map<String, Object> list() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("placeholder", false);
        List<Map<String, Object>> rows = new ArrayList<>();

        Set<String> dictKeys = dictionaryKeys();
        Map<String, Def> defs = loadDefsSafe();
        boolean readable = tableReadable();

        for (Def d : defs.values()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", d.id());
            r.put("module", d.module());
            r.put("moduleLabel", VariableCatalog.label(d.module()));
            r.put("code", d.code());
            r.put("displayName", d.displayName());
            r.put("unit", d.unit());
            r.put("groupName", d.groupName());
            r.put("enabled", d.enabled());
            r.put("sortNo", d.sortNo());
            r.put("factTable", d.factTable());
            r.put("valueColumn", d.valueColumn());
            r.put("ioType", d.ioType());
            r.put("remark", d.remark());
            r.put("updateBy", d.updateBy());
            r.put("updateTime", d.updateTime() == null ? null : d.updateTime().toString());
            // 编码在 dim_item 里找不到：这条配置不会出现在变量清单里。
            // 必须显式标出来 —— 否则运营保存成功、页面不显示，会以为功能坏了
            boolean inDict = dictKeys.contains(d.key());
            r.put("inDictionary", inDict);
            r.put("mismatch", d.mismatch());
            if (!inDict) {
                r.put("warning", "dim_item 中没有 " + d.module() + "/" + d.code()
                        + " 这个编码，本配置不会出现在变量清单里。请核对编码，或等字典同步后再保存。");
            } else if (d.mismatch()) {
                r.put("warning", "配置的事实表是 " + d.factTable() + "，按代码口径该模块实际查 "
                        + defaultFactTable(d.module(), d.ioType())
                        + "。覆盖率仍按代码口径计算，本字段仅作留档。");
            }
            rows.add(r);
        }

        out.put("rows", rows);
        out.put("modules", moduleOptions());
        out.put("valueColumns", VALUE_COLUMNS);
        out.put("source", !readable ? "CODE" : (defs.isEmpty() ? "EMPTY" : "DB"));
        if (!readable) {
            out.put("degraded", true);
            out.put("note", "变量定义表不可读，当前按代码内置口径展示（请确认 " + SCRIPT + " 已执行）");
        } else if (defs.isEmpty()) {
            out.put("degraded", false);
            out.put("note", "还没有任何变量定义。变量清单按字典原值展示，与升级前一致。");
        }
        return out;
    }

    /**
     * 管理页下拉：模块 → 可选事实表 / 默认事实表。
     *
     * <p><b>static 而非实例方法</b>：它只读 {@link VariableCatalog} 的常量，
     * 不碰数据库。做成实例方法会诱使调用方（和单测）以为它需要连库，
     * 于是为了测一个常量映射去造一个 DataSource —— 那类测试最后都会被删掉。
     */
    public static List<Map<String, Object>> moduleOptions() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String m : modules()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("module", m);
            o.put("label", VariableCatalog.label(m));
            o.put("factTables", factTables(m));
            o.put("defaultFactTable", defaultFactTable(m, defaultIoType(m)));
            o.put("needsIoType", "io".equals(m));
            out.add(o);
        }
        return out;
    }

    private Set<String> dictionaryKeys() {
        Set<String> keys = new LinkedHashSet<>();
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT source_module, item_code FROM " + db
                     + ".dim_item WHERE del_flag = '0'")) {
            while (rs.next()) {
                keys.add(rs.getString(1) + "|" + rs.getString(2));
            }
        } catch (SQLException e) {
            log.warn("读取 dim_item 编码清单失败（管理页的「字典中是否存在」标记将一律为 false）: {}",
                    e.getMessage());
        }
        return keys;
    }

    /** 表是否可读。用于区分「没有配置」与「表不存在」——两者的提示完全不同 */
    public boolean tableReadable() {
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement()) {
            st.executeQuery("SELECT 1 FROM " + db + "." + TABLE + " WHERE 1 = 0").close();
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    // ================================================================
    // 写
    // ================================================================

    /** 新建。{@code module + var_code} 已存在则拒绝，不静默覆盖 */
    public Map<String, Object> create(Map<String, Object> body, String actor) {
        Draft d = validate(body);
        if (d.error != null) {
            return fail(d.error, d.hint);
        }
        if (!tableReadable()) {
            return fail("变量定义表不存在：请先执行 " + SCRIPT, "表 " + TABLE + " 未创建");
        }
        Map<String, Object> exists = queryOne(
                "SELECT id FROM " + db + "." + TABLE + " WHERE module = ? AND var_code = ?"
                        + " AND del_flag = '0'", d.module, d.code);
        if (exists != null) {
            return fail("该模块下已存在编码 " + d.code() + " 的定义，请直接编辑它",
                    "唯一键是 (module, var_code)");
        }
        // 复活已软删的同名行：唯一键不含 del_flag，直接 INSERT 会撞
        // uq_research_variable_def_mc（本项目的既有惯例：软删不进唯一键）
        Map<String, Object> dead = queryOne(
                "SELECT id FROM " + db + "." + TABLE + " WHERE module = ? AND var_code = ?"
                        + " AND del_flag = '1'", d.module, d.code);
        if (dead != null) {
            return updateRow(((Number) dead.get("id")).longValue(), d, actor, "创建（复用已删除记录）");
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        try {
            txUpdate("INSERT INTO " + db + "." + TABLE
                            + " (var_code, display_name, module, fact_table, value_column, unit,"
                            + " group_name, io_type, enabled, sort_no, remark, del_flag,"
                            + " create_by, create_time)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,'0',?,?)",
                    d.code, d.displayName, d.module, d.factTable, d.valueColumn, d.unit,
                    d.groupName, d.ioType, d.enabled ? "1" : "0", d.sortNo, d.remark, actor, now);
        } catch (RuntimeException e) {
            return fail("保存失败：" + rootMessage(e), "多半是并发写同一条配置，请刷新后重试");
        }
        return ok("已保存变量定义 " + d.module + "/" + d.code);
    }

    /** 按主键更新 */
    public Map<String, Object> update(long id, Map<String, Object> body, String actor) {
        Map<String, Object> cur = queryOne(
                "SELECT module, var_code FROM " + db + "." + TABLE
                        + " WHERE id = ? AND del_flag = '0'", id);
        if (cur == null) {
            return fail("未找到编号为 " + id + " 的变量定义（可能已被删除）", "请刷新列表");
        }
        // 编码与模块是身份，不允许就地改：改它们等于把 A 变量的显示名搬到 B 上，
        // 而两条记录看上去都会「保存成功」。要换，就删掉再新建
        Draft d = validate(body);
        if (d.error != null) {
            return fail(d.error, d.hint);
        }
        String module = String.valueOf(cur.get("module"));
        String code = String.valueOf(cur.get("var_code"));
        if (!module.equals(d.module) || !code.equals(d.code)) {
            return fail("变量编码与模块不可修改（当前 " + module + "/" + code + "）",
                    "需要换编码请删除后新建：就地改会把显示名搬到另一个变量上");
        }
        return updateRow(id, d, actor, "更新");
    }

    private Map<String, Object> updateRow(long id, Draft d, String actor, String action) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        try {
            int n = txUpdate("UPDATE " + db + "." + TABLE
                            + " SET display_name = ?, fact_table = ?, value_column = ?, unit = ?,"
                            + " group_name = ?, io_type = ?, enabled = ?, sort_no = ?, remark = ?,"
                            + " del_flag = '0', del_by = NULL, del_time = NULL,"
                            + " update_by = ?, update_time = ?"
                            + " WHERE id = ?",
                    d.displayName, d.factTable, d.valueColumn, d.unit, d.groupName, d.ioType,
                    d.enabled ? "1" : "0", d.sortNo, d.remark, actor, now, id);
            if (n == 0) {
                return fail("未找到编号为 " + id + " 的变量定义", "请刷新列表");
            }
        } catch (RuntimeException e) {
            return fail("保存失败：" + rootMessage(e), "多半是并发写同一条配置，请刷新后重试");
        }
        return ok("已" + action + "变量定义 " + d.module + "/" + d.code);
    }

    /**
     * 软删。
     *
     * <p>不做物理删除：配置是有历史的（谁在什么时候把 PLT 的中文名改成
     * 「血小板计数」），物理删掉之后「为什么这个变量显示名变了」就无从追溯。
     * 软删后再新建同编码会复活同一行（唯一键不含 del_flag）。
     */
    public Map<String, Object> delete(long id, String actor) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        int n;
        try {
            n = txUpdate("UPDATE " + db + "." + TABLE
                    + " SET del_flag = '1', del_by = ?, del_time = ?"
                    + " WHERE id = ? AND del_flag = '0'", actor, now, id);
        } catch (RuntimeException e) {
            return fail("删除失败：" + rootMessage(e), null);
        }
        if (n == 0) {
            return fail("未找到编号为 " + id + " 的变量定义（可能已被删除）", "请刷新列表");
        }
        return ok("已删除变量定义（软删，可重新新建恢复）");
    }

    // ================================================================
    // 校验
    // ================================================================

    /** 校验通过的草稿。{@code error} 非空表示拒绝（包可见，供同包单测断言） */
    record Draft(String module, String code, String displayName, String unit,
                         String groupName, boolean enabled, Integer sortNo, String factTable,
                         String valueColumn, String ioType, String remark,
                         String error, String hint) {
    }

    /**
     * 校验并补全默认值。
     *
     * <p><b>错误信息必须带可选值</b>：只报「模块不合法」，填的人只会再猜一次。
     * 报「可选模块：observe / lab / abs / io / drug」，他当场就能改对。
     */
    static Draft validate(Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        String module = str(b.get("module")).trim().toLowerCase(Locale.ROOT);
        String code = str(b.get("code")).trim();
        String displayName = str(b.get("displayName")).trim();
        String ioType = str(b.get("ioType")).trim().toLowerCase(Locale.ROOT);

        List<String> allowed = modules();
        if (module.isEmpty()) {
            return new Draft(null, null, null, null, null, false, null, null, null, null, null,
                    "模块不能为空", "可选模块：" + String.join(" / ", allowed));
        }
        if (!allowed.contains(module)) {
            return new Draft(null, null, null, null, null, false, null, null, null, null, null,
                    "模块「" + module + "」不在允许范围内",
                    "可选模块：" + String.join(" / ", allowed)
                            + "。不在此列的模块没有对应事实表，配置进去也只会在覆盖率页显示「暂无对应事实表」");
        }
        if (code.isEmpty()) {
            return new Draft(null, null, null, null, null, false, null, null, null, null, null,
                    "变量编码不能为空", "请填 dim_item.item_code，如 502227");
        }
        if (code.length() > 64) {
            return new Draft(null, null, null, null, null, false, null, null, null, null, null,
                    "变量编码超过 64 字符", null);
        }
        if (displayName.isEmpty()) {
            return new Draft(null, null, null, null, null, false, null, null, null, null, null,
                    "显示名不能为空", "显示名是给研究者看的，不能省");
        }
        if (displayName.length() > 128) {
            return new Draft(null, null, null, null, null, false, null, null, null, null, null,
                    "显示名超过 128 字符", null);
        }
        // io 模块必须指定方向：i/o 对应两张不同的事实表，猜错会让覆盖率恒为 0
        if ("io".equals(module) && !"i".equals(ioType) && !"o".equals(ioType)) {
            return new Draft(null, null, null, null, null, false, null, null, null, null, null,
                    "出入量模块必须指定方向", "ioType 可选值：i（入量）/ o（出量）");
        }
        if (!"io".equals(module)) {
            ioType = null;
        }

        String factTable = str(b.get("factTable")).trim().toLowerCase(Locale.ROOT);
        if (factTable.isEmpty()) {
            factTable = defaultFactTable(module, ioType);
        } else {
            List<String> tables = factTables(module);
            if (!tables.contains(factTable)) {
                return new Draft(null, null, null, null, null, false, null, null, null, null, null,
                        "事实表「" + factTable + "」不属于模块 " + module,
                        "可选事实表：" + String.join(" / ", tables)
                                + "。填错表名不会报错，只会在一张空表上算出「覆盖 0」，很难发现");
            }
        }

        String valueColumn = str(b.get("valueColumn")).trim().toLowerCase(Locale.ROOT);
        if (valueColumn.isEmpty()) {
            valueColumn = VariableCatalog.NUMERIC_COLUMN;
        } else if (!VALUE_COLUMNS.contains(valueColumn)) {
            return new Draft(null, null, null, null, null, false, null, null, null, null, null,
                    "取值列「" + valueColumn + "」不在允许范围内",
                    "可选取值列：" + String.join(" / ", VALUE_COLUMNS)
                            + "。所有事实表的数值列统一是 item_value");
        }

        Integer sortNo = null;
        Object rawSort = b.get("sortNo");
        if (rawSort != null && !str(rawSort).isBlank()) {
            try {
                sortNo = Integer.valueOf(str(rawSort).trim());
            } catch (NumberFormatException e) {
                return new Draft(null, null, null, null, null, false, null, null, null, null, null,
                        "排序号必须是整数", null);
            }
        }

        String unit = str(b.get("unit")).trim();
        String groupName = str(b.get("groupName")).trim();
        String remark = str(b.get("remark")).trim();
        if (remark.length() > 500) {
            return new Draft(null, null, null, null, null, false, null, null, null, null, null,
                    "备注超过 500 字符", null);
        }
        // 默认启用：新建一条配置的本意就是「让这个名字生效」，
        // 默认成停用会让保存成功却看不到任何变化
        boolean enabled = b.get("enabled") == null || truthy(b.get("enabled"));

        return new Draft(module, code, displayName,
                unit.length() > 32 ? unit.substring(0, 32) : unit,
                groupName.length() > 64 ? groupName.substring(0, 64) : groupName,
                enabled, sortNo, factTable, valueColumn, ioType, remark, null, null);
    }

    private static boolean truthy(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        String s = str(v).trim().toLowerCase(Locale.ROOT);
        return "1".equals(s) || "true".equals(s) || "y".equals(s) || "yes".equals(s);
    }

    // ================================================================
    // 小工具
    // ================================================================

    /**
     * 一次写操作。
     *
     * <p><b>为什么用 {@link TransactionTemplate} 而不是 {@code @Transactional}：</b>
     * 本工程没有把 {@code PlatformTransactionManager} 暴露成 Bean
     * （{@code DataSourceRegistry} 自持 Hikari 池），{@code @Transactional}
     * 会<b>静默失效</b>——注解在、事务不在，而症状只是并发时偶尔冲突。
     * 显式构造是本项目的既定做法（见 {@code HomeService#tx()}）。
     *
     * <p>单条语句本不需要事务，这里仍然包一层：新建路径上「查是否已软删」与
     * 「复活或插入」是两步，两步之间没有事务就会出现
     * 「查到已软删、插入撞唯一键」的半成品。
     */
    private int txUpdate(String sql, Object... args) {
        TransactionTemplate tx = new TransactionTemplate(
                new DataSourceTransactionManager(registry.getResearch()));
        Integer n = tx.execute(status -> {
            try (Connection c = registry.getResearch().getConnection();
                 PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                return ps.executeUpdate();
            } catch (SQLException e) {
                throw new IllegalStateException(e.getMessage(), e);
            }
        });
        return n == null ? 0 : n;
    }

    private Map<String, Object> queryOne(String sql, Object... args) {
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    m.put(rs.getMetaData().getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getObject(i));
                }
                return m;
            }
        } catch (SQLException e) {
            log.warn("变量定义查询失败: {} / {}", sql, e.getMessage());
            return null;
        }
    }

    private static Map<String, Object> ok(String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("message", message);
        return m;
    }

    private static Map<String, Object> fail(String message, String hint) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("message", message);
        if (hint != null && !hint.isBlank()) {
            m.put("hint", hint);
        }
        return m;
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String s = t.getMessage();
        return s == null ? t.getClass().getSimpleName() : s;
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }
}
