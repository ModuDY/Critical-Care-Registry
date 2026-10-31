package com.ccr.etl.stg;

import com.ccr.dialect.Dialect;

import java.util.List;

/**
 * STG 表与源表的映射定义（任务 T2.5）。
 * <p>
 * <b>为什么用代码而不是配置：</b>列映射必须与 DDL 逐列对应，而 DDL 在
 * {@code deploy/sql/00x_*.sql} 里。两边分开维护必然漂移——DDL 加了一列、
 * 映射忘了加，抽取不会报错，只是新列永远为空，等到研究时才发现。
 * 放在同一个类里并加测试逐列核对，漂移会在构建期就被拦住。
 *
 * <p><b>为什么不镜像源表全部列：</b>见 007 脚本头部。源表 123 列里大量列
 * 本项目永不使用，镜像进来 STG 体积直接翻倍（观测表 1810 万行）。
 *
 * @param stgTable     目标 STG 表（不含库名前缀）
 * @param srcTable     源表（不含库名前缀）
 * @param columns      逐列映射；顺序即 INSERT 的列顺序
 * @param sourceFilter 源侧 WHERE 条件（不含 WHERE 关键字），用于过滤逻辑删除与无效行
 * @param joinClause   可选的 JOIN 子句（含 JOIN 关键字与 ON 条件）；
 *                     为空表示单表抽取。需要关联上级表时用它而不是标量子查询——
 *                     标量子查询在无索引的关联键上会对每行做一次全表扫，
 *                     实测 200 行就要 8 秒（见 StgMappings.abs 的注释）
 */
public record StgMapping(
        String stgTable,
        String srcTable,
        List<Column> columns,
        String sourceFilter,
        String joinClause,
        List<Unmatched> unmatchedRules
) {

    public StgMapping {
        if (stgTable == null || stgTable.isBlank()) {
            throw new IllegalArgumentException("stgTable 不能为空");
        }
        if (srcTable == null || srcTable.isBlank()) {
            throw new IllegalArgumentException("srcTable 不能为空");
        }
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException(
                    stgTable + " 的列映射为空；空映射会生成 INSERT ... SELECT 无列清单的语法错误");
        }
        columns = List.copyOf(columns);
        sourceFilter = sourceFilter == null ? "" : sourceFilter.trim();
        joinClause = joinClause == null ? "" : joinClause.trim();
        unmatchedRules = unmatchedRules == null ? List.of() : List.copyOf(unmatchedRules);
    }

    /** 单表抽取（无 JOIN）的便捷构造 */
    public StgMapping(String stgTable, String srcTable, List<Column> columns, String sourceFilter) {
        this(stgTable, srcTable, columns, sourceFilter, "", List.of());
    }

    /** 带 JOIN、不声明不匹配原因的便捷构造（仅用于 JOIN 不会丢行的场景） */
    public StgMapping(String stgTable, String srcTable, List<Column> columns,
                      String sourceFilter, String joinClause) {
        this(stgTable, srcTable, columns, sourceFilter, joinClause, List.of());
    }

    /** 是否需要 JOIN 上级表 */
    public boolean hasJoin() {
        return !joinClause.isEmpty();
    }

    /**
     * INSERT 时必须额外排除的行的条件（不含 WHERE）。
     * <p>
     * <b>为什么不能只靠 {@link #unmatchedRules()}：</b>规则只负责「说明为什么少」，
     * 不会让 INSERT 少插。实测 {@code patient_advice_execute.start_time} 有 1 行
     * 是 {@code 3025-11-16}，超出 {@code TIMESTAMP} 上界 2038——这一行会让
     * <b>整批 106 万行一条都插不进去</b>（{@code 1292 Incorrect datetime value}）。
     * 因此必须真的把它从 SELECT 里排除，同时声明规则把它计为隔离。
     * <p>
     * 这两件事必须成对出现，所以本方法直接从规则推导，不另开字段：
     * 凡是标了 {@code quarantined=true} 的规则，其判定条件一律作为 INSERT 的排除条件。
     * 若允许两边分开写，就会出现「声明了隔离但实际没排除」（整批失败）
     * 或「排除了但没声明」（对账少算），两种都难查。
     */
    public String insertExclusion() {
        return unmatchedRules.stream()
                .filter(Unmatched::quarantined)
                .map(r -> "(" + r.predicate() + ")")
                .reduce((a, b) -> a + " OR " + b)
                .map(s -> "NOT (" + s + ")")
                .orElse("");
    }

    /**
     * 一条「源行没进目标表」的可解释原因。
     * <p>
     * <b>为什么需要它：</b>INNER JOIN 会把关联不上的源行静默丢掉。
     * 实测血气明细 1,536,286 行里少了 1,715 行，若不声明原因，
     * 对账只能记成「1,715 行去向不明」——而实际情况是两种完全不同的东西：
     * <pre>
     *   1,714 行  上级单已作废（del_flag&lt;&gt;0）   ← 我们主动执行的规则，属「明确过滤」
     *       1 行  上级单根本不存在                  ← 源数据缺陷，属「明确隔离」，需人工核查
     * </pre>
     * 把两者混为一谈的后果是双向的：把作废单也列进待核查清单，人工核对一批
     * 本来就有答案的行；或者反过来把真孤儿当成正常过滤，从此没人去追那笔丢掉的检验。
     *
     * @param reason 原因说明，写进对账结果供人阅读
     * @param predicate 判定为「该原因」的 SQL 条件（不含 WHERE），作用于源表别名与 JOIN；
     *                  必须与 {@code sourceFilter} 同时满足
     * @param quarantined true 表示算「隔离」（需人工核查），false 表示算「明确过滤」
     */
    public record Unmatched(String reason, String predicate, boolean quarantined) {
        public Unmatched {
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("不匹配原因不能为空，否则对账无法解释差额");
            }
            if (predicate == null || predicate.isBlank()) {
                throw new IllegalArgumentException(
                        "原因「" + reason + "」缺少判定条件，无法计算行数");
            }
        }
    }

    /**
     * 一列的映射。
     *
     * @param stgColumn 目标列名
     * @param srcExpr   源侧表达式；可以是列名，也可以是带 CAST 的表达式
     *                  （源 {@code item_value} 是 varchar(500)，目标按 ×3 声明，
     *                  不清零直接插会因宽度不足报错）
     */
    public record Column(String stgColumn, String srcExpr) {
        public Column {
            if (stgColumn == null || stgColumn.isBlank()) {
                throw new IllegalArgumentException("目标列名不能为空");
            }
            if (srcExpr == null || srcExpr.isBlank()) {
                throw new IllegalArgumentException(
                        "列 " + stgColumn + " 的源表达式为空；若该列确实无源，不应写入映射");
            }
        }
    }

    /** 目标表的列清单，用于拼 INSERT INTO t (a, b, c) */
    public String insertColumnList() {
        return columns.stream().map(Column::stgColumn).reduce((a, b) -> a + ", " + b).orElseThrow();
    }

    /** 源侧 SELECT 的表达式清单 */
    public String selectExpressionList() {
        return columns.stream().map(Column::srcExpr).reduce((a, b) -> a + ", " + b).orElseThrow();
    }
}
