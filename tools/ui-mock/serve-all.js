/**
 * 全站界面验收用的样例数据服务：静态文件直出 + 所有 /api/* 返回写死的样例。
 *
 * 【它证明什么、不证明什么】
 * 证明：19 个页面在深色令牌下真的渲染出来了 —— 结构在、图表在、没有花白底、
 *      没有横向溢出、没有脚本异常。
 * 不证明：SQL 查得对、权限判得对、真实数据下的口径正确。那些要靠真库。
 *
 * 【为什么必须有这一层】
 * 本轮改造的判据是"视觉"：令牌换没换干净、暗底上还能不能读出层级、
 * 图表刻度会不会变成一片白线。这些只有把页面真的跑起来再看才知道。
 * 本机连不上内网库（192.0.2.10:23306 超时），登录接口直接 500，
 * 于是所有页面都停在骨架 —— 用真服务做视觉验收在这台机器上走不通。
 *
 * 样例数据刻意"脏"一点：长课题名、长变量名、九位数字、空值、失败状态都有，
 * 因为只有在这种数据下才看得出"会不会被挤破"。全是整形数据等于没测。
 *
 * 用法：
 *   node tools/ui-mock/serve-all.js
 *   然后 node tools/ui-shot.js http://127.0.0.1:4600/app/quality.html <任意串> out.jpg
 *   （本服务不校验 token，ccr_token 随便填一个非空值即可）
 */
const http = require('http');
const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '../../src/main/resources/static');
const PORT = Number(process.env.MOCK_PORT || 4600);

const MIME = {
    '.html': 'text/html; charset=utf-8',
    '.css': 'text/css; charset=utf-8',
    '.js': 'application/javascript; charset=utf-8',
    '.svg': 'image/svg+xml',
    '.png': 'image/png',
    '.ico': 'image/x-icon'
};

function json(res, body, code) {
    res.writeHead(code || 200, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify(body));
}

const SESSION = {
    authenticated: true, username: 'doctor', role: 'ADMIN', displayName: '张明',
    name: '张明', roles: ['ADMIN'],
    capabilities: { WRITE: true, DATASET_BUILD: true, PROJECT_WRITE: true, PROJECT_DELETE: true, ADMIN: true, EXPORT: true, PACK_CREATE: true }
};

/* ---------------- 首页 ---------------- */

const HOME_PROJECTS = {
    rows: [
        { projectCode: 'PRJ-2026-001', projectName: '脓毒症相关急性肾损伤的早期液体复苏策略与肾替代时机',
          projectStatus: 'active', stage: 'cohort', progress: 60, pinned: true,
          memberRole: 'PI', lastActiveTime: '2026-12-06 21:14:00', lastBuildTime: '2026-12-05 09:02:00' },
        { projectCode: 'PRJ-2026-004', projectName: 'ARDS 俯卧位通气时长与 28 天病死率',
          projectStatus: 'active', stage: 'vars', progress: 40, pinned: false,
          memberRole: 'PI', lastActiveTime: '2026-12-06 10:30:00', lastBuildTime: null },
        { projectCode: 'PRJ-2026-007', projectName: 'ICU 获得性衰弱与早期活动剂量反应关系',
          projectStatus: 'active', stage: 'pico', progress: 20, pinned: false,
          memberRole: 'RA', lastActiveTime: '2026-12-04 16:45:00', lastBuildTime: null }
    ]
};

const PROJECTS = {
    total: 4,
    byStatus: { active: 3, closed: 1 },
    rows: [
        { projectCode: 'PRJ-2026-001',
          projectName: '脓毒症相关急性肾损伤的早期液体复苏策略与肾替代时机',
          description: '比较限制性与宽松液体策略对 AKI 分期进展的影响',
          projectStatus: 'active', stage: 'cohort', progress: 60, ownerName: '张明',
          cohortSize: 1807, cohortFilter: '{"ageMin":18}', snapshotBatch: 'DEMO-01',
          ethicNo: '2026-KY-014', createTime: '2026-10-11 09:20:00',
          stepKeys: ['literature', 'pico', 'cohort'] },
        { projectCode: 'PRJ-2026-004', projectName: 'ARDS 俯卧位通气时长与 28 天病死率',
          description: null, projectStatus: 'active', stage: 'vars', progress: 40,
          ownerName: '李静', cohortSize: 623, ethicNo: '2026-KY-021',
          createTime: '2026-11-02 14:05:00', stepKeys: ['literature', 'pico', 'cohort', 'vars', 'table'] },
        { projectCode: 'PRJ-2026-007', projectName: 'ICU 获得性衰弱与早期活动剂量反应关系',
          description: '按活动剂量分层观察肌力恢复曲线', projectStatus: 'active',
          stage: 'pico', progress: 20, ownerName: '王海涛', cohortSize: null,
          ethicNo: null, createTime: '2026-11-28 08:40:00', stepKeys: ['literature'] },
        { projectCode: 'PRJ-2025-019', projectName: '重症患者血糖变异度与预后',
          description: null, projectStatus: 'closed', stage: 'pack', progress: 100,
          ownerName: '张明', cohortSize: 4210, ethicNo: '2025-KY-088',
          createTime: '2025-03-14 10:00:00',
          stepKeys: ['literature', 'pico', 'cohort', 'vars', 'table', 'fig', 'pack'] }
    ]
};

const TOPICS = {
    topics: [
        { topicCode: 'T01', parentCode: null, topicName: '脓毒症', level: 1, projectCount: 3,
          coverage: 78.4, accessible: true, tags: ['液体复苏', 'AKI'] },
        { topicCode: 'T0101', parentCode: 'T01', topicName: '脓毒症相关肾损伤', level: 2,
          projectCount: 2, coverage: 71.2, accessible: true, tags: ['肾替代'] },
        { topicCode: 'T02', parentCode: null, topicName: '呼吸衰竭与机械通气', level: 1,
          projectCount: 2, coverage: 64.9, accessible: true, tags: ['俯卧位'] },
        { topicCode: 'T03', parentCode: null, topicName: 'ICU 获得性衰弱', level: 1,
          projectCount: 1, coverage: 42.0, accessible: true, tags: [] },
        { topicCode: 'T04', parentCode: null, topicName: '院内感染与耐药菌', level: 1,
          projectCount: 0, coverage: 0, accessible: false, tags: [] }
    ],
    stats: { total: 5, covered: 4 }
};

const TOPIC_ACHIEVEMENTS = {
    rows: [
        { kind: '论文', title: '限制性液体策略对脓毒症 AKI 分期进展的影响',
          detail: 'Critical Care 2026; 已接收', effectStart: '2026-11-20' },
        { kind: '数据集', title: '脓毒症 AKI 研究宽表 v3', detail: '1,807 行 × 146 列' }
    ]
};

/* ---------------- 文献 ---------------- */

const LITERATURE = {
    rows: [
        { pmid: '38120041', title: 'Restrictive versus liberal fluid strategy in sepsis-associated acute kidney injury: a multicentre cohort study',
          authorsText: 'Zhang M, Li J, Wang H, et al.', authorCount: 9, journalName: 'Critical Care',
          pubYear: 2026, volume: '30', issue: '2', citedByCount: 128, source: 'PUBMED',
          doi: '10.1186/s13054-026-0412-8', abstractText: 'Background: fluid strategy remains controversial…',
          keywords: 'sepsis; AKI; fluid', language: 'eng', snapshotMonth: '2026-11',
          institutionCount: 12, clickCount: 340 },
        { pmid: '38099112', title: 'Timing of renal replacement therapy in critically ill patients with acute kidney injury',
          authorsText: 'Chen X, Zhao Y, et al.', authorCount: 6, journalName: 'Intensive Care Medicine',
          pubYear: 2025, volume: '51', issue: '11', citedByCount: 402, source: 'PUBMED',
          doi: '10.1007/s00134-025-0781-3', abstractText: 'Purpose: to assess early versus late initiation…',
          keywords: 'RRT; timing', language: 'eng', snapshotMonth: '2026-11',
          institutionCount: 24, clickCount: 512 },
        { pmid: '38055201', title: 'Prone positioning duration and mortality in moderate-to-severe ARDS',
          authorsText: 'Wang H, Sun L, et al.', authorCount: 4, journalName: 'Annals of Intensive Care',
          pubYear: 2025, volume: '15', issue: '4', citedByCount: 87, source: 'CNKI',
          doi: null, abstractText: '背景：俯卧位通气时长与预后关系尚不明确…',
          keywords: 'ARDS; 俯卧位', language: 'chi', snapshotMonth: '2026-10',
          institutionCount: 5, clickCount: 91 }
    ],
    total: 3, rowTotal: 3, page: 1, pages: 1, size: 20,
    sorts: [
        { key: 'relevance', label: '相关度' },
        { key: 'year', label: '发表年' },
        { key: 'cited', label: '引用数' }
    ],
    sort: 'relevance',
    mode: 'FUZZY', q: '', degraded: false,
    updated: '2026-11-30 03:00:00', errors: [], errorsTruncated: false,
    snapshotMonth: '2026-11'
};

const LITERATURE_STATS = {
    byYear: [
        { key: '2019', n: 412 }, { key: '2020', n: 688 },
        { key: '2021', n: 940 }, { key: '2022', n: 1186 },
        { key: '2023', n: 1420 }, { key: '2024', n: 1633 },
        { key: '2025', n: 1802 }, { key: '2026', n: 1511 }
    ],
    bySource: [
        { key: 'PUBMED', n: 8120 },
        { key: 'CNKI', n: 2610 },
        { key: 'WANFANG', n: 940 }
    ],
    byJournal: [
        { key: 'Critical Care Medicine', n: 412 },
        { key: 'Intensive Care Medicine', n: 388 },
        { key: 'Critical Care', n: 351 },
        { key: 'Annals of Intensive Care', n: 287 },
        { key: '中华重症医学杂志', n: 264 },
        { key: 'Journal of Critical Care', n: 201 },
        { key: 'Shock', n: 180 },
        { key: 'Chest', n: 164 },
        { key: '中华内科杂志', n: 140 },
        { key: 'Resuscitation', n: 121 }
    ],
    total: 11670,
    note: '引用数为导入时的快照'
};

/* ---------------- 变量字典 ---------------- */

const VARIABLES = {
    groups: [
        { module: 'lab', name: '检验', groupName: '检验', count: 3, statsSupported: true,
          items: [
              { code: '502227', name: '血小板计数', displayName: '血小板计数', unit: '10^9/L', type: '数值（带单位）' },
              { code: '502229', name: '肌酐', displayName: '肌酐', unit: 'μmol/L', type: '数值（带单位）' },
              { code: '502231', name: '总胆红素', displayName: '总胆红素', unit: 'μmol/L', type: '数值（带单位）' }
          ] },
        { module: 'observe', name: '观察项', groupName: '观察项', count: 3, statsSupported: true,
          items: [
              { code: 'oi_tiwen', name: '体温', displayName: '体温', unit: '℃', type: '数值（带单位）' },
              { code: 'oi_cvp', name: '中心静脉压', displayName: '中心静脉压', unit: 'cmH2O', type: '数值（带单位）' },
              { code: 'oi_dabian', name: '大便性状', displayName: '大便性状', unit: '', type: '文本' }
          ] },
        { module: 'drug', name: '药品', groupName: '药品', count: 1, statsSupported: true,
          items: [{ code: 'demo_drug', name: '示例药品', unit: '', type: '未声明' }] },
        { module: 'score', name: '评分', groupName: '评分', count: 2, statsSupported: false,
          items: [
              { code: 'sofa', name: 'SOFA 评分', displayName: 'SOFA 评分', unit: '分', type: '数值' },
              { code: 'apache2', name: 'APACHE II 评分', displayName: 'APACHE II 评分', unit: '分', type: '数值' }
          ] }
    ],
    total: 9, baseCount: 6623, baseLabel: 'ICU 停留',
    defs: [], degraded: false, note: null
};

for (const group of VARIABLES.groups) {
    for (const item of group.items) item.sourceUnit = item.unit;
}

const VAR_STATS = {
    drug: { items: [{ code: 'demo_drug', covered: 794 }] },
    lab: { items: [{ code: '502227', covered: 3154 }, { code: '502229', covered: 3151 },
                   { code: '502231', covered: 3098 }] },
    observe: { items: [{ code: 'oi_tiwen', covered: 575 }, { code: 'oi_cvp', covered: 268 },
                       { code: 'oi_dabian', covered: 12 }] }
};

/* ---------------- 队列检索 ---------------- */

const COHORT_ROWS = [
    { patientId: 'P100231', sex: '男', age: 67, ageApproximate: false, ward: 'ICU-1',
      inDepart: '2025-01-04', outDepart: '2025-01-11', losDays: 7.2,
      diagnosis: '脓毒性休克', outcome: 'death' },
    { patientId: 'P100455', sex: '女', age: 54, ageApproximate: true, ward: 'ICU-2',
      inDepart: '2025-01-06', outDepart: '2025-01-09', losDays: 3.1,
      diagnosis: '急性肾损伤', outcome: 'discharge' },
    { patientId: 'P100788', sex: '男', age: 72, ageApproximate: false, ward: 'ICU-1',
      inDepart: '2025-01-08', outDepart: '2025-01-19', losDays: 10.8,
      diagnosis: null, outcome: 'transfer_ward' },
    { patientId: 'P100902', sex: '女', age: 81, ageApproximate: false, ward: 'ICU-3',
      inDepart: '2025-01-09', outDepart: '2025-01-12', losDays: 2.6,
      diagnosis: '重症肺炎', outcome: 'discharge' },
    { patientId: 'P101133', sex: '男', age: 45, ageApproximate: false, ward: 'ICU-2',
      inDepart: '2025-01-11', outDepart: '2025-01-25', losDays: 14.0,
      diagnosis: '多发伤', outcome: 'death' }
];

const COHORT = {
    total: 523, patientTotal: 498,
    unitTotal: 523, unitLabel: '条停留',
    overview: {
        count: 523,
        age: [0, 4, 16, 28, 52, 80, 120, 110, 88, 25, 0],
        los: [158, 160, 105, 65, 31, 4],
        sex: { 男: 302, 女: 221 },
        outcome: { discharge: 402, death: 78, transfer_ward: 43 }
    },
    filter: ['观察项：体温 ≥ 37.2（入科 24h 内）', '年龄 ≥ 18'],
    filterEmpty: false,
    rows: COHORT_ROWS,
    note: null,
    diagnosisCoverage: { covered: 511, total: 523, percent: 97.7 },
    itemCoverage: {
        observations: { covered: 523, total: 523, percent: 100 },
        labs: { covered: 254, total: 523, percent: 48.6 }
    },
    age: { buckets: [
        { key: '18-44', count: 62 }, { key: '45-59', count: 118 },
        { key: '60-74', count: 186 }, { key: '75-89', count: 132 },
        { key: '90+', count: 25 }
    ] },
    los: { buckets: [
        { key: '≤1', count: 88 }, { key: '2-3', count: 149 },
        { key: '4-7', count: 176 }, { key: '8-14', count: 79 },
        { key: '15+', count: 31 }
    ] },
    sex: { buckets: [{ key: '男', count: 302 }, { key: '女', count: 221 }] },
    outcome: { buckets: [
        { key: '出院', count: 402 }, { key: '死亡', count: 78 },
        { key: '转科', count: 43 }
    ] }
};

const COHORT_FUNNEL = {
    baseAvailable: 6623, finalCount: 523, consistent: true,
    steps: [
        { label: '观察项「体温 ≥ 37.2」', remaining: 4210, excluded: 2413, excludedPercent: 36.4 },
        { label: '年龄 ≥ 18', remaining: 4188, excluded: 22, excludedPercent: 0.5 },
        { label: 'ICU 停留 ≥ 24h', remaining: 523, excluded: 3665, excludedPercent: 87.5 }
    ]
};

/* ---------------- 通知 ---------------- */

const NOTIFY_MESSAGES = {
    rows: [
        { id: 1, msgCode: 'MSG-20261206-0001', title: 'ETL 任务 etl_fact_lab 连续两轮失败',
          content: '源库 fact_lab 抽取在 2026-12-06 03:12 与 04:12 两轮均失败，原因：源端连接超时。影响 fact_lab 与下游派生 SOFA。',
          level: 'URGENT', bizType: 'ETL', bizCode: 'etl_fact_lab', channel: 'IN_APP',
          createTime: '2026-12-06 04:15:00',
          readFlag: '0', ackFlag: '0', refType: 'etl' },
        { id: 2, msgCode: 'MSG-20261206-0002', title: '数据质量：SOFA 完整性失败率达 95.2%',
          content: '本批 SOFA 六项齐全的停留仅 4.8%。凝血/肝/循环/肾四项依赖的事实层尚未装载。',
          level: 'WARN', bizType: 'QUALITY', bizCode: 'DQ-SOFA', channel: 'IN_APP',
          createTime: '2026-12-06 02:30:00',
          readFlag: '0', ackFlag: '0', refType: 'page' },
        { id: 3, msgCode: 'MSG-20261205-0003', title: '研究包 PK-20261205-01 已生成',
          content: '数据集 DS-AKI-003 快照批号 20261205，共 1,807 行 × 146 列，文件 42.8 MB，可下载。',
          level: 'INFO', bizType: 'PACK', bizCode: 'PK-20261205-01', channel: 'IN_APP',
          createTime: '2026-12-05 22:40:00',
          readFlag: '1', ackFlag: '1', refType: 'pack' },
        { id: 4, msgCode: 'MSG-20261205-0004', title: '课题 PRJ-2026-001 队列已更新',
          content: '队列规模由 1,742 变为 1,807（新增 65 条停留）。已确认的 Table 1 需重新生成。',
          level: 'INFO', bizType: 'PROJECT', bizCode: 'PRJ-2026-001', channel: 'IN_APP',
          createTime: '2026-12-05 18:02:00',
          readFlag: '1', ackFlag: '0', refType: 'project' },
        { id: 5, msgCode: 'MSG-20261205-0005', title: '数据集授权已变更',
          content: '李静 被授予数据集 DS-AKI-003 的只读权限，操作人 张明。',
          level: 'INFO', bizType: 'SECURITY', bizCode: 'DS-AKI-003', channel: 'IN_APP',
          createTime: '2026-12-05 11:20:00',
          readFlag: '1', ackFlag: '1', refType: null },
        { id: 6, msgCode: 'MSG-20261205-0006', title: 'ETL 通道 etl_dim_item 已恢复',
          content: '由王海涛于 2026-12-05 09:40 恢复运行，暂停原因：字典同步源端维护。',
          level: 'INFO', bizType: 'ETL', bizCode: 'etl_dim_item', channel: 'IN_APP',
          createTime: '2026-12-05 09:40:00',
          readFlag: '1', ackFlag: '1', refType: null },
        { id: 7, msgCode: 'MSG-20261204-0007', title: '课题 PRJ-2026-004 里程碑逾期',
          content: '「入组满 200 例」计划完成日 2026-12-03，当前 168 例。',
          level: 'WARN', bizType: 'MILESTONE', bizCode: 'PRJ-2026-004', channel: 'IN_APP',
          createTime: '2026-12-04 09:10:00',
          readFlag: '0', ackFlag: '0', refType: 'project' },
        { id: 8, msgCode: 'MSG-20261203-0008', title: '变量字典新增 12 个观察项',
          content: '本次同步新增 12 个观察项（含 4 项血气），覆盖 3,204 条停留。',
          level: 'INFO', bizType: 'DATASET', bizCode: 'VAR-OBS-2026', channel: 'IN_APP',
          createTime: '2026-12-03 15:22:00',
          readFlag: '1', ackFlag: '0', refType: 'page' }
    ],
    total: 8, unread: 3, truncated: false,
    counts: { URGENT: 1, WARNING: 2, INFO: 5 }
};

const NOTIFY_PREFS = {
    rows: [
        { bizCode: 'ETL', label: 'ETL 抽取', inApp: true, mail: true, ding: false, enabled: true },
        { bizCode: 'QUALITY', label: '数据质量', inApp: true, mail: true, ding: false, enabled: true },
        { bizCode: 'PACK', label: '研究包', inApp: true, mail: false, ding: false, enabled: true },
        { bizCode: 'COHORT', label: '队列变更', inApp: true, mail: false, ding: false, enabled: true },
        { bizCode: 'ADMIN', label: '权限变更', inApp: true, mail: true, ding: false, enabled: true }
    ]
};

const NOTIFY_RULES = {
    rows: [
        { id: 1, ruleName: 'ETL 连续失败 ≥ 2 次', bizCode: 'ETL', level: 'URGENT',
          channel: '站内 + 邮件', enabled: true, targetRoles: 'ADMIN,RA' },
        { id: 2, ruleName: 'DQ 失败率 ≥ 30%', bizCode: 'QUALITY', level: 'WARN',
          channel: '站内', enabled: true, targetRoles: 'ADMIN' },
        { id: 3, ruleName: '研究包生成完成', bizCode: 'PACK', level: 'INFO',
          channel: '站内', enabled: true, targetRoles: 'PI,RA' }
    ]
};

const NOTIFY_CHANNELS = {
    rows: [
        { id: 1, channelName: '站内消息', channelType: 'INAPP', enabled: true,
          config: '默认通道', lastCheckResult: 'OK' },
        { id: 2, channelName: 'SMTP 邮件', channelType: 'MAIL', enabled: true,
          config: 'smtp.192.0.2.11:25', lastCheckResult: 'OK' },
        { id: 3, channelName: '钉钉机器人', channelType: 'DING', enabled: false,
          config: '未配置 webhook', lastCheckResult: null }
    ]
};

/* ---------------- 数据集 ---------------- */

const DATASETS = {
    // 前端的 data.datasets.rows 取行；后端 registeredDatasets 也是包一层 rows
    datasets: { available: true, rows: [
        { datasetCode: 'DS-DEMO-01', datasetName: '主分析 · 冻结样例', projectCode: 'PRJ-2026-001',
          tableName: 'research_ds_t1_demo', rowCount: 1807, columnCount: 5, buildStatus: 'ready',
          lastBuildTime: '2026-12-12T09:30:00', frozenBaseline: true, snapshotBatch: 'DEMO-01' },
        { datasetCode: 'DS-AKI-003', datasetName: '脓毒症 AKI 研究宽表 v3',
          description: '按 PRJ-2026-001 队列构建，含 146 个变量',
          projectCode: 'PRJ-2026-001', rowCount: 1807, columnCount: 146,
          buildStatus: 'READY', lastBuildTime: '2026-12-05 09:02:00',
          exportCode: 'EX-20261205-01', scope: 'PROJECT' },
        { datasetCode: 'DS-ARDS-001', datasetName: 'ARDS 俯卧位队列',
          description: null, projectCode: 'PRJ-2026-004', rowCount: 623,
          columnCount: 88, buildStatus: 'BUILDING', lastBuildTime: '2026-12-06 01:10:00',
          exportCode: null, scope: 'PROJECT' },
        { datasetCode: 'DS-WEAK-002', datasetName: 'ICU 获得性衰弱随访表（含 2025 年历史批次，字段仍在补全中）',
          description: '长名称压力测试：这份数据集的名称刻意写成一句完整的话，用来检查表格会不会被撑破',
          projectCode: 'PRJ-2026-007', rowCount: 0, columnCount: 42,
          buildStatus: 'FAILED', lastBuildTime: '2026-12-04 15:30:00',
          exportCode: null, scope: 'PROJECT' }
    ] },
    // 层前缀与后端 DatasetService.LAYERS 完全一致（stg_/map_/dim_/fact_/derived_/research_/job_）
    layers: [
        { prefix: 'stg_', layerName: '落地层', tableCount: 14, estimatedRows: 18420933,
          lastUpdate: '2026-12-06T03:12:00' },
        { prefix: 'map_', layerName: '映射层', tableCount: 6, estimatedRows: 248012,
          lastUpdate: '2026-12-05T22:40:00' },
        { prefix: 'dim_', layerName: '维表层', tableCount: 22, estimatedRows: 68204,
          lastUpdate: '2026-12-06T02:30:00' },
        { prefix: 'fact_', layerName: '事实层', tableCount: 19, estimatedRows: 12048821,
          lastUpdate: '2026-12-06T03:08:00' },
        { prefix: 'derived_', layerName: '派生层', tableCount: 9, estimatedRows: 218433,
          lastUpdate: '2026-12-05T21:15:00' },
        { prefix: 'research_', layerName: '研究层', tableCount: 6, estimatedRows: 1807,
          lastUpdate: '2026-12-05T09:02:00' },
        { prefix: 'job_', layerName: '运维层', tableCount: 5, estimatedRows: 0,
          lastUpdate: null }
    ],
    total: 3, degraded: false,
    note: '估计行数来自 information_schema，非精确计数'
};

const BASELINE_OPTIONS = [{ key: 'outcome', label: '出科结局' }];

// 样例也遵循 Table1Service 契约。整体列单列，分组只包含实际类别。
function baselineSample(url) {
    const grouped = url.searchParams.get('groupBy') === 'outcome';
    const labels = grouped ? ['出院', '死亡'] : [];
    function continuous(n, mean, sd, missing = 0) {
        return { n, mean, sd, normal: true, display: mean + ' ± ' + sd, missing,
            missingRate: Number((missing * 100 / (n + missing)).toFixed(1)) };
    }
    function sex(n, male) {
        return { total: n, n, missing: 0, missingRate: 0, categories: [['男', male], ['女', n - male]].map(([label, count]) => ({
            label, n: count, pct: 100 * count / n, display: count + ' (' + (100 * count / n).toFixed(1) + '%)'
        })) };
    }
    function row(key, label, group, unit, cells, effect) {
        return {
            key, label, group, unit, kind: key === 'sex' ? 'binary' : 'continuous',
            overall: cells[0], byGroup: grouped ? { 出院: cells[1], 死亡: cells[2] } : {},
            test: grouped ? { computed: false, note: '样例未做检验' } : null,
            smd: grouped ? { computed: true, display: effect } : null
        };
    }
    const sample = {
        total: 1807, filter: ['年龄 ≥ 18 岁'], filterEmpty: false, unitLabel: '条停留',
        snapshotBatch: 'DEMO-01', batchSource: url.searchParams.has('projectCode') ? 'specified' : 'current',
        groupKey: grouped ? 'outcome' : null, groupLabel: grouped ? '出科结局' : null,
        groupValues: labels, groupSizes: grouped ? { 出院: 1629, 死亡: 178 } : {},
        rows: [
            row('age', '年龄', '人口学特征', '岁', [continuous(1807, 61.4, 14.8),
                continuous(1629, 60.9, 15.1), continuous(178, 66.2, 13.4)], '0.37'),
            row('sex', '性别', '人口学特征', '', [sex(1807, 1042), sex(1629, 945), sex(178, 97)], '0.07'),
            row('los', 'ICU 停留时间', '入科情况', '天', [continuous(1807, 6.5, 4.3),
                continuous(1629, 6.6, 4.2), continuous(178, 5.7, 4.9)], '0.20'),
            row('sofa', 'SOFA 评分', '评分', '分', [continuous(86, 8.2, 3.6, 1721),
                continuous(78, 7.8, 3.5, 1551), continuous(8, 12.1, 3.9, 170)], '1.16')
        ],
        notes: [{title:'样例数据', text:'仅供界面验证。分类变量按非缺失记录计算百分比。'}]
    };
    if (!grouped) sample.rows.push({ key: 'outcome', label: '出科结局', group: '结局', kind: 'categorical',
        overall: { n: 1807, total: 1807, missing: 0, missingRate: 0, categories: [
            { label: '出院', n: 1629, display: '1629 (90.1%)' }, { label: '死亡', n: 178, display: '178 (9.9%)' }
        ] }, byGroup: {} });
    if (url.searchParams.has('variables')) {
        const keys = url.searchParams.get('variables').split(',');
        sample.rows = sample.rows.filter(row => keys.includes(row.key));
    }
    sample.resultFingerprint = require('node:crypto').createHash('sha256').update(JSON.stringify(sample)).digest('hex');
    return sample;
}

/* ---------------- 科研图表 ---------------- */

const CHART_CATALOG = {
    items: [
        { code: 'los', label: '停留时长分布', available: true,
          note: '6 档分档 + 三类单独计数；超 90 天落末档不展开；跟随队列筛选' },
        { code: 'outcome', label: '结局构成', available: true,
          note: '按未结算单列；死亡率分母为已结算例数；跟随队列筛选' },
        { code: 'score', label: 'SOFA 子项对比', available: true,
          note: '六项均值 + 完整度分层；缺项 ≤1 不等于测得最全；跟随队列筛选' },
        { code: 'interval', label: '治疗区间泳道', available: false,
          note: '用药事实覆盖的时间窗与队列不重叠、覆盖停留占比过低；以极少数病人画全院用药区间不成立，待装载覆盖后再做' },
        { code: 'fluid', label: '72h 液体平衡分布', available: false,
          note: '入量侧缺主项：io 模块里没有静脉输液类项目，入量只剩口服、鼻饲、冲洗这类小体积记录，而出量侧是完整的；两侧口径不对等，净平衡会整体偏向负值' },
        { code: 'apache2', label: 'APACHE II 分布', available: false,
          note: '生理项多数无事实层来源，无一例构成完整的 14 项评分；各档缺失组合又不同质，凑出的总分只是「若干个已知项之和」' }
    ],
    note: '可用 3 张，暂不可用 3 张。暂不可用的每项都已写明原因——不画图不是遗漏，而是数据或实现尚不足以支撑一张可辩护的图。'
};

const CHART_LOS = {
    scope: '全院口径', total: 6623, cohortTotal: 6623, counted: 6605,
    missing: 18, nonPositive: 3, overMax: 26, maxDays: 14,
    buckets: [
        { key: '1', label: '1 天', n: 812 }, { key: '2', label: '2 天', n: 1104 },
        { key: '3', label: '3 天', n: 988 }, { key: '4', label: '4 天', n: 876 },
        { key: '5', label: '5 天', n: 702 }, { key: '6', label: '6 天', n: 588 },
        { key: '7', label: '7 天', n: 461 }, { key: '8', label: '8 天', n: 372 },
        { key: '9', label: '9 天', n: 288 }, { key: '10', label: '10 天', n: 214 },
        { key: '11', label: '11 天', n: 96 }, { key: '12', label: '12 天', n: 54 },
        { key: '13', label: '13 天', n: 24 }, { key: '14', label: '≥ 14 天', n: 26 }
    ],
    scopeEmpty: false,
    note: '超过 14 天的停留并入末桶，不展开'
};

const CHART_OUTCOME = {
    scope: '全院口径', total: 6623, cohortTotal: 6623, counted: 6560,
    missing: 63, settled: 6216, death: 814,
    rows: [
        { key: 'discharge', label: '出院', n: 5402, pct: 82.3 },
        { key: 'death', label: '死亡', n: 814, pct: 12.4 },
        { key: 'transfer_ward', label: '转科', n: 288, pct: 4.4 },
        { key: 'transfer_hosp', label: '转院', n: 56, pct: 0.9 }
    ],
    mortality: 13.09,
    scopeEmpty: false,
    note: '死亡率分母为已结算例数，不是全部停留'
};

const CHART_SCORE = {
    scope: '全院口径', total: 6623, cohortTotal: 6623, cohortScored: 6246,
    n: 4902, threshold: 1, scopeEmpty: false,
    items: [
        { key: 'resp', label: '呼吸（PaO2/FiO2）', max: 4, value: 1.42, n: 5908, missing: 0 },
        { key: 'coag', label: '凝血（血小板）', max: 4, value: 0.86, n: 6120, missing: 0 },
        { key: 'liver', label: '肝（胆红素）', max: 4, value: 0.61, n: 6011, missing: 0 },
        { key: 'cardio', label: '循环（血压/升压药）', max: 4, value: 1.78, n: 5844, missing: 0 },
        { key: 'cns', label: '神经（GCS）', max: 4, value: 1.06, n: 4312, missing: 0 },
        { key: 'renal', label: '肾（肌酐/尿量）', max: 4, value: 1.19, n: 6188, missing: 0 }
    ],
    layers: [
        { missing: 0, n: 4902, codes: null, label: '六项齐全', usable: true },
        { missing: 1, n: 1344, codes: 'cns', label: '缺 1 项（cns）', usable: true },
        { missing: 2, n: 512, codes: 'cns,coag', label: '缺 2 项（cns,coag）', usable: false }
    ],
    note: '六项齐全或仅缺 1 项的停留才计入均值'
};

const CHART_EXPORT_OPTIONS = {
    options: [
        { format: 'PNG', label: 'PNG 图片（300 dpi）' },
        { format: 'SVG', label: 'SVG 矢量图' },
        { format: 'CSV', label: 'CSV 数据' }
    ]
};

/* ---------------- 自助绘图 ---------------- */

const VISUALIZE_GROUPS = {
    groups: [
        { module: 'lab', label: '检验', items: [
            { code: '502227', label: '血小板计数', unit: '10^9/L' },
            { code: '502229', label: '肌酐', unit: 'μmol/L' }
        ] },
        { module: 'observe', label: '观察项', items: [
            { code: 'oi_tiwen', label: '体温', unit: '℃' },
            { code: 'oi_xinlv', label: '心率', unit: '次/分' }
        ] }
    ],
    candidatePairs: [
        { x: 'oi_tiwen', y: 'oi_xinlv', label: '体温 × 心率' },
        { x: '502229', y: '502227', label: '肌酐 × 血小板' }
    ]
};

const VISUALIZE_RESULT = {
    total: 523, filtered: 498, sampled: 498, excluded: 25,
    xLabel: '体温（℃）', yLabel: '心率（次/分）', unit: '次/分',
    typeHint: 'scatter',
    note: '抽样 498 点，按 1:1 绘制',
    points: (function () {
        var out = [];
        for (var i = 0; i < 420; i++) {
            var x = 35.2 + (i % 37) * 0.11 + (i % 7) * 0.03;
            var y = 62 + (i % 53) * 1.8 + (i % 11) * 2.2;
            out.push({ x: Number(x.toFixed(1)), y: Math.round(y) });
        }
        return out;
    })()
};

/* ---------------- 研究包 ---------------- */

const PACKS = {
    rows: [
        { packId: 'PK-20261205-01', projectCode: 'PRJ-2026-001',
          datasetCode: 'DS-AKI-003', datasetName: '脓毒症 AKI 研究宽表 v3',
          snapshotBatch: '20261205', status: 'DONE', rowCount: 1807,
          fileSize: 44879053, fileSizeNote: '42.8 MB', createTime: '2026-12-05 22:40:00',
          downloadable: true, missingFiles: [], workerAlive: true, heartbeatTime: '2026-12-05 22:41:00' },
        { packId: 'PK-20261206-01', projectCode: 'PRJ-2026-004',
          datasetCode: 'DS-ARDS-001', datasetName: 'ARDS 俯卧位队列',
          snapshotBatch: '20261206', status: 'RUNNING', rowCount: 623,
          fileSize: null, fileSizeNote: null, createTime: '2026-12-06 01:10:00',
          downloadable: false, missingFiles: ['table1.xlsx'], workerAlive: true,
          heartbeatTime: '2026-12-06 01:12:00' },
        { packId: 'PK-20261204-02', projectCode: 'PRJ-2026-007',
          datasetCode: 'DS-WEAK-002', datasetName: 'ICU 获得性衰弱随访表',
          snapshotBatch: '20261204', status: 'FAILED', rowCount: 0,
          fileSize: null, fileSizeNote: null, createTime: '2026-12-04 15:30:00',
          downloadable: false, missingFiles: [], workerAlive: false,
          lastError: '表1 生成失败：分组变量分组数超过 6，无法排版', heartbeatTime: null }
    ],
    total: 3, degraded: false,
    options: { projects: [
        { projectCode: 'PRJ-2026-001', projectName: '脓毒症相关急性肾损伤的早期液体复苏策略' },
        { projectCode: 'PRJ-2026-004', projectName: 'ARDS 俯卧位通气时长与 28 天病死率' }
    ] }
};

const PACK_PRECHECK = {
    ok: false,
    blocks: ['样例队列的评分完整性未达到本次研究要求。'],
    softGaps: ['样例图表仍处于草稿状态。'],
    items: [
        { key: 'dataset', label: '数据集已就绪', status: 'PASS', detail: 'DS-AKI-003 已构建，1,807 行' },
        { key: 'table1', label: 'Table 1 已生成', status: 'PASS', detail: '与数据集同批次 20261205' },
        { key: 'figure', label: '图表已导出', status: 'WARN', detail: '生存曲线图仍为草稿版本，导出会带 draft 水印' },
        { key: 'missing', label: '缺失字段标注', status: 'PASS', detail: '17 个变量已标注缺失率' },
        { key: 'ethic', label: '伦理批件已登记', status: 'PASS', detail: '2026-KY-014' },
        { key: 'sofa', label: 'SOFA 完整性 ≥ 80%', status: 'BLOCK', detail: '当前 4.8%，缺凝血/肝/循环/肾四项' }
    ],
    verdicts: [
        { status: 'PASS', count: 4 }, { status: 'WARN', count: 1 }, { status: 'BLOCK', count: 1 }
    ],
    canBuild: false,
    denominators: { rows: 1807, cols: 146 }
};

const PACK_TASKS = {
    // workerAlive / staleSeconds 是「生成服务在不在」的判据，
    // 缺了它前端只能落到「未启动」分支，整页按钮都会灰掉。
    workerAlive: true, staleSeconds: 90,
    tasks: [
        { taskId: 'T-001', packId: 'PK-20261205-01', status: 'DONE', active: false,
          startTime: '2026-12-05 22:30:00', costSeconds: 602,
          detail: '7 个文件已打包', lastError: null },
        { taskId: 'T-002', packId: 'PK-20261206-01', status: 'building', active: true,
          datasetCode: 'DS-ARDS-001', done: 3, total: 7,
          startTime: '2026-12-06 01:10:00', costSeconds: null,
          detail: '正在生成 table1.xlsx', lastError: null },
        { taskId: 'T-003', packId: 'PK-20261204-02', status: 'FAILED', active: false,
          startTime: '2026-12-04 15:30:00', costSeconds: 38,
          detail: null, lastError: '表1 生成失败：分组数超过 6' }
    ],
    rows: []
};

const PACK_AUDITS = {
    rows: [
        { packId: 'PK-20261205-01', action: 'BUILD', actor: '张明',
          createTime: '2026-12-05 22:30:00', detail: '发起出包' },
        { packId: 'PK-20261205-01', action: 'DOWNLOAD', actor: '李静',
          createTime: '2026-12-06 08:12:00', detail: '下载 zip' }
    ]
};

/* ---------------- ETL ---------------- */

const ETL_GRAPH = {
    nodes: [
        { taskCode: 'etl_stg_lab', predecessors: [] },
        { taskCode: 'etl_stg_observe', predecessors: [] },
        { taskCode: 'etl_fact_lab', predecessors: ['etl_stg_lab'] },
        { taskCode: 'etl_fact_observe', predecessors: ['etl_stg_observe'] },
        { taskCode: 'etl_derived_sofa', predecessors: ['etl_fact_lab', 'etl_fact_observe'] },
        { taskCode: 'etl_derived_apache2', predecessors: ['etl_fact_lab', 'etl_fact_observe'] },
        { taskCode: 'etl_stg_dim_item', predecessors: [] },
        { taskCode: 'etl_dim_item', predecessors: ['etl_stg_dim_item'] }
    ],
    edges: [],
    degraded: false
};

const ETL_TASKS = {
    rows: [
        { id: 101, taskCode: 'etl_stg_lab', loadBatch: '20261206', runStatus: 'success',
          attemptCount: 1, costSeconds: 412, startTime: '2026-12-06 03:00:12', lastError: null },
        { id: 102, taskCode: 'etl_fact_lab', loadBatch: '20261206', runStatus: 'failed',
          attemptCount: 2, costSeconds: 1204, startTime: '2026-12-06 03:08:40',
          lastError: '源端连接超时：Socket fail to connect to host 192.0.2.10:23306' },
        { id: 103, taskCode: 'etl_derived_sofa', loadBatch: '20261206', runStatus: 'skipped',
          attemptCount: 0, costSeconds: null, startTime: null,
          lastError: '前置 etl_fact_lab 失败，本批跳过' },
        { id: 104, taskCode: 'etl_stg_observe', loadBatch: '20261206', runStatus: 'success',
          attemptCount: 1, costSeconds: 388, startTime: '2026-12-06 03:00:14', lastError: null },
        { id: 105, taskCode: 'etl_fact_observe', loadBatch: '20261206', runStatus: 'running',
          attemptCount: 1, costSeconds: null, startTime: '2026-12-06 03:22:04', lastError: null },
        { id: 106, taskCode: 'etl_dim_item', loadBatch: '20261206', runStatus: 'paused',
          attemptCount: 0, costSeconds: null, startTime: null, lastError: null }
    ],
    byStatus: { success: 2, failed: 1, skipped: 1, running: 1, paused: 1 },
    total: 6, loadBatch: '20261206', degraded: false,
    schedulerAlive: true, manualRunning: false,
    note: null
};

const ETL_CONTROL = {
    rows: [
        { taskCode: 'etl_stg_lab', enabled: '1', paused: '0', batchStrategy: 'DAILY', remark: '源库只读账号' },
        { taskCode: 'etl_fact_lab', enabled: '1', paused: '0', batchStrategy: 'DAILY', remark: null },
        { taskCode: 'etl_dim_item', enabled: '1', paused: '1', batchStrategy: 'DAILY',
          pauseTime: '2026-12-05 09:40:00', pauseBy: '王海涛', remark: '字典同步源端维护' },
        { taskCode: 'etl_derived_sofa', enabled: '1', paused: '0', batchStrategy: 'DAILY', remark: null },
        { taskCode: 'etl_derived_apache2', enabled: '0', paused: '0', batchStrategy: 'DAILY',
          remark: '四项体征覆盖率不足，暂缓' }
    ],
    degraded: false
};

/* ---------------- 血缘 ---------------- */

const LINEAGE = {
    layers: [
        { id: 'source', label: '源系统' },
        { id: 'stg', label: 'STG 层' },
        { id: 'core', label: '核心层' },
        { id: 'derived', label: '派生层' },
        { id: 'view', label: '研究视图' }
    ],
    nodes: [
        { id: 'his.pat', layer: 'source', label: 'HIS.PAT_VISIT', sub: '住院就诊表',
          detail: { channel: 'HIS 视图', cursor: 'visit_id', chunkSize: '5000' } },
        { id: 'lis.result', layer: 'source', label: 'LIS.RESULT', sub: '检验结果',
          detail: { channel: 'LIS 视图', cursor: 'result_id', chunkSize: '10000' } },
        { id: 'stg_lab', layer: 'stg', label: 'etl_stg_lab', sub: '检验暂存',
          detail: { channel: 'ETL', cursor: 'id' } },
        { id: 'stg_visit', layer: 'stg', label: 'etl_stg_visit', sub: '就诊暂存',
          detail: { channel: 'ETL' } },
        { id: 'fact_lab', layer: 'core', label: 'fact_lab', sub: '检验事实',
          detail: { tables: 'fact_lab', scope: '全量' } },
        { id: 'dim_stay', layer: 'core', label: 'dim_stay', sub: '停留维表',
          detail: { tables: 'dim_stay' } },
        { id: 'dim_item', layer: 'core', label: 'dim_item', sub: '项目字典',
          detail: { tables: 'dim_item', shards: 1 } },
        { id: 'apache2', layer: 'derived', label: 'derived_apache2', sub: 'APACHE II 派生',
          detail: { tables: 'derived_apache2' } },
        { id: 'sofa', layer: 'derived', label: 'derived_sofa', sub: 'SOFA 派生',
          detail: { tables: 'derived_sofa' } },
        { id: 'v_cohort', layer: 'view', label: 'v_research_cohort', sub: '研究队列表',
          detail: { tables: 'v_research_cohort' } }
    ],
    edges: [
        { from: 'his.pat', to: 'stg_visit', kind: 'extract',
          note: '按 visit_id 游标增量抽取',
          columns: [{ target: 'patient_id', source: 'PAT_VISIT.PAT_ID' },
                    { target: 'in_depart', source: 'PAT_VISIT.IN_TIME' }] },
        { from: 'lis.result', to: 'stg_lab', kind: 'extract',
          note: '按 result_id 游标增量抽取',
          columns: [{ target: 'item_code', source: 'RESULT.ITEM_CODE' }] },
        { from: 'stg_visit', to: 'dim_stay', kind: 'load', note: '覆盖写入，按批号删除' },
        { from: 'stg_lab', to: 'fact_lab', kind: 'load', note: '覆盖写入，按批号删除' },
        { from: 'fact_lab', to: 'sofa', kind: 'derive', note: '六项取最小分相加' },
        { from: 'fact_lab', to: 'apache2', kind: 'derive', note: '四项体征 + 年龄分' },
        { from: 'dim_stay', to: 'v_cohort', kind: 'grain', note: '按 stay_id 去重' },
        { from: 'sofa', to: 'v_cohort', kind: 'grain', note: '左连派生' },
        { from: 'dim_item', to: 'fact_lab', kind: 'dict', note: '项目编码映射' }
    ]
};

/* ---------------- 用户与权限 ---------------- */

const USERS = {
    rows: [
        { username: 'zhangming', displayName: '张明', role: 'PI', roleLabel: '首席研究员',
          enabled: true, createTime: '2025-01-08 09:00:00', lastLoginTime: '2026-12-06 08:14:00' },
        { username: 'lijing', displayName: '李静', role: 'RA', roleLabel: '研究助理',
          enabled: true, createTime: '2025-03-12 14:20:00', lastLoginTime: '2026-12-05 17:40:00' },
        { username: 'wanghaitao', displayName: '王海涛', role: 'ANALYST', roleLabel: '数据分析师',
          enabled: true, createTime: '2025-06-20 10:00:00', lastLoginTime: '2026-12-04 11:02:00' },
        { username: 'chenxi', displayName: '陈曦', role: 'VIEWER', roleLabel: '只读',
          enabled: false, createTime: '2025-09-01 08:30:00', lastLoginTime: '2026-10-30 16:20:00' }
    ],
    total: 4, degraded: false
};

const PERMISSIONS = {
    rows: [
        { granteeType: 'USER', grantee: 'lijing', targetType: 'DATASET',
          targetCode: 'DS-AKI-003', accessLevel: 'READ', grantedBy: 'zhangming',
          grantedTime: '2026-12-05 11:20:00' },
        { granteeType: 'ROLE', grantee: 'ANALYST', targetType: 'DATASET',
          targetCode: 'DS-ARDS-001', accessLevel: 'READ', grantedBy: 'zhangming',
          grantedTime: '2026-11-28 09:00:00' }
    ],
    total: 2, degraded: false
};

const AUDIT_LOGS = {
    rows: [
        { id: 9001, actor: 'zhangming', actorRole: 'PI', action: 'LOGIN',
          targetType: 'SESSION', targetCode: '127.0.0.1', result: 'SUCCESS',
          createTime: '2026-12-06 08:14:00', clientIp: '192.0.2.88', detail: null },
        { id: 9002, actor: 'lijing', actorRole: 'RA', action: 'PACK_DOWNLOAD',
          targetType: 'PACK', targetCode: 'PK-20261205-01', result: 'SUCCESS',
          createTime: '2026-12-06 08:12:00', clientIp: '192.0.2.91', detail: null },
        { id: 9003, actor: 'chenxi', actorRole: 'VIEWER', action: 'DATASET_READ',
          targetType: 'DATASET', targetCode: 'DS-AKI-003', result: 'DENIED',
          createTime: '2026-12-05 16:44:00', clientIp: '192.0.2.77',
          detail: '无授权记录' }
    ],
    total: 3, page: 1, pages: 1, size: 20,
    actions: [
        { key: 'LOGIN', label: '登录' },
        { key: 'PACK_DOWNLOAD', label: '下载研究包' },
        { key: 'DATASET_READ', label: '读取数据集' }
    ],
    degraded: false
};

const AUDIT_STATS = {
    byDay: [
        { key: '11-30', count: 142 }, { key: '12-01', count: 188 },
        { key: '12-02', count: 164 }, { key: '12-03', count: 210 },
        { key: '12-04', count: 246 }, { key: '12-05', count: 198 },
        { key: '12-06', count: 96 }
    ],
    byAction: [
        { key: 'LOGIN', count: 622 },
        { key: 'DATASET_READ', count: 388 },
        { key: 'PACK_DOWNLOAD', count: 96 },
        { key: 'ADMIN_GRANT', count: 24 }
    ],
    byResult: [{ key: 'SUCCESS', count: 1088 }, { key: 'DENIED', count: 42 }],
    degraded: false
};

/* ---------------- 系统设置 ---------------- */

const RUNTIME = {
    // 前五个字段就是 PlaceholderData.runtime() 的全部返回：mode / dialect /
    // uptimeSeconds / activeSessions / placeholder。少一个 mode，e2e-dom 的
    // 「运行态含 mode」会失败；多出来的下面这些是设置页自己渲染要用的补充信息。
    placeholder: false,
    mode: 'COLOCATED',
    uptimeSeconds: 984312,
    activeSessions: 4,
    dbRole: '科研库（可写）',
    dbType: 'MySQL 8.0.34',
    dbLabel: 'zing_ccr_db_prod',
    dbName: 'zing_ccr_db_prod',
    dialect: 'MySQL',
    schemaName: 'zing_ccr_db_prod',
    driverClass: 'com.mysql.cj.jdbc.Driver',
    jdbcUrl: 'jdbc:mysql://192.0.2.10:23306/zing_ccr_db_prod',
    username: 'ccr_app',
    passwordMask: '••••••••',
    host: '192.0.2.10', port: 23306,
    poolMin: 2, poolMax: 16, connTimeoutMs: 8000,
    extraParams: 'useUnicode=true&characterEncoding=utf8',
    roles: ['ADMIN', 'PI', 'RA', 'ANALYST', 'VIEWER'],
    catalog: [], checks: []
};

const DATASOURCES = {
    rows: [
        { dsCode: 'RESEARCH', dsName: '科研库', dsType: 'MySQL', roleLabel: '可写',
          host: '192.0.2.10', port: 23306, dbName: 'zing_ccr_db_prod',
          username: 'ccr_app', enabled: true, isDefault: true,
          lastCheckResult: 'OK', lastCheckTime: '2026-12-06 08:00:00', remark: '主库' },
        { dsCode: 'SOURCE_HIS', dsName: 'HIS 源库', dsType: 'DM8', roleLabel: '只读',
          host: '192.0.2.11', port: 5236, dbName: 'HISDB',
          username: 'his_ro', enabled: true, isDefault: false,
          lastCheckResult: 'FAIL', lastCheckTime: '2026-12-06 07:58:00',
          remark: '源端连接超时，需运维放通 5236' }
    ],
    total: 2, degraded: false
};

const HOME_PREFS = {
    defaultPage: 'dashboard',
    defaultPages: [
        { key: 'dashboard', label: '首页' },
        { key: 'projects', label: '科研课题' },
        { key: 'cohort', label: '队列检索' }
    ],
    hiddenCards: [],
    cardKeys: [
        { key: 'MY_PROJECTS', label: '我的在研课题' },
        { key: 'KPI', label: '全院指标' },
        { key: 'ANNOUNCE', label: '公告' },
        { key: 'PROMO', label: '热点与重点课题' },
        { key: 'RECOMMEND', label: '推荐课题' }
    ],
    pinnedProjects: ['PRJ-2026-001'],
    focusTopics: ['T01'],
    mode: 'EDIT'
};

/* ---------------- 首页其余 ---------------- */

const HOME_BANNER = {
    rows: [
        { id: 1, title: '2026 年度课题中期检查将于 12 月 20 日截止',
          body: '尚未提交中期材料的课题请在截止日前完成，逾期将暂停数据出包权限。',
          level: 'WARN' }
    ]
};

const HOME_CONTENT = {
    announces: [
        { title: '科研库 12 月批次装载计划', body: '12 月 10 日、20 日各一次全量装载，期间 ETL 通道会短暂暂停。',
          effectStart: '2026-12-01 00:00:00', linkUrl: null, refCode: null },
        { title: '伦理批件模板已更新至 v3', body: '', effectStart: '2026-11-28 00:00:00',
          linkUrl: null, refCode: null }
    ],
    hots: [
        { title: '脓毒症液体复苏', body: '近 30 天新增 42 篇', effectStart: '2026-12-01 00:00:00',
          refCode: 'T01' }
    ],
    keyProjects: [
        { title: '脓毒症 AKI 早期液体复苏策略', body: '院级重点课题，队列 1,807 例',
          effectStart: '2026-10-11 00:00:00', refCode: 'PRJ-2026-001' }
    ]
};

const HOME_RECOMMENDATIONS = {
    rows: [
        { projectCode: 'PRJ-2026-004', projectName: 'ARDS 俯卧位通气时长与 28 天病死率',
          reason: '同主题', reasonDetail: '你在看「呼吸衰竭与机械通气」主题，这个课题用同一批观察项' },
        { projectCode: 'PRJ-2026-007', projectName: 'ICU 获得性衰弱与早期活动剂量反应关系',
          reason: '可复用变量', reasonDetail: '与你已确认的队列有 62 个共同变量' }
    ]
};

const HOME_SEARCHES = {
    rows: [
        { searchCode: 'S-1', searchName: '液体复苏', searchType: 'projects', paramsJson: '{"q":"液体复苏"}' },
        { searchCode: 'S-2', searchName: '俯卧位', searchType: 'projects', paramsJson: '{"q":"俯卧位"}' }
    ]
};

const DASH_KPIS = {
    items: [
        { label: 'ICU 停留', value: '6,623', unit: '条', note: '全量事实层' },
        { label: '去重患者', value: '5,981', unit: '例', note: '按 patient_id' },
        { label: '事实记录', value: '1,204,8821', unit: '条', note: '六张事实表合计' },
        { label: '在研课题', value: '3', unit: '个', note: '含 1 个置顶' }
    ]
};

const DASH_TREND = {
    months: 7,
    labels: ['2026-06', '2026-07', '2026-08', '2026-09', '2026-10', '2026-11', '2026-12'],
    values: [522, 548, 601, 588, 632, 674, 288]
};

/* ---------------- 数据质量 ---------------- */

const QUALITY = {
    derivedBatch: '20261128',
    rules: [
        { name: '评分解析成功率', passed: 573533, failed: 2349,
          definition: '成功=coded/numeric/text/coded_partial；失败=empty(空值)、out_of_range(数值越界)' },
        { name: 'SOFA 完整性', passed: 247, failed: 4876,
          definition: '六项齐全为通过；缺项数按 stay_id 去重统计（派生表可能存多个批次）' },
        { name: 'PaO2/FiO2 配对率', passed: 0, failed: 0,
          definition: '同一停留同一时点上两项同时存在，否则算不出氧合指数' },
        { name: '停留与住院关联', passed: 6623, failed: 0,
          definition: '每次停留须匹配同一患者的有效住院记录，多次入 ICU 分别核对。' },
        { name: '检验数值解析率', passed: 8142033, failed: 128440,
          definition: 'item_value 非空表示能做数值计算；空的仍然保留 raw_value 原文' },
        { name: '出入量方向完整', passed: 1842, failed: 14,
          definition: 'io_type=i 进入量、o 进出量；其它取值（描述项）不产事实' },
        { name: 'APACHE II 体征完整度', passed: 4902, failed: 221,
          definition: '四项体征（体温/平均动脉压/心率/呼吸）全部取到为通过' }
    ]
};

const QUALITY_SOURCES = [
    ['observe', '观测', 'observation'], ['lab', '检验', 'lab'], ['abs', '血气', 'bloodgas'],
    ['drug', '用药', 'medication'], ['diagnosis', '诊断', 'diagnosis'], ['score', '评分', 'score']
].map(([module, label, fact]) => ({
    module, label, load: 'etl_fact_' + fact,
    extracts: module === 'drug' ? ['execution', 'detail'] : [module]
}));
const QUALITY_PIPELINE = {
    sources: QUALITY_SOURCES, core: 'etl_core_dims', lastSuccess: {},
    batches: ['20261129', '20261128'].map(batch => ({ batch, tasks: {} }))
};
for (const { batch, tasks } of QUALITY_PIPELINE.batches) {
    const latest = batch === '20261129';
    const stamp = (latest ? '2026-11-29' : '2026-11-28') + ' 01:12:45';
    const task = (label, status, detail, counts) => ({ label, status, ended: stamp, detail, counts });
    tasks.etl_core_dims = latest ? task('核心维表', 'blocked', '等待前置任务 · 观测抽取') : task('核心维表', 'success');
    for (const source of QUALITY_SOURCES) {
        for (const code of source.extracts) {
            tasks[code] = latest && code === 'observe' ? task('观测抽取', 'imbalance', '未解释差额 8 行', '源有效 4500 · 入仓 4492 · 过滤 0 · 隔离 0')
                : task(source.label + '抽取', 'success');
        }
        tasks[source.load] = latest ? task(source.label + '装载', 'blocked', '等待前置任务 · 核心维表')
            : task(source.label + '装载', 'success');
        if (!latest) QUALITY_PIPELINE.lastSuccess[source.load] = stamp;
    }
}

/* ---------------- 路由 ---------------- */

function handle(u, res) {
    const p = u.pathname;

    if (p === '/api/auth/status') return json(res, SESSION);
    if (p === '/api/auth/logout') return json(res, { ok: true });

    if (p === '/api/home/projects') return json(res, HOME_PROJECTS);
    if (p === '/api/home/prefs') return json(res, HOME_PREFS);
    if (p === '/api/home/banner') return json(res, HOME_BANNER);
    if (p === '/api/home/content') return json(res, HOME_CONTENT);
    if (p === '/api/home/content/all') return json(res, HOME_CONTENT);
    if (p === '/api/home/recommendations') return json(res, HOME_RECOMMENDATIONS);
    if (p === '/api/home/searches') return json(res, HOME_SEARCHES);
    if (p === '/api/dashboard/kpis') return json(res, DASH_KPIS);
    if (p === '/api/dashboard/trend') return json(res, DASH_TREND);

    if (p === '/api/projects') return json(res, PROJECTS);
    const steps = p.match(/^\/api\/projects\/([^/]+)\/steps$/);
    if (steps) {
        const row = PROJECTS.rows.find(r => r.projectCode === decodeURIComponent(steps[1]));
        if (!row) return json(res, { error: '课题不存在' });
        const rows = row.stepKeys.map(stepKey => ({
            stepKey, doneAt: row.createTime.replace(' ', 'T'),
            evidence: stepKey === 'pico' ? JSON.stringify({
                outcome: row.description || row.projectName, level: 'E2', avoid: '仅描述本院研究队列'
            }) : ''
        }));
        return json(res, { projectCode: row.projectCode, rows, stepKeys: row.stepKeys, topics: [] });
    }
    if (/^\/api\/projects\/[^/]+$/.test(p)) {
        const code = decodeURIComponent(p.split('/').pop());
        const row = PROJECTS.rows.find(r => r.projectCode === code) || PROJECTS.rows[0];
        return json(res, Object.assign({ ok: true, project: row }, row));
    }
    if (p === '/api/topics') return json(res, TOPICS);
    if (/^\/api\/topics\/[^/]+$/.test(p)) {
        return json(res, { ok: true, topic: TOPICS.topics[0], projects: PROJECTS.rows.slice(0, 2) });
    }
    if (p.startsWith('/api/topic-achievements/')) return json(res, TOPIC_ACHIEVEMENTS);
    if (p === '/api/topic-tags' || p.startsWith('/api/topic-tags/')) return json(res, { rows: [] });

    if (p === '/api/literature') return json(res, LITERATURE);
    if (p === '/api/literature/stats') return json(res, LITERATURE_STATS);
    if (p === '/api/literature/import') return json(res, { ok: true, inserted: 0, skipped: 0, failed: 0, errors: [] });

    if (p === '/api/variables') return json(res, VARIABLES);
    if (p === '/api/variables/defs' || p.startsWith('/api/variables/defs/')) return json(res, { rows: [], defs: [] });
    if (/^\/api\/variables\/(observe|lab|drug)\/stats$/.test(p)) {
        const module = p.split('/')[3];
        const project = u.searchParams.get('projectCode');
        const baseCount = project ? 1807 : 6623;
        const items = VAR_STATS[module].items.map(item => {
            const covered = project ? Math.round(item.covered * baseCount / 6623) : item.covered;
            return { ...item, covered, factRows: covered * 2, missingRate: Math.round((1 - covered / baseCount) * 1000) / 10 };
        });
        return json(res, {
            items, baseCount, baseLabel: module === 'lab' ? '次住院' : '条停留',
            scopeSource: project ? 'project' : 'global', scope: project ? '样例课题' : '全库',
            snapshotBatch: project ? 'DEMO-01' : null
        });
    }
    if (/^\/api\/variables\/[^/]+\/stats$/.test(p)) return json(res, VAR_STATS.lab);
    if (p.startsWith('/api/variables/')) return json(res, { rows: [], items: [] });

    if (p === '/api/cohort/source-coverage') return json(res, { rows: [
        { module: 'lab', covered: 3254, total: 5900, unit: '次住院' },
        { module: 'drug', covered: 910, total: 6623, unit: '次停留' },
        { module: 'abs', covered: 0, total: 6623, unit: '次停留' }
    ] });
    if (p === '/api/cohort') return json(res, COHORT);
    if (p === '/api/cohort/funnel') return json(res, COHORT_FUNNEL);

    if (p === '/api/notify/messages') return json(res, NOTIFY_MESSAGES);
    if (p === '/api/notify/messages/read-all') return json(res, { ok: true, updated: 2 });
    if (p === '/api/notify/prefs') return json(res, NOTIFY_PREFS);
    if (p === '/api/notify/rules' || p.startsWith('/api/notify/rules/')) return json(res, NOTIFY_RULES);
    if (p === '/api/notify/channels' || p.startsWith('/api/notify/channels/')) return json(res, NOTIFY_CHANNELS);
    if (p.startsWith('/api/notify/deliveries')) return json(res, { rows: [], total: 0 });
    if (p.startsWith('/api/notify/')) return json(res, { ok: true, rows: [] });

    if (p === '/api/datasets') return json(res, DATASETS);
    if (p === '/api/datasets/build') return json(res, { ok: true, datasetCode: 'DS-NEW-001' });
    if (p === '/api/datasets/DS-DEMO-01/baseline') {
        const sample = baselineSample(new URL('?groupBy=outcome&variables=age,sofa', u));
        return json(res, { ...sample, ...DATASETS.datasets.rows[0], batchSource: 'frozen',
            frozenAt: DATASETS.datasets.rows[0].lastBuildTime });
    }
    if (p.startsWith('/api/datasets/')) return json(res, { ok: true, columns: [], rows: [] });

    if (p === '/api/stats/table1') return json(res, baselineSample(u));
    if (p === '/api/stats/table1/variables') {
        const groups = new Map();
        for (const row of baselineSample(u).rows) {
            if (!groups.has(row.group)) groups.set(row.group, []);
            groups.get(row.group).push({ key: row.key, label: row.label, unit: row.unit,
                kind: row.key === 'outcome' ? 'categorical' : 'continuous' });
        }
        return json(res, { groups: Array.from(groups, ([group, variables]) => ({ group, variables })) });
    }
    if (p === '/api/stats/table1/groups') return json(res, { options: BASELINE_OPTIONS });

    if (p === '/api/charts/catalog') return json(res, CHART_CATALOG);
    if (p === '/api/charts/los') return json(res, CHART_LOS);
    if (p === '/api/charts/outcome') return json(res, CHART_OUTCOME);
    if (p === '/api/charts/score') return json(res, CHART_SCORE);
    if (p === '/api/charts/export-options') return json(res, CHART_EXPORT_OPTIONS);
    if (p.startsWith('/api/charts/')) return json(res, { rows: [], buckets: [] });

    if (p === '/api/visualize') return json(res, VISUALIZE_RESULT);
    if (p === '/api/visualize/aggregate') return json(res, VISUALIZE_RESULT);
    if (p === '/api/visualize/pairs') return json(res, VISUALIZE_GROUPS);

    if (p === '/api/packs') return json(res, PACKS);
    if (p === '/api/packs/precheck') return json(res, PACK_PRECHECK);
    if (p === '/api/packs/verdicts') return json(res, { verdicts: PACK_PRECHECK.verdicts });
    if (p === '/api/packs/tasks') return json(res, PACK_TASKS);
    if (p.startsWith('/api/packs/tasks/')) {
        const task = PACK_TASKS.tasks.find(t => t.taskId === p.split('/')[4]);
        if (!task) return json(res, { message: '未找到样例任务' }, 404);
        return json(res, { ...task, workerAlive: true, status: task.status === 'DONE' ? 'ready' : task.status.toLowerCase() });
    }
    if (p === '/api/packs/audits') return json(res, PACK_AUDITS);

    if (p === '/api/etl/graph') return json(res, ETL_GRAPH);
    if (p === '/api/etl/tasks' || p.startsWith('/api/etl/tasks/')) return json(res, ETL_TASKS);
    if (p === '/api/etl/control') return json(res, ETL_CONTROL);
    if (p === '/api/etl/run' || p === '/api/etl/pause' || p === '/api/etl/resume') {
        return json(res, { ok: true });
    }

    if (p === '/api/lineage') return json(res, LINEAGE);

    if (p === '/api/quality/history-gaps') {
        const module = u.searchParams.get('module');
        const recent = u.searchParams.get('position') === 'recent';
        const sample = {
            groups: module === 'lab' ? 3 : 1, batch: recent ? '20261129' : '20261128',
            sampled: module === 'lab' ? 1500 : 500, late: 0, undated: 0, repeated: 0, conflicts: 0,
            pending: 0, gaps: 0, affected: 0, matched: 0, excluded: 0
        };
        if (recent) Object.assign(sample, {pending: 219, unlinked: sample.sampled - 225, excluded: 6});
        else {
            sample.ended = '2026-11-28 01:12:45';
            if (module === 'lab') Object.assign(sample, {matched: 495, gaps: 101, affected: 23, late: 88,
                undated: 3, repeated: 12, conflicts: 4, unlinked: 879, excluded: 9});
            if (module === 'observe') Object.assign(sample, {matched: 460, gaps: 7, affected: 3, late: 2, unlinked: 33});
            if (module === 'drug') Object.assign(sample, {matched: 300, conflicts: 3, repeated: 21,
                gaps: 65, affected: 12, late: 59, unlinked: 111});
        }
        return json(res, sample);
    }
    if (p === '/api/quality/lab-review') return json(res, {
        batch: '20261128', groups: 3, limit: 500, sampled: 1500, candidates: 612,
        matched: 495, lateUnmatched: 88, ended: '2026-11-28 01:12:45'
    });
    if (p === '/api/quality/pipeline') return json(res, QUALITY_PIPELINE);
    if (p === '/api/quality/coverage') return json(res, { rows: [
        { module: 'observe', covered: 5961, total: 6623, unit: '次停留' },
        { module: 'lab', covered: 3254, total: 5900, unit: '次住院' },
        { module: 'abs', covered: 0, total: 6623, unit: '次停留' },
        { module: 'drug', covered: 910, total: 6623, unit: '次停留' },
        { module: 'diagnosis', covered: 5138, total: 5900, unit: '次住院' },
        { module: 'score', note: '查询失败，覆盖未知' }
    ] });
    if (p === '/api/quality') return json(res, QUALITY);

    if (p === '/api/users' || p.startsWith('/api/users/')) return json(res, USERS);
    if (p === '/api/permissions') return json(res, PERMISSIONS);
    if (p === '/api/audit-logs') return json(res, AUDIT_LOGS);
    if (p === '/api/audit-logs/stats') return json(res, AUDIT_STATS);

    if (p === '/api/settings/runtime') return json(res, RUNTIME);
    if (p === '/api/settings/datasources' || p.startsWith('/api/settings/datasources/')) {
        return json(res, DATASOURCES);
    }

    // 未登记的 /api 一律回一个空对象：宁可让某一块空着，也不要 404
    // 让页面把它当成"接口挂了"而弹出错误条，掩盖真正的布局问题。
    if (p.startsWith('/api/')) return json(res, { rows: [], total: 0, ok: true });
    return null;
}

const server = http.createServer((req, res) => {
    const u = new URL(req.url, 'http://127.0.0.1');
    const p = u.pathname;

    if (p.startsWith('/api/')) {
        const handled = handle(u, res);
        if (handled !== null) { return; }
    }

    // 页面路由：/app/xxx → /app/xxx.html
    let f = path.join(ROOT, p);
    if (p === '/') f = path.join(ROOT, 'login.html');
    if (!path.extname(f)) f += '.html';

    if (!f.startsWith(ROOT)) { res.writeHead(403); return res.end('no'); }
    fs.readFile(f, (err, buf) => {
        if (err) { res.writeHead(404); return res.end('not found: ' + p); }
        res.writeHead(200, { 'Content-Type': MIME[path.extname(f)] || 'application/octet-stream' });
        res.end(buf);
    });
});

server.listen(PORT, '127.0.0.1', () => {
    console.log('全站样例数据服务：http://127.0.0.1:' + PORT + '/');
    console.log('  页面：/app/dashboard.html …（静态直出，扩展名可省）');
    console.log('  接口：所有 /api/* 返回写死样例，无数据库依赖');
});

// 端口被占时必须说清楚，否则表现为「改了代码但行为没变」——旧进程仍在应答，
// 新进程还没起来就退出，读者会以为改错了地方。Windows 下结束旧进程用
// taskkill //PID <pid> //F，pid 从 netstat -ano | grep :<port> 取。
server.on('error', e => {
    if (e.code !== 'EADDRINUSE') { throw e; }
    console.error('端口 ' + PORT + ' 已被占用，本进程未启动。');
    console.error('  很可能是上一次的样例服务还在跑，请求仍由旧代码应答。');
    console.error('  查占用：netstat -ano | grep :' + PORT);
    console.error('  再结束：taskkill //PID <pid> //F');
    console.error('  或换端口：MOCK_PORT=4601 node tools/ui-mock/serve-all.js');
    process.exit(1);
});
