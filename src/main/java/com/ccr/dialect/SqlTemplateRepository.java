package com.ccr.dialect;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SQL 模板目录（任务 T2.2，方案 §3.6.3）。
 * <p>
 * 结构是<b>「通用 + 覆盖」</b>，不是全量复制两份：
 * <pre>
 *   dialect/common/*.sql    90% 两库通用的 SQL
 *   dialect/dm/*.sql        仅 5 类必须分叉的 DM 版本
 *   dialect/mysql/*.sql     仅 5 类必须分叉的 MySQL 版本
 * </pre>
 * 加载时先读 common，再用方言目录同名文件覆盖同名的条目。
 * 这样新增一条通用 SQL 只需写一份，不会出现两份内容逐渐发散的情况。
 * <p>
 * <b>不做运行时回退</b>：若某方言缺了必须分叉的模板，启动即失败。
 * 不允许「找不到就用对方的」——DM 上跑 {@code GROUP_CONCAT} 会直接报 {@code -2207}，
 * 而回退会让这个错误推迟到某个夜间任务执行时才出现。
 */
@Component
public class SqlTemplateRepository {

    private static final Logger log = LoggerFactory.getLogger(SqlTemplateRepository.class);

    static final String COMMON_DIR = "dialect/common";

    /**
     * 必须保证可用的模板（§3.6.3 / §17.7 实测清单）。
     * <p>
     * 前 4 条在方言目录里各有一份；第 4 条（整行替换）刻意放 common——
     * DM 只能 DELETE+INSERT，MySQL 虽有 REPLACE INTO 但与它的语义细节并不等价
     * （REPLACE 在唯一键冲突时带级联删除副作用），
     * 两边走同一条语句才能让测试用例跨方言复用。
     */
    static final List<String> REQUIRED_ALL_DIALECTS = List.of(
            "aggregate_concat",   // GROUP_CONCAT ↔ LISTAGG/WM_CONCAT
            "date_shift",         // DATE_ADD/SUB ↔ ± INTERVAL
            "upsert",             // ON DUPLICATE KEY UPDATE ↔ MERGE
            "ddl_table",          // KEY+ENGINE+内联 COMMENT ↔ 索引/注释独立语句
            "replace_row"         // 两库同为 DELETE+INSERT（见 common/replace_row.sql）
    );

    private final Map<String, String> common = new LinkedHashMap<>();
    private final Map<Dialect, Map<String, String>> byDialect = new LinkedHashMap<>();

    public SqlTemplateRepository() {
        load();
    }

    private void load() {
        common.putAll(read(COMMON_DIR));
        for (Dialect d : Dialect.values()) {
            Map<String, String> own = read("dialect/" + d.templateDir());
            // 覆盖：方言目录的同名文件优先于 common
            Map<String, String> merged = new LinkedHashMap<>(common);
            merged.putAll(own);
            byDialect.put(d, merged);
        }
        verify();
    }

    /**
     * 取指定方言的模板。
     *
     * @throws IllegalStateException 该方言没有这条模板
     */
    public SqlTemplate get(Dialect dialect, String name) {
        String body = byDialect.getOrDefault(dialect, Map.of()).get(name);
        if (body == null) {
            throw new IllegalStateException(
                    "方言 " + dialect + " 缺少 SQL 模板: " + name + "（查 dialect/"
                            + dialect.templateDir() + "/" + name + ".sql）");
        }
        return new SqlTemplate(name, dialect, body, "dialect/" + dialect.templateDir() + "/" + name);
    }

    /** 列出某方言可用的模板名，供设置页/诊断使用 */
    public java.util.Set<String> namesFor(Dialect dialect) {
        return java.util.Collections.unmodifiableSet(
                byDialect.getOrDefault(dialect, Map.of()).keySet());
    }

    private void verify() {
        for (Dialect d : Dialect.values()) {
            for (String required : REQUIRED_ALL_DIALECTS) {
                if (!byDialect.get(d).containsKey(required)) {
                    throw new IllegalStateException(
                            "方言 " + d + " 缺少必须分叉的模板 " + required
                                    + "（方案 §3.6.3 实测此类 SQL 两库不通用）");
                }
            }
        }
        log.info("SQL 模板已加载：common={}，可执行条目 dm={} / mysql={}",
                common.size(), namesFor(Dialect.DM).size(), namesFor(Dialect.MYSQL).size());
    }

    private Map<String, String> read(String dir) {
        Map<String, String> out = new LinkedHashMap<>();
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        try {
            Resource[] resources = resolver.getResources("classpath*:" + dir + "/*.sql");
            for (Resource r : resources) {
                String filename = r.getFilename();
                if (filename == null) {
                    continue;
                }
                String name = filename.endsWith(".sql")
                        ? filename.substring(0, filename.length() - 4) : filename;
                try (InputStream in = r.getInputStream()) {
                    String body = new String(in.readAllBytes(), StandardCharsets.UTF_8)
                            .replaceAll("(?m)^\\s*--.*$", "")   // 去掉注释行
                            .replaceAll("\\s+", " ")
                            .trim();
                    if (body.isEmpty()) {
                        throw new IllegalStateException("SQL 模板 " + dir + "/" + filename + " 为空");
                    }
                    out.put(name, body);
                }
            }
        } catch (IOException e) {
            // 目录不存在不算错（common 可能为空），但读失败必须暴露
            log.warn("读取 SQL 模板目录 {} 失败: {}", dir, e.getMessage());
        }
        return out;
    }
}
