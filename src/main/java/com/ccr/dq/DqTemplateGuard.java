package com.ccr.dq;

import com.ccr.dialect.Dialect;
import com.ccr.dialect.SqlTemplateRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * DQ 模板完整性守卫。
 * <p>
 * <b>为什么必须在启动期检查而不是等执行时：</b>
 * DQ 是夜间跑的。如果某个方言缺了一条 DQ 模板，问题要到当天凌晨才暴露，
 * 而那时如果 {@link DqRunner} 把缺失降级成"未执行"并继续，
 * 报表上看起来只是"这项没数据"——方案 §6.3 记录的「73% 指标 ERROR 但没人发现」
 * 就是这么来的。启动期就把缺模板变成拒绝启动，问题当天就会被发现。
 */
@Component
public class DqTemplateGuard {

    private static final Logger log = LoggerFactory.getLogger(DqTemplateGuard.class);

    private final SqlTemplateRepository templates;

    public DqTemplateGuard(SqlTemplateRepository templates) {
        this.templates = templates;
    }

    /** 校验每个方言都能取到全部 6 项 DQ 模板 */
    public List<String> validate() {
        List<String> errors = new ArrayList<>();
        for (Dialect d : Dialect.values()) {
            for (DqCheck check : DqCheck.values()) {
                String name = "dq_" + check.checkName();
                try {
                    templates.get(d, name);
                } catch (IllegalStateException e) {
                    errors.add("方言 " + d + " 缺少 DQ 模板 " + name + "（" + e.getMessage() + "）");
                }
            }
        }
        if (errors.isEmpty()) {
            log.info("DQ 模板完整性校验通过：{} 项 × {} 方言", DqCheck.values().length, Dialect.values().length);
        }
        return errors;
    }
}
