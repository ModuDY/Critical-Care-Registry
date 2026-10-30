package com.ccr.dq;

import com.ccr.config.DataSourceProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 组装渲染 DQ 模板所需的全部占位符。
 * <p>
 * <b>为什么要单独抽出来：</b>DQ 模板里不能写死 {@code ICU_CORE} 这类 schema 名。
 * 目标 schema 是配置项（{@code datasources.research.schemas.*}），
 * 而 README 铁律 1 明确「代码与镜像内不允许出现 schema 名」。
 * 若模板写死，换一家医院改了 schema 名，DQ 会以「表或视图不存在」失败——
 * 又是一次「未执行」伪装成「无异常」。
 * <p>
 * 参数与结构的来源严格分开：
 * <ul>
 *   <li>{@link DqProperties} —— 检查参数（容忍小时数等）</li>
 *   <li>{@link DataSourceProperties.Research.Schemas} —— 目标 schema 逻辑名</li>
 * </ul>
 * 两者合并后交给 {@link com.ccr.dialect.SqlTemplate#render}，
 * 由它按标识符规则校验每个值（带引号、分号、空格的都会被拒）。
 */
public final class DqTemplateVars {

    private DqTemplateVars() {
    }

    /**
     * 合并参数与 schema 占位符。
     *
     * @throws IllegalArgumentException schema 配置为空时立即失败，不留到渲染期
     */
    public static Map<String, String> build(DqProperties props,
                                            DataSourceProperties.Research.Schemas schemas) {
        Map<String, String> vars = new LinkedHashMap<>(props.templateVars());
        requireSchema(vars, "schema_stg", schemas.getStg());
        requireSchema(vars, "schema_core", schemas.getCore());
        requireSchema(vars, "schema_derived", schemas.getDerived());
        requireSchema(vars, "schema_research", schemas.getResearch());
        return vars;
    }

    /**
     * schema 名为空时必须在这里就报错。
     * <p>
     * 若留空交给渲染期，报错会变成「占位符 {schema_core} 为空」——
     * 运维看到的是模板问题，真实原因是配置少填了一项，排查方向会偏。
     */
    private static void requireSchema(Map<String, String> vars, String key, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    "datasources.research.schemas." + key.replace("schema_", "")
                            + " 未配置，DQ 模板无法渲染");
        }
        vars.put(key, value.trim());
    }
}
