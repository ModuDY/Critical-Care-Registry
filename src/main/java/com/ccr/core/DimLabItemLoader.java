package com.ccr.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/** 从 {@code config_lis_item} 同步科研检验白名单到 {@code dim_item(source_module='lab')}。 */
public class DimLabItemLoader {

    public static final String SOURCE_MODULE = "lab";
    private static final Logger log = LoggerFactory.getLogger(DimLabItemLoader.class);

    private final Supplier<DataSource> icuProvider;
    private final Supplier<DataSource> researchProvider;
    private final String sourceDb;
    private final String targetDb;

    public DimLabItemLoader(Supplier<DataSource> icuProvider, Supplier<DataSource> researchProvider,
                            String sourceDb, String targetDb) {
        if (icuProvider == null || researchProvider == null) {
            throw new IllegalArgumentException("源库与目标库连接提供者不能为空");
        }
        if (sourceDb == null || sourceDb.isBlank() || targetDb == null || targetDb.isBlank()) {
            throw new IllegalArgumentException("源库与目标库名不能为空");
        }
        this.icuProvider = icuProvider;
        this.researchProvider = researchProvider;
        this.sourceDb = sourceDb;
        this.targetDb = targetDb;
    }

    /** 字典量小，使用单事务逐行 INSERT/UPDATE，避开 DM 对 IDENTITY 的 MERGE 限制。 */
    public Result load() throws SQLException {
        try (Connection source = icuProvider.get().getConnection();
             Connection target = researchProvider.get().getConnection()) {
            target.setAutoCommit(false);
            try {
                Map<String, LabItem> items = readSource(source);
                Map<String, Long> existing = readExisting(target);
                int inserted = 0;
                int updated = 0;
                for (LabItem item : items.values()) {
                    if (existing.containsKey(item.itemCode())) {
                        update(target, item);
                        updated++;
                    } else {
                        insert(target, item);
                        inserted++;
                    }
                }
                target.commit();
                Result result = new Result(items.size(), inserted, updated);
                log.info("dim_item 检验白名单同步完成：源={}，新增={}，更新={}",
                        result.sourceCount(), result.insertedCount(), result.updatedCount());
                return result;
            } catch (SQLException | RuntimeException e) {
                target.rollback();
                throw e;
            }
        }
    }

    private Map<String, LabItem> readSource(Connection c) throws SQLException {
        String sql = "SELECT item_code, item_name, item_unit, min_value, max_value, sort_no,"
                + " status, del_flag, tenant_id, del_by, del_time, create_by, create_time,"
                + " update_by, update_time FROM " + sourceDb + ".config_lis_item ORDER BY item_code";
        Map<String, LabItem> items = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                LabItem item = new LabItem(trim(rs.getString("item_code")), rs.getString("item_name"),
                        rs.getString("item_unit"), rs.getBigDecimal("min_value"),
                        rs.getBigDecimal("max_value"), nullableInt(rs, "sort_no"),
                        rs.getString("status"), rs.getString("del_flag"), rs.getString("tenant_id"),
                        rs.getString("del_by"), rs.getTimestamp("del_time"), rs.getString("create_by"),
                        rs.getTimestamp("create_time"), rs.getString("update_by"),
                        rs.getTimestamp("update_time"));
                validate(item);
                LabItem previous = items.putIfAbsent(item.itemCode(), item);
                if (previous != null) {
                    throw new SQLException("config_lis_item.item_code 去空格后重复: " + item.itemCode());
                }
            }
        }
        if (items.isEmpty()) {
            throw new SQLException("config_lis_item 为空，拒绝清空或绕过科研检验白名单");
        }
        return items;
    }

    private Map<String, Long> readExisting(Connection c) throws SQLException {
        Map<String, Long> existing = new LinkedHashMap<>();
        String sql = "SELECT item_code, id FROM " + targetDb + ".dim_item WHERE source_module = 'lab'";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String code = trim(rs.getString("item_code"));
                Long previous = existing.putIfAbsent(code, rs.getLong("id"));
                if (previous != null && previous.longValue() != rs.getLong("id")) {
                    throw new SQLException("dim_item 检验编码去空格后对应多个代理键: " + code);
                }
            }
        }
        return existing;
    }

    private void insert(Connection c, LabItem item) throws SQLException {
        String sql = "INSERT INTO " + targetDb + ".dim_item (source_module, item_code,"
                + " item_name, item_unit, sign_code, val_min, val_max, risk_min, risk_max,"
                + " is_number, tenant_id, del_flag, del_by, del_time, create_by, create_time,"
                + " update_by, update_time, sort_no, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, SOURCE_MODULE);
            ps.setString(2, item.itemCode());
            bindValues(ps, item, 3);
            ps.executeUpdate();
        }
    }

    private void update(Connection c, LabItem item) throws SQLException {
        String sql = "UPDATE " + targetDb + ".dim_item SET item_name = ?, item_unit = ?,"
                + " sign_code = ?, val_min = ?, val_max = ?, risk_min = ?, risk_max = ?,"
                + " is_number = ?, tenant_id = ?, del_flag = ?, del_by = ?, del_time = ?,"
                + " create_by = ?, create_time = ?, update_by = ?, update_time = ?,"
                + " sort_no = ?, status = ? WHERE source_module = 'lab' AND item_code = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bindValues(ps, item, 1);
            ps.setString(19, item.itemCode());
            ps.executeUpdate();
        }
    }

    private static void bindValues(PreparedStatement ps, LabItem item, int offset)
            throws SQLException {
        ps.setString(offset, item.itemName());
        ps.setString(offset + 1, item.itemUnit());
        ps.setString(offset + 2, null);
        setDecimal(ps, offset + 3, item.valMin());
        setDecimal(ps, offset + 4, item.valMax());
        setDecimal(ps, offset + 5, null);
        setDecimal(ps, offset + 6, null);
        ps.setNull(offset + 7, Types.CHAR);
        ps.setString(offset + 8, item.tenantId());
        ps.setString(offset + 9, item.delFlag());
        ps.setString(offset + 10, item.delBy());
        ps.setTimestamp(offset + 11, item.delTime());
        ps.setString(offset + 12, item.createBy());
        ps.setTimestamp(offset + 13, item.createTime());
        ps.setString(offset + 14, item.updateBy());
        ps.setTimestamp(offset + 15, item.updateTime());
        if (item.sortNo() == null) {
            ps.setNull(offset + 16, Types.INTEGER);
        } else {
            ps.setInt(offset + 16, item.sortNo());
        }
        ps.setString(offset + 17, item.status());
    }

    private static void validate(LabItem item) throws SQLException {
        requireLength("item_code", item.itemCode(), 64, false);
        requireLength("item_name", item.itemName(), 128, true);
        requireLength("item_unit", item.itemUnit(), 32, true);
        requireLength("tenant_id", item.tenantId(), 32, true);
        requireLength("del_by", item.delBy(), 32, true);
        requireLength("create_by", item.createBy(), 32, true);
        requireLength("update_by", item.updateBy(), 32, true);
        requireLength("status", item.status(), 16, true);
        if (!"0".equals(item.delFlag()) && !"1".equals(item.delFlag())) {
            throw new SQLException("config_lis_item.del_flag 仅支持 0/1，项目=" + item.itemCode());
        }
    }

    private static void requireLength(String column, String value, int max, boolean nullable)
            throws SQLException {
        if (value == null) {
            if (nullable) {
                return;
            }
            throw new SQLException("config_lis_item." + column + " 不能为空");
        }
        if (value.isBlank() && !nullable) {
            throw new SQLException("config_lis_item." + column + " 不能为空白");
        }
        if (value.length() > max) {
            throw new SQLException("config_lis_item." + column + " 超过 " + max + " 字符，禁止截断");
        }
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static void setDecimal(PreparedStatement ps, int index, BigDecimal value)
            throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DECIMAL);
        } else {
            ps.setBigDecimal(index, value);
        }
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }

    public record Result(int sourceCount, int insertedCount, int updatedCount) {
        public int processedCount() {
            return insertedCount + updatedCount;
        }

        public boolean balanced() {
            return sourceCount == processedCount();
        }
    }

    private record LabItem(String itemCode, String itemName, String itemUnit,
                           BigDecimal valMin, BigDecimal valMax, Integer sortNo,
                           String status, String delFlag, String tenantId,
                           String delBy, Timestamp delTime, String createBy, Timestamp createTime,
                           String updateBy, Timestamp updateTime) {
    }
}
