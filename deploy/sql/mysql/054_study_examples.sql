-- 内置研究示例。仅插入新编号，已有记录和软删除记录均保留。模拟数据仅由示例服务提供。
-- 课题按已结题登记，不绑定医院队列。管理员为示例负责人，安装来源单独记录。
INSERT INTO zing_ccr_db_prod.research_topic (topic_code, topic_name, topic_level, topic_path, topic_desc, research_field, owner_username, status, sort_no, create_by, create_time)
    SELECT 'DEMO-LOS', '【模拟示例】肺部感染患者的早期监测与长住 ICU', 1, '/DEMO-LOS/', '肺部感染且早期乳酸或心率达到示例阈值的成人中，多少人首次符合条件的 ICU 停留满 7 天？ 按首个符合条件的停留计算 7 天长住比例，同时提取乳酸峰值、早期心率均值和用药执行次数。 所有记录均由程序模拟生成，供演示使用。', '研究流程示例', 'admin', 'ARCHIVED', 900, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-LOS')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_sys_user WHERE username='admin' AND role='ADMIN' AND del_flag='0')
      AND NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS' AND (create_by IS NULL OR create_by<>'ccr-example-seed'));

INSERT INTO zing_ccr_db_prod.research_project (project_code, project_name, owner_name, stage, progress, project_status, description, status, sort_no, create_by, create_time)
    SELECT 'DEMO-LOS', '【模拟示例】肺部感染患者的早期监测与长住 ICU', 'admin', 'closed', 100, 'closed', '内置模拟研究。99 位患者中，37 人停留满 7 天，占 37.4%。 示例阈值只用于演示条件组合。短时停留的观察窗口随出科提前结束。', 'EXAMPLE', 900, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_sys_user WHERE username='admin' AND role='ADMIN' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_member (project_code, username, member_role, create_by, create_time)
    SELECT 'DEMO-LOS', 'admin', 'PI', 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_member WHERE project_code='DEMO-LOS' AND username='admin')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_sys_user WHERE username='admin' AND role='ADMIN' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_topic_project (topic_code, project_code, relation_type, create_by, create_time)
    SELECT 'DEMO-LOS', 'DEMO-LOS', 'CORE', 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic_project WHERE topic_code='DEMO-LOS' AND project_code='DEMO-LOS')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-LOS', 'literature', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"dac2b02b5b7d316caeb473b1d2db3f75768dc1bf4435febba827096e00e29c76","pmid":"19523150","reading":"文献讨论了不同的长住定义。本例预先选择 7 天作为统计分界，只描述分布。"}', '模拟数据 · 文献与选题', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-LOS' AND step_key='literature')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-LOS', 'pico', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"dac2b02b5b7d316caeb473b1d2db3f75768dc1bf4435febba827096e00e29c76","outcome":"按首个符合条件的停留计算 7 天长住比例，同时提取乳酸峰值、早期心率均值和用药执行次数。","level":"E2","avoid":"示例阈值只用于演示条件组合。短时停留的观察窗口随出科提前结束。"}', '模拟数据 · 研究问题', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-LOS' AND step_key='pico')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-LOS', 'cohort', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"dac2b02b5b7d316caeb473b1d2db3f75768dc1bf4435febba827096e00e29c76","steps":[{"label":"初始模拟 ICU 停留","remaining":360,"excluded":0},{"label":"年龄 ≥ 18 岁","remaining":322,"excluded":38},{"label":"住院诊断含肺部感染","remaining":149,"excluded":173},{"label":"24h 乳酸 ≥ 3 或 6h 心率 ≥ 110","remaining":107,"excluded":42},{"label":"每人保留首次符合条件的停留","remaining":99,"excluded":8}],"total":99,"analysisUnit":"patient","indexCase":"first_eligible"}', '模拟数据 · 跨表筛选与患者去重', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-LOS' AND step_key='cohort')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-LOS', 'vars', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"dac2b02b5b7d316caeb473b1d2db3f75768dc1bf4435febba827096e00e29c76","columns":["age","gender","losDays","sofa","sofaMissing","outcome","lab","repeats","heart","drug"],"headers":["模拟患者","模拟住院","模拟停留","年龄","性别","住院诊断","停留小时","出科去向","乳酸 24h 最大值 (mmol/L)","乳酸 24h 记录数","心率 6h 均值 (次/分)","药品 A 48h 执行数","首日SOFA总分","缺失项数","呼吸","凝血","肝","循环","神经","肾"]}', '模拟数据 · 示例指标清单', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-LOS' AND step_key='vars')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-LOS', 'table', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"dac2b02b5b7d316caeb473b1d2db3f75768dc1bf4435febba827096e00e29c76","groupBy":"gender","total":99,"variables":["age","losDays","sofa","sofaMissing","outcome","lab","repeats","heart","drug"],"resultFingerprint":"cc020a56c51ffa5984816fd227ff195499aa132a3d09de853816156afd12feac"}', '模拟数据 · 分组基线表', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-LOS' AND step_key='table')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-LOS', 'fig', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"dac2b02b5b7d316caeb473b1d2db3f75768dc1bf4435febba827096e00e29c76","figures":["los","outcome","score"],"primary":"los"}', '模拟数据 · 三组科研图表', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-LOS' AND step_key='fig')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-LOS', 'pack', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"dac2b02b5b7d316caeb473b1d2db3f75768dc1bf4435febba827096e00e29c76","example":"los","files":27,"report":"99 位患者中，37 人停留满 7 天，占 37.4%。"}', '模拟数据 · 示例研究包', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-LOS' AND step_key='pack')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_topic_achievement (achieve_code, topic_code, achieve_type, title, note, create_by, create_time)
    SELECT 'DEMO-LOS-REPORT', 'DEMO-LOS', 'REPORT', '【模拟示例】肺部感染患者的早期监测与长住 ICU · 研究报告', '模拟研究。99 位患者中，37 人停留满 7 天，占 37.4%。 查看七步与下载研究包 /app/workspace?example=los&step=pack', 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic_achievement WHERE achieve_code='DEMO-LOS-REPORT')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-LOS' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_topic (topic_code, topic_name, topic_level, topic_path, topic_desc, research_field, owner_username, status, sort_no, create_by, create_time)
    SELECT 'DEMO-OUTCOME', '【模拟示例】高龄合并慢病患者的用药与出科去向', 1, '/DEMO-OUTCOME/', '80 岁及以上、合并高血压或糖尿病且有指定用药执行记录的患者中，多少人转入院内其他病区？ 排除创伤诊断，按出科去向统计人数，同时观察首日最低心率和前 12 小时乳酸均值。 所有记录均由程序模拟生成，供演示使用。', '研究流程示例', 'admin', 'ARCHIVED', 901, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-OUTCOME')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_sys_user WHERE username='admin' AND role='ADMIN' AND del_flag='0')
      AND NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME' AND (create_by IS NULL OR create_by<>'ccr-example-seed'));

INSERT INTO zing_ccr_db_prod.research_project (project_code, project_name, owner_name, stage, progress, project_status, description, status, sort_no, create_by, create_time)
    SELECT 'DEMO-OUTCOME', '【模拟示例】高龄合并慢病患者的用药与出科去向', 'admin', 'closed', 100, 'closed', '内置模拟研究。26 位高龄患者中，16 人转入院内其他病区，占 61.5%。 出科去向只反映本次 ICU 停留结束时的记录，不能据此推断出院后结局。', 'EXAMPLE', 901, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_sys_user WHERE username='admin' AND role='ADMIN' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_member (project_code, username, member_role, create_by, create_time)
    SELECT 'DEMO-OUTCOME', 'admin', 'PI', 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_member WHERE project_code='DEMO-OUTCOME' AND username='admin')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_sys_user WHERE username='admin' AND role='ADMIN' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_topic_project (topic_code, project_code, relation_type, create_by, create_time)
    SELECT 'DEMO-OUTCOME', 'DEMO-OUTCOME', 'CORE', 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic_project WHERE topic_code='DEMO-OUTCOME' AND project_code='DEMO-OUTCOME')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-OUTCOME', 'literature', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"47e6384b8194ac3baf56c35d43d0a35b5fbc24f094852a644103cff5a205c60c","pmid":"28917002","reading":"借鉴文献对高龄人群的年龄界定。本例仅观察 ICU 出科去向，未模拟衰弱评估和 30 天随访。"}', '模拟数据 · 文献与选题', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-OUTCOME' AND step_key='literature')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-OUTCOME', 'pico', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"47e6384b8194ac3baf56c35d43d0a35b5fbc24f094852a644103cff5a205c60c","outcome":"排除创伤诊断，按出科去向统计人数，同时观察首日最低心率和前 12 小时乳酸均值。","level":"E2","avoid":"出科去向只反映本次 ICU 停留结束时的记录，不能据此推断出院后结局。"}', '模拟数据 · 研究问题', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-OUTCOME' AND step_key='pico')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-OUTCOME', 'cohort', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"47e6384b8194ac3baf56c35d43d0a35b5fbc24f094852a644103cff5a205c60c","steps":[{"label":"初始模拟 ICU 停留","remaining":360,"excluded":0},{"label":"年龄 ≥ 18 岁","remaining":322,"excluded":38},{"label":"年龄 ≥ 80 岁","remaining":66,"excluded":256},{"label":"诊断含高血压或糖尿病","remaining":46,"excluded":20},{"label":"排除住院诊断含创伤","remaining":43,"excluded":3},{"label":"48h 内有药品 A 执行记录","remaining":27,"excluded":16},{"label":"每人保留首次符合条件的停留","remaining":26,"excluded":1}],"total":26,"analysisUnit":"patient","indexCase":"first_eligible"}', '模拟数据 · 跨表筛选与患者去重', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-OUTCOME' AND step_key='cohort')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-OUTCOME', 'vars', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"47e6384b8194ac3baf56c35d43d0a35b5fbc24f094852a644103cff5a205c60c","columns":["age","gender","losDays","sofa","sofaMissing","outcome","lab","repeats","heart","drug"],"headers":["模拟患者","模拟住院","模拟停留","年龄","性别","住院诊断","停留小时","出科去向","乳酸 12h 均值 (mmol/L)","乳酸 24h 记录数","心率 24h 最小值 (次/分)","药品 A 48h 执行数","首日SOFA总分","缺失项数","呼吸","凝血","肝","循环","神经","肾"]}', '模拟数据 · 示例指标清单', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-OUTCOME' AND step_key='vars')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-OUTCOME', 'table', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"47e6384b8194ac3baf56c35d43d0a35b5fbc24f094852a644103cff5a205c60c","groupBy":"gender","total":26,"variables":["age","losDays","sofa","sofaMissing","outcome","lab","repeats","heart","drug"],"resultFingerprint":"a2994bbc9ccccfdb47ac6c3653aca88ec44e5e2bb2d7bfd865e3e8d93b99f223"}', '模拟数据 · 分组基线表', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-OUTCOME' AND step_key='table')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-OUTCOME', 'fig', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"47e6384b8194ac3baf56c35d43d0a35b5fbc24f094852a644103cff5a205c60c","figures":["los","outcome","score"],"primary":"outcome"}', '模拟数据 · 三组科研图表', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-OUTCOME' AND step_key='fig')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-OUTCOME', 'pack', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"47e6384b8194ac3baf56c35d43d0a35b5fbc24f094852a644103cff5a205c60c","example":"outcome","files":27,"report":"26 位高龄患者中，16 人转入院内其他病区，占 61.5%。"}', '模拟数据 · 示例研究包', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-OUTCOME' AND step_key='pack')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_topic_achievement (achieve_code, topic_code, achieve_type, title, note, create_by, create_time)
    SELECT 'DEMO-OUTCOME-REPORT', 'DEMO-OUTCOME', 'REPORT', '【模拟示例】高龄合并慢病患者的用药与出科去向 · 研究报告', '模拟研究。26 位高龄患者中，16 人转入院内其他病区，占 61.5%。 查看七步与下载研究包 /app/workspace?example=outcome&step=pack', 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic_achievement WHERE achieve_code='DEMO-OUTCOME-REPORT')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-OUTCOME' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_topic (topic_code, topic_name, topic_level, topic_path, topic_desc, research_field, owner_username, status, sort_no, create_by, create_time)
    SELECT 'DEMO-SCORE', '【模拟示例】连续监测患者的首日 SOFA 完整度', 1, '/DEMO-SCORE/', '成人 ICU 停留满 24 小时、首日有复测乳酸且前 6 小时有心率记录时，六项评分有多少人齐全？ 取入科后首个 24 小时的模拟评分。六项齐全时计算总分和各项均值，另报缺失数。 所有记录均由程序模拟生成，供演示使用。', '研究流程示例', 'admin', 'ARCHIVED', 902, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-SCORE')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_sys_user WHERE username='admin' AND role='ADMIN' AND del_flag='0')
      AND NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE' AND (create_by IS NULL OR create_by<>'ccr-example-seed'));

INSERT INTO zing_ccr_db_prod.research_project (project_code, project_name, owner_name, stage, progress, project_status, description, status, sort_no, create_by, create_time)
    SELECT 'DEMO-SCORE', '【模拟示例】连续监测患者的首日 SOFA 完整度', 'admin', 'closed', 100, 'closed', '内置模拟研究。153 位患者中，136 人六项齐全，占 88.9%。其余 17 人未进入分项均值计算。 缺失的评分不补零。各分项用于演示描述统计，无法据此判断个体风险或治疗效果。', 'EXAMPLE', 902, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_sys_user WHERE username='admin' AND role='ADMIN' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_member (project_code, username, member_role, create_by, create_time)
    SELECT 'DEMO-SCORE', 'admin', 'PI', 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_member WHERE project_code='DEMO-SCORE' AND username='admin')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_sys_user WHERE username='admin' AND role='ADMIN' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_topic_project (topic_code, project_code, relation_type, create_by, create_time)
    SELECT 'DEMO-SCORE', 'DEMO-SCORE', 'CORE', 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic_project WHERE topic_code='DEMO-SCORE' AND project_code='DEMO-SCORE')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-SCORE', 'literature', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"a3cef4c3175fff395d5ef5a12e0499af95471c15916a9fd6882a9a3354512f81","pmid":"9824069","reading":"文献按日评估多个器官系统。本例仅展示首日，先核对六项完整度，再计算均值。"}', '模拟数据 · 文献与选题', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-SCORE' AND step_key='literature')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-SCORE', 'pico', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"a3cef4c3175fff395d5ef5a12e0499af95471c15916a9fd6882a9a3354512f81","outcome":"取入科后首个 24 小时的模拟评分。六项齐全时计算总分和各项均值，另报缺失数。","level":"E2","avoid":"缺失的评分不补零。各分项用于演示描述统计，无法据此判断个体风险或治疗效果。"}', '模拟数据 · 研究问题', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-SCORE' AND step_key='pico')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-SCORE', 'cohort', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"a3cef4c3175fff395d5ef5a12e0499af95471c15916a9fd6882a9a3354512f81","steps":[{"label":"初始模拟 ICU 停留","remaining":360,"excluded":0},{"label":"年龄 ≥ 18 岁","remaining":322,"excluded":38},{"label":"ICU 停留 ≥ 24 小时","remaining":256,"excluded":66},{"label":"24h 内乳酸记录 ≥ 2 条","remaining":193,"excluded":63},{"label":"6h 内有心率记录","remaining":184,"excluded":9},{"label":"每人保留首次符合条件的停留","remaining":153,"excluded":31}],"total":153,"analysisUnit":"patient","indexCase":"first_eligible"}', '模拟数据 · 跨表筛选与患者去重', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-SCORE' AND step_key='cohort')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-SCORE', 'vars', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"a3cef4c3175fff395d5ef5a12e0499af95471c15916a9fd6882a9a3354512f81","columns":["age","gender","losDays","sofa","sofaMissing","outcome","lab","repeats","heart","drug"],"headers":["模拟患者","模拟住院","模拟停留","年龄","性别","住院诊断","停留小时","出科去向","乳酸 24h 最大值 (mmol/L)","乳酸 24h 记录数","心率 6h 最大值 (次/分)","药品 A 48h 执行数","首日SOFA总分","缺失项数","呼吸","凝血","肝","循环","神经","肾"]}', '模拟数据 · 示例指标清单', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-SCORE' AND step_key='vars')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-SCORE', 'table', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"a3cef4c3175fff395d5ef5a12e0499af95471c15916a9fd6882a9a3354512f81","groupBy":"outcome","total":153,"variables":["age","gender","losDays","sofa","sofaMissing","lab","repeats","heart","drug"],"resultFingerprint":"52adb8ff092ed1d50820bd1bbc2e884e6ed3d706ca2c23ac73063d7f86192297"}', '模拟数据 · 分组基线表', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-SCORE' AND step_key='table')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-SCORE', 'fig', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"a3cef4c3175fff395d5ef5a12e0499af95471c15916a9fd6882a9a3354512f81","figures":["los","outcome","score"],"primary":"score"}', '模拟数据 · 三组科研图表', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-SCORE' AND step_key='fig')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_project_step (project_code, step_key, evidence_json, note, done_by, done_time, create_by, create_time)
    SELECT 'DEMO-SCORE', 'pack', '{"synthetic":true,"version":"CCR-DEMO-2","fingerprint":"a3cef4c3175fff395d5ef5a12e0499af95471c15916a9fd6882a9a3354512f81","example":"score","files":27,"report":"153 位患者中，136 人六项齐全，占 88.9%。其余 17 人未进入分项均值计算。"}', '模拟数据 · 示例研究包', 'ccr-example-seed', CURRENT_TIMESTAMP, 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project_step WHERE project_code='DEMO-SCORE' AND step_key='pack')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0');

INSERT INTO zing_ccr_db_prod.research_topic_achievement (achieve_code, topic_code, achieve_type, title, note, create_by, create_time)
    SELECT 'DEMO-SCORE-REPORT', 'DEMO-SCORE', 'REPORT', '【模拟示例】连续监测患者的首日 SOFA 完整度 · 研究报告', '模拟研究。153 位患者中，136 人六项齐全，占 88.9%。其余 17 人未进入分项均值计算。 查看七步与下载研究包 /app/workspace?example=score&step=pack', 'ccr-example-seed', CURRENT_TIMESTAMP FROM DUAL
    WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic_achievement WHERE achieve_code='DEMO-SCORE-REPORT')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0')
      AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_project WHERE project_code='DEMO-SCORE' AND create_by='ccr-example-seed' AND del_flag='0');
