/* 共享工具：鉴权跳转、数据加载、侧栏外壳、提示条、格式化 */

(function () {
    'use strict';

    const CCR = {};

    /**
     * 统一的 API 请求：401 自动跳登录页。
     *
     * 非 2xx 时尽量把后端的 message 带出来：筛选条件不合法时后端会返回 400
     * 并说明「哪个字段、什么值、允许范围」，只抛「HTTP 400」等于让用户
     * 自己猜哪个条件填错了。
     */
    CCR.api = async function (path, options) {
        const resp = await fetch(path, Object.assign({ credentials: 'same-origin' }, options));
        if (resp.status === 401) {
            location.href = '/login.html';
            throw new Error('未登录');
        }
        if (!resp.ok) {
            let detail = '';
            try {
                const body = await resp.json();
                // Spring 默认把 message 放在 message 字段；也兼容 error 字段
                detail = body.message || body.error || '';
            } catch (e) {
                // 响应不是 JSON（如网关返回 HTML）：保留状态码即可
            }
            const err = new Error(detail || ('请求失败 HTTP ' + resp.status));
            err.status = resp.status;
            err.detail = detail;
            throw err;
        }
        return resp.json();
    };

    /**
     * 导航分组。
     * 八个入口平铺成一列时，读者只能靠顺序记位置；分组之后
     * 「看数」「做研究」「运维平台」三类职责在视觉上就分开了。
     */
    CCR.NAV = [
        {
            group: '数据',
            items: [
                ['dashboard', '数据概览', '全院数据总览与接入趋势'],
                ['cohort', '队列检索', '按条件筛选 ICU 停留'],
                ['datasets', '数据集', '分层资产与已登记宽表'],
                ['variables', '变量字典', '变量定义与字段覆盖率']
            ]
        },
        {
            group: '研究',
            items: [
                ['baseline', '基线表 Table 1', '按分组描述队列基线特征'],
                ['charts', '科研图表', '时长分布、结局构成与评分分项'],
                ['projects', '科研课题', '课题进度与伦理批件']
            ]
        },
        {
            group: '平台',
            items: [
                ['etl', 'ETL 任务', '抽取通道执行与补跑'],
                ['quality', '数据质量', 'DQ 规则执行结果'],
                ['settings', '系统设置', '运行态与部署约束']
            ]
        }
    ];

    /** 渲染左侧导航 + 用户区，返回当前会话 */
    CCR.shell = async function (activeKey) {
        const session = await CCR.api('/api/auth/status');

        const side = document.createElement('aside');
        side.className = 'side';

        let navHtml = '';
        CCR.NAV.forEach(function (g) {
            navHtml += '<div class="grp">' + CCR.escape(g.group) + '</div>';
            g.items.forEach(function (n) {
                const active = n[0] === activeKey ? ' active' : '';
                navHtml += '<a class="' + active.trim() + '" href="/app/' + n[0] + '"' +
                    ' title="' + CCR.escape(n[2] || '') + '">' + CCR.escape(n[1]) + '</a>';
            });
        });

        side.innerHTML =
            '<div class="side-brand">' +
            '<span class="mark">症</span>' +
            '<span class="name">重症科研平台<span>CCR Platform</span></span>' +
            '</div>' +
            '<nav class="side-nav">' + navHtml + '</nav>' +
            '<div class="side-user">' +
            '<span class="who">' + CCR.escape(session.displayName) +
            '（' + CCR.escape(CCR.roleName(session.role)) + '）</span>' +
            '<button class="link-btn" id="logout">退出登录</button>' +
            '</div>';

        // 必须插入 .shell 容器内部，而不是 body.firstChild：
        // 页面的 flex 横向布局由 .shell 承担，插到 .shell 外面会让侧栏与内容上下堆叠。
        const shell = document.querySelector('.shell');
        if (!shell) {
            // 页面缺 .shell 属实现错误，直接报出来而不是悄悄降级成错布局
            throw new Error('页面缺少 .shell 容器，无法挂载侧栏');
        }
        shell.insertBefore(side, shell.firstChild);

        side.querySelector('#logout').addEventListener('click', async function () {
            await fetch('/api/auth/logout', { method: 'POST', credentials: 'same-origin' });
            location.href = '/login.html';
        });

        return session;
    };

    CCR.roleName = function (role) {
        return { ADMIN: '管理员', RESEARCHER: '科研人员', VIEWER: '只读' }[role] || role;
    };

    /**
     * 提示条统一构造器。
     *
     * 三类提示的语义完全不同，形态必须可分：
     * - info：数据根本不是真的（演示数据）
     * - warn：数据是真的但不全 / 口径需要说明
     * - bad ：数据没上来（请求失败）
     * 三者都用同一个 .notice 基类，靠左侧色条与标题字色区分。
     */
    CCR.notice = function (kind, label, text) {
        const d = document.createElement('div');
        d.className = 'notice n-' + kind;
        d.innerHTML = '<span class="k">' + CCR.escape(label) + '</span>' +
            '<span class="b">' + text + '</span>';
        return d;
    };

    /** 占位数据提示条：绝不让人把演示数据误当真实结果 */
    CCR.placeholderNotice = function (text) {
        return CCR.notice('info', '演示数据',
            (text ? CCR.escape(text) : '当前页面尚未接入真实数据，仅用于流程验证。'));
    };

    /**
     * 数据加载失败提示：接口返回了 error 字段时使用。
     * 与 placeholderNotice 的区别：那是「数据是演的」，这是「数据没上来」。
     * 两者必须看起来不一样，否则用户会把「连不上库」误读成「还在用假数据」。
     */
    CCR.errorNotice = function (text) {
        return CCR.notice('bad', '加载失败', CCR.escape(text));
    };

    /**
     * 数据降质/口径说明提示：接口返回了 degraded:true 或 note 字段时使用。
     * 用于「数据是真数据，但不全/口径需要说明」的情况，
     * 例如某张事实表尚未装载、某规则的分母口径特殊。
     */
    CCR.warnNotice = function (text) {
        return CCR.notice('warn', '说明', CCR.escape(text));
    };

    /**
     * 度量带构造器。
     *
     * 为什么集中在这里而不是各页各写一遍：过去八个页面各自拼 KPI 字符串，
     * 拼错一处就是整页错位；更糟的是每页都塞进一个彩色圆角方块，
     * 八个页面共用同一个模板，读者看到第二页就失去注意力。
     * 统一入口后，度量带的形态由一处决定，页面只提供数据。
     *
     * @param {Array<{label,value,note,tone}>} items
     *   label 事实名；value 已格式化好的数字（可含小号单位）；
     *   note 口径说明（对应论文的表注，不是"业绩描述"）；tone 'up'|'down' 可选
     */
    CCR.kpiBand = function (items) {
        return items.map(function (it) {
            return '<div class="kpi">' +
                '<div class="t">' + CCR.escape(it.label) + '</div>' +
                '<div class="v num">' + it.value + '</div>' +
                (it.note
                    ? '<div class="d' + (it.tone ? ' ' + it.tone : '') + '">' +
                      CCR.escape(it.note) + '</div>'
                    : '') +
                '</div>';
        }).join('');
    };

    /**
     * 按项数给度量带容器选排布。
     *
     * <p>容器本身由 HTML 提供（`<div class="kpis" id="kpis">`），
     * 这里只负责在项数超过 4 时切换。
     *
     * <p><b>为什么按项数选列数而不是统一四列：</b>真实后端给 9 项，
     * 四列会剩下一格孤零零的（3 行里最后一行只有 1 个），
     * 而且要放 "1,130,878" 这种 9 位数字，每列至少得 148px 才够。
     * 9 项走 3×3 正好整除；5–8 项走 4 列。
     */
    CCR.fitKpiBand = function (slot, count) {
        if (!slot) return;
        let cls = 'kpis';
        if (count === 9) cls = 'kpis k3';
        else if (count > 4) cls = 'kpis k4';
        slot.className = cls;
    };

    /**
     * 渲染度量带：写内容 + 按项数选列数，一次完成。
     *
     * <p>六处调用点若各自写 `innerHTML = CCR.kpiBand(...)`，
     * 就总会有人忘记同时设列数类 —— 而 "忘记" 在 4 项时完全看不出问题，
     * 等到后端多返回一项才暴露。所以把两件事绑在一个入口里。
     */
    CCR.renderKpiBand = function (slot, items) {
        if (!slot) return;
        slot.innerHTML = CCR.kpiBand(items);
        CCR.fitKpiBand(slot, items.length);
    };

    /** 表注：写在数字或表格下方的一行口径。全站统一这个形态。 */
    CCR.caption = function (html) {
        return '<p class="caption">' + html + '</p>';
    };

    CCR.el = function (tag, cls, html) {
        const e = document.createElement(tag);
        if (cls) e.className = cls;
        if (html != null) e.innerHTML = html;
        return e;
    };

    CCR.escape = function (s) {
        return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
            return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
        });
    };

    /** 数字千分位。规范 §8：数字一律千分位，避免 1284567 这种读不出来的写法 */
    CCR.n = function (v) {
        if (v === null || v === undefined || v === '') return '—';
        const n = Number(v);
        return Number.isFinite(n) ? n.toLocaleString('zh-CN') : String(v);
    };

    /** 空值占位：一个短横。表格里"空"就是空，不用"暂无""未填" */
    CCR.dash = '<span class="dash">—</span>';

    /** 时间戳：统一 2026-10-29 14:30 形态 */
    CCR.time = function (t, withSeconds) {
        if (!t) return '—';
        const s = String(t).replace('T', ' ');
        return withSeconds ? s.substring(0, 19) : s.substring(0, 16);
    };

    /** 进度条片段 */
    CCR.bar = function (pct, inline) {
        const p = Math.max(0, Math.min(100, Number(pct) || 0));
        return '<div class="bar' + (inline ? ' inline' : '') + '">' +
            '<i style="width:' + p + '%"></i></div>';
    };

    /** 状态标记：点 + 深色文字。颜色只作辅助，语义由文字承担 */
    CCR.tag = function (label, tone) {
        return '<span class="tag tag-' + (tone || 'gray') + '">' + CCR.escape(label) + '</span>';
    };

    window.CCR = CCR;
})();
