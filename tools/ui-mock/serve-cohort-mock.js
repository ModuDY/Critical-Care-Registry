/**
 * 纯本地静态验证服务器：只为「看一眼新加的观察项 / 检验筛选区长什么样」。
 *
 * 不连数据库、不连后端。所有 /api/* 都返回写死的样例 JSON，
 * 静态文件从 src/main/resources/static 直出。
 *
 * 【必须在报告里写明这一点的原因】用它截出来的图只能证明「界面结构与交互
 * 是对的」，不能证明「真实数据筛得对」。后者由 tools/dm-probe/ItemFilterE2EProbe
 * 在真库上单独验过（见 152bd99 / f097478 两个提交）。两者不可互相替代。
 */
const http = require('http');
const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '../../src/main/resources/static');
const PORT = 4599;

const MIME = {
    '.html': 'text/html; charset=utf-8',
    '.css': 'text/css; charset=utf-8',
    '.js': 'application/javascript; charset=utf-8',
    '.svg': 'image/svg+xml',
    '.png': 'image/png',
    '.ico': 'image/x-icon'
};

function json(res, body, code = 200) {
    const s = JSON.stringify(body);
    res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(s);
}

// 字典样例：编码用真实编码（oi_tiwen / oi_cvp / 502227 …），名称与单位真实，
// covered 用真库实测值，好让「按覆盖数降序」这条排序规则真的被触发到——全填 0
// 就看不出它有没有生效。
const VARIABLES = {
    groups: [
        {
            module: 'lab', name: '检验', count: 3, statsSupported: true,
            items: [
                { code: '502227', name: '血小板计数', unit: '10^9/L', type: '数值（带单位）' },
                { code: '502229', name: '肌酐', unit: 'μmol/L', type: '数值（带单位）' },
                { code: '502231', name: '总胆红素', unit: 'μmol/L', type: '数值（带单位）' }
            ]
        },
        {
            module: 'observe', name: '观察项', count: 5, statsSupported: true,
            items: [
                { code: 'oi_tiwen', name: '体温', unit: '℃', type: '数值（带单位）' },
                { code: 'oi_cvp', name: '中心静脉压', unit: 'cmH2O', type: '数值（带单位）' },
                { code: 'oi_xinlv', name: '心率', unit: '次/分', type: '数值（带单位）' },
                { code: 'oi_shousuoya', name: '收缩压', unit: 'mmHg', type: '数值（带单位）' },
                { code: 'oi_dabian', name: '大便性状', unit: '', type: '文本' }
            ]
        }
    ]
};

const STATS = {
    lab: { items: [{ code: '502227', covered: 3154 }, { code: '502229', covered: 3151 },
                   { code: '502231', covered: 3098 }] },
    observe: { items: [{ code: 'oi_tiwen', covered: 575 }, { code: 'oi_cvp', covered: 268 },
                       { code: 'oi_xinlv', covered: 574 }, { code: 'oi_shousuoya', covered: 570 },
                       { code: 'oi_dabian', covered: 12 }] }
};

const ROWS = [
    { patientId: 'P100231', sex: '男', age: 67, ageApproximate: false, ward: 'ICU-1',
      inDepart: '2025-01-04', outDepart: '2025-01-11', losDays: 7.2, diagnosis: '脓毒性休克',
      outcome: 'death' },
    { patientId: 'P100455', sex: '女', age: 54, ageApproximate: true, ward: 'ICU-2',
      inDepart: '2025-01-06', outDepart: '2025-01-09', losDays: 3.1, diagnosis: '急性肾损伤',
      outcome: 'discharge' },
    { patientId: 'P100788', sex: '男', age: 72, ageApproximate: false, ward: 'ICU-1',
      inDepart: '2025-01-08', outDepart: '2025-01-19', losDays: 10.8, diagnosis: null,
      outcome: 'transfer_ward' }
];

const server = http.createServer((req, res) => {
    const u = new URL(req.url, 'http://127.0.0.1');
    const p = u.pathname;
    // 打一行日志：这既是「页面真的跑起来了吗」的证据（JS 不执行就不会有
    // /api/* 请求），也能看出调用顺序是否符合预期（字典与结果表并行）。
    if (p.startsWith('/api/')) {
        console.log('API ' + req.method + ' ' + p + (u.search || ''));
    }

    if (p === '/api/auth/status') {
        return json(res, { authenticated: true, username: 'doctor', role: 'ADMIN', name: '张医生' });
    }
    if (p === '/api/variables') return json(res, VARIABLES);
    if (p === '/api/variables/observe/stats') return json(res, STATS.observe);
    if (p === '/api/variables/lab/stats') return json(res, STATS.lab);
    if (p === '/api/cohort/funnel') {
        return json(res, {
            baseAvailable: 6623,
            finalCount: 523,
            consistent: true,
            steps: [
                { label: '观察项「体温 ≥37.2（停留全程）」', remaining: 523, excluded: 6100,
                  excludedPercent: 92.1 }
            ]
        });
    }
    if (p === '/api/cohort') {
        // 队列口径：total 是停留数，与覆盖率的分母同源
        return json(res, {
            total: 523,
            patientTotal: 498,
            filter: ['观察项：体温 ≥37.2（入科 24h 内）'],
            filterEmpty: false,
            rows: ROWS,
            note: null,
            diagnosisCoverage: { covered: 511, total: 523, percent: 97.7 },
            itemCoverage: {
                observations: { covered: 523, total: 523, percent: 100 },
                labs: { covered: 254, total: 523, percent: 48.6 }
            }
        });
    }
    if (p.startsWith('/api/')) return json(res, { error: { code: 'STUB', message: 'stub' } }, 200);

    // 静态文件
    let f = path.join(ROOT, p);
    if (p === '/' || p.endsWith('/')) f = path.join(ROOT, p, 'index.html');
    if (!f.startsWith(ROOT)) { res.writeHead(403); return res.end('no'); }
    fs.readFile(f, (err, buf) => {
        if (err) { res.writeHead(404); return res.end('not found: ' + p); }
        res.writeHead(200, { 'Content-Type': MIME[path.extname(f)] || 'application/octet-stream' });
        res.end(buf);
    });
});

server.listen(PORT, '127.0.0.1', () => {
    console.log('mock static server on http://127.0.0.1:' + PORT + '/app/cohort.html');
});
