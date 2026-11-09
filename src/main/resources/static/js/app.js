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
     * 侧栏图标：内联 SVG，随 currentColor 着色。
     *
     * 不引图标库是内网硬约束（规范 §10）：外部字体、CDN、图标库一律不可用，
     * 因此图标只能是十几个 path 字面量。九个图标共用一套几何：24×24 网格、
     * 1.5px 描边、无填充、四周留 3px 边距。混用线宽或混入实心图标，在深底上
     * 会立刻显出拼贴感——那正是"随手抓几个图标"的样子。
     *
     * 图形取"技术制图"语言而不是产品图标语言：坐标轴、漏斗、叠片、清单、
     * 表格、折角文档、流水线、校验框、滑杆。齿轮、铃铛、云朵一类属于 App
     * 图标，放进学术界面会像给论文配了手机桌面。
     *
     * 一条实测经验：含多处小元素的图标（两个小圆 + 短箭头）缩到 16px 后
     * 会糊成几个点，认不出形状。九枚图标的"主形状"都必须占满画框，
     * 细节不超过两处。
     */
    CCR.ICONS = {
        // 概览：坐标轴 + 折线。单画折线在小尺寸下太轻，加轴才有"图"的量感
        dashboard: '<path d="M3.5 3.5v17h17"/><path d="M7 15.5l3.6-3.6 3.2 2.6 5.2-6.4"/>',
        cohort: '<path d="M3.5 4.5h17l-6.5 7.8v6.4l-4 2.3v-8.7z"/>',
        datasets: '<path d="M12 3.5 20.5 8l-8.5 4.5L3.5 8z"/><path d="M3.5 12.2 12 16.7l8.5-4.5"/>' +
            '<path d="M3.5 16.4 12 20.9l8.5-4.5"/>',
        // 变量字典：三行「项目名 + 值」的键值行。
        // 旧稿用「短—长」六段短线，8 倍放大看是清楚的，但 16px 下短段
        // 只剩 3.7px，被行距切成碎点，读作"虚线噪声"。改为每行一整条，
        // 右侧留一段短尾表示"值"，密度就够承重了。
        variables: '<path d="M3.5 6h9M15.5 6h5"/><path d="M3.5 12h9M15.5 12h5"/>' +
            '<path d="M3.5 18h9M15.5 18h5"/>',
        baseline: '<rect x="3.5" y="4.5" width="17" height="15"/><path d="M3.5 9.5h17M9 9.5v10"/>',
        // 科研图表：轴 + 三根高低不一的柱。与「概览」的折线区分——
        // 十个入口里必须有两个"图"形，靠折线与柱的差别才分得开。
        charts: '<path d="M3.5 3.5v17h17"/><path d="M7.5 20V13M12 20V9.5M16.5 20V15.5"/>',
        // 折角文档：折角放大到 5.5px，小尺寸下才看得出是"翻角"而非缺角
        projects: '<path d="M14 3.5h-6.5v17h13V9.5z"/><path d="M14 3.5V9.5h6.5"/>' +
            '<path d="M10 14h6M10 17h4"/>',
        // 研究包：带斜切顶边的箱体。与「数据集」的三层叠片、与「科研课题」的
        // 折角文档都不同形——箱体是"已封好的外发件"，那两个是"内容"与"文件"。
        // 主形状必须占满画框，故只留顶边一条斜线作细节，不再画锁扣或封条。
        pack: '<rect x="3.5" y="9.5" width="17" height="10.5"/>' +
            '<path d="M3.5 9.5 6 4.5h12l2.5 5"/>',
        // ETL：上下两条通道各带一个右向箭头。"两条通道在推进"这个动作可读，
        // 形状也与纯横线类图标区分开了。
        etl: '<path d="M3.5 6h11M12.5 3.8 14.9 6 12.5 8.2"/>' +
            '<path d="M3.5 18h11M12.5 15.8 14.9 18 12.5 20.2"/>',
        quality: '<rect x="3.5" y="3.5" width="17" height="17"/><path d="M8 12.3l3 3 5.5-6.3"/>',
        // 系统设置：两条轨道 + 两个定位滑块（实心小块，不是空心圆）。
        // 空心圆在 16px 下只剩 3px 直径，与线混作一团；实心块有明确边界。
        settings: '<path d="M3.5 7.5h17M3.5 16.5h17"/>' +
            '<path d="M8 4.8v5.4M16 14.4v5.4" stroke-width="3"/>'
    };

    /** 取图标片段。页面 key 即图标 key。 */
    CCR.icon = function (key) {
        const body = CCR.ICONS[key];
        if (!body) {
            // 不静默退化：图标缺失会让那一行文字左移 27px，十个入口里
            // 出现一条参差的缝，肉眼很难定位是哪一项。宁可报出来。
            console.warn('[CCR] 导航项缺少图标：' + key);
            return '';
        }
        return '<svg viewBox="0 0 24 24" aria-hidden="true" focusable="false">' + body + '</svg>';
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
                ['projects', '科研课题', '课题进度与伦理批件'],
                // 放在研究组末尾：插在中间会让既有三项的位置全都下移一格，
                // 靠顺序记位置的人会找不到原来的入口
                ['pack', '研究包', '出包任务与历史包']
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

        // 分组带序号：01 / 02 / 03。八个入口分三组后，序号让"我在第几段"
        // 有位置感；纯文字组名在深底上只是一行灰字，容易被当成分隔线跳过。
        let navHtml = '';
        CCR.NAV.forEach(function (g, gi) {
            navHtml += '<div class="grp">' +
                '<span class="grp-no">0' + (gi + 1) + '</span>' +
                '<span class="grp-t">' + CCR.escape(g.group) + '</span>' +
                '</div>';
            g.items.forEach(function (n) {
                const isActive = n[0] === activeKey;
                navHtml += '<a' + (isActive ? ' class="active" aria-current="page"' : '') +
                    ' href="/app/' + n[0] + '" title="' + CCR.escape(n[2] || '') + '">' +
                    '<span class="ico">' + CCR.icon(n[0]) + '</span>' +
                    '<span class="t">' + CCR.escape(n[1]) + '</span>' +
                    '</a>';
            });
        });

        const initial = (session.displayName || '?').slice(0, 1);

        side.innerHTML =
            '<div class="side-brand">' +
            '<span class="mark">症</span>' +
            '<span class="name">重症科研平台<span>CCR Platform</span></span>' +
            '</div>' +
            '<nav class="side-nav">' + navHtml + '</nav>' +
            '<div class="side-user">' +
            '<span class="avatar">' + CCR.escape(initial) + '</span>' +
            '<span class="who">' +
            '<span class="nm">' + CCR.escape(session.displayName) + '</span>' +
            '<span class="rl">' + CCR.escape(CCR.roleName(session.role)) + '</span>' +
            '</span>' +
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
        else if (count === 5) cls = 'kpis k5';
        else if (count > 5) cls = 'kpis k4';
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

    /**
     * 加载骨架：数据到达前的"占位显影"。
     *
     * <p>为什么需要它：接口在真实库上要 2–3 秒，这段时间页面上只有一个
     * 标题，读者无法区分"在加载"和"页面出错"。评审时我把数据质量页的
     * 白屏误判为渲染故障，这是最直接的反证。
     *
     * <p>为什么骨架必须复用真实结构（.kpis / .kpi、44px 行高）：骨架用
     * 固定高度的灰块时，数据一到达整页就会跳动一次——那比短促的白屏更
     * 让人觉得系统不稳。版位对齐后，替换读作"显影"而不是"重排"。
     *
     * <p>宽度故意每格不同（按 index 微调）：等宽的骨架块一眼就是"批量
     * 生成的占位"，而真实数据的长度从来不会齐平。
     */
    CCR.skeleton = {
        /** 数带骨架。count 应与该页真实项数一致，否则替换时会跳。 */
        band: function (slot, count) {
            if (!slot) return;
            const n = count || 4;
            let cells = '';
            for (let i = 0; i < n; i++) {
                cells += '<div class="kpi sk-kpi">' +
                    '<div class="sk sk-label" style="width:' + (52 + (i % 3) * 7) + '%"></div>' +
                    '<div class="sk sk-num" style="width:' + (70 - (i % 4) * 6) + '%"></div>' +
                    '<div class="sk sk-note" style="width:' + (44 + (i % 3) * 6) + '%"></div>' +
                    '</div>';
            }
            slot.innerHTML = cells;
            CCR.fitKpiBand(slot, n);
        },

        /**
         * 表格骨架。widths 是每列宽度的百分比；行高固定 44px，
         * 与 var-table / etl-table 的真实行高一致。
         */
        table: function (slot, rows, widths) {
            if (!slot) return;
            const n = rows || 6;
            const cols = widths || [24, 30, 14, 16];
            let html = '<div class="sk-tbl">';
            for (let r = 0; r < n; r++) {
                html += '<div class="sk-tr">';
                cols.forEach(function (w, ci) {
                    // 第一列（通常是名称）不抖动：名称列宽度最稳定
                    const jitter = ci === 0 ? 0 : (r % 3) * 2;
                    html += '<div class="sk sk-td" style="width:' + Math.max(6, w - jitter) + '%"></div>';
                });
                html += '</div>';
            }
            slot.innerHTML = html + '</div>';
        },

        /** 段落骨架：说明块、图目录这类以文字为主的位置 */
        lines: function (slot, count) {
            if (!slot) return;
            const n = count || 3;
            let html = '<div class="sk-block">';
            for (let i = 0; i < n; i++) {
                const w = i === n - 1 ? 52 : 94 - (i % 2) * 8;
                html += '<div class="sk sk-p" style="width:' + w + '%"></div>';
            }
            slot.innerHTML = html + '</div>';
        }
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
