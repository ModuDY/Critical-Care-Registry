package com.ccr.dq;

import com.ccr.config.DataSourceProperties;
import com.ccr.dialect.Dialect;
import com.ccr.dialect.SqlTemplateRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * DQ 模板完整性守卫。
 * <p>
 * <b>为什么必须在启动期检查而不是等执行时：</b>
 * DQ 是夜间跑的。如果某个方言缺了一条 DQ 模板，问题要到当天凌晨才暴露，
 * 而那时如果 {@link DqRunner} 把缺失降级成"未执行"并继续，
 * 报表上看起来只是"这项没数据"——方案 §6.3 记录的「73% 指标 ERROR 但没人发现」
 * 就是这么来的。启动期就把缺模板变成拒绝启动，问题当天就会被发现。
 * <p>
 * <b>不只查存在，还要真渲染一遍。</b>模板里引用了没人填的占位符
 * （比如把 {@code {schema_core}} 拼错成 {@code {schema_core_}}），
 * 光检查"取得到模板"是发现不了的——要到渲染时才抛异常，
 * 又一次变成夜间任务失败。这里用真实的 schema 配置试渲染，
 * 把「占位符对不上」提前到启动阶段。
 */
@Component
public class DqTemplateGuard {

    private static final Logger log = LoggerFactory.getLogger(DqTemplateGuard.class);

    private final SqlTemplateRepository templates;
    private final DqProperties props;
    private final DataSourceProperties ds;

    public DqTemplateGuard(SqlTemplateRepository templates, DqProperties props,
                           DataSourceProperties ds) {
        this.templates = templates;
        this.props = props;
        this.ds = ds;
    }

    /**
     * 校验每个方言都能取到全部 6 项 DQ 模板，且能用当前配置渲染成功。
     *
     * @return 问题清单，空表示通过
     */
    public List<String> validate() {
        List<String> errors = new ArrayList<>();

        // schema 配置本身缺失时先报，否则下面的渲染错误会盖住真实原因
        Map<String, String> vars;
        try {
            vars = DqTemplateVars.build(props, ds.getResearch().getSchemas());
        } catch (IllegalArgumentException e) {
            errors.add(e.getMessage());
            return errors;
        }

        for (Dialect d : Dialect.values()) {
            for (DqCheck check : DqCheck.values()) {
                String name = "dq_" + check.checkName();
                try {
                    templates.get(d, name).render(vars);
                } catch (IllegalStateException e) {
                    errors.add("方言 " + d + " 缺少 DQ 模板 " + name + "（" + e.getMessage() + "）");
                } catch (IllegalArgumentException e) {
                    // 占位符缺失/未填充/值不合法——比"模板缺失"更隐蔽，必须显式列出
                    errors.add("方言 " + d + " 的 DQ 模板 " + name + " 无法渲染：" + e.getMessage());
                }
            }
        }
        if (errors.isEmpty()) {
            log.info("DQ 模板校验通过：{} 项 × {} 方言，schema 占位符已按配置渲染",
                    DqCheck.values().length, Dialect.values().length);
        }
        return errors;
    }
}
