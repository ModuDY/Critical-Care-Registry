/* 共享工具：鉴权跳转、数据加载、侧栏外壳、提示条、格式化 */

(function () {
    'use strict';

    const CCR = {};

    // 主题只保存在当前浏览器，切换时保留页面和正在填写的表单。
    function updateThemeButton(button, theme) {
        const light = theme === 'light';
        button.innerHTML = CCR.tbIcon(light ? 'moon' : 'sun');
        button.title = light ? '切换到深色外观' : '切换到浅色外观';
        button.setAttribute('aria-label', button.title);
    }

    function setTheme(theme) {
        document.documentElement.dataset.theme = theme;
        const button = document.getElementById('themeSwitch');
        if (button) updateThemeButton(button, theme);
        if (window.Chart) {
            Object.values(Chart.instances || {}).forEach(chart => chart.update('none'));
        }
    }

    if (typeof document !== 'undefined' && document.documentElement?.dataset) {
        let theme = 'light';
        try {
            if (localStorage.getItem('ccr.theme') === 'dark') theme = 'dark';
        } catch (e) { /* 使用默认外观。 */ }
        setTheme(theme);
    }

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
        gateway: '<ellipse cx="8" cy="5" rx="6" ry="3"/><path d="M2 5v13c0 4 12 4 12 0V5M2 11c0 4 12 4 12 0M17 8l4 4-4 4M14 12h7"/>',
        // 概览：坐标轴 + 折线。单画折线在小尺寸下太轻，加轴才有"图"的量感
        dashboard: '<path d="M3.5 3.5v17h17"/><path d="M7 15.5l3.6-3.6 3.2 2.6 5.2-6.4"/>',
        cohort: '<path d="M3.5 4.5h17l-6.5 7.8v6.4l-4 2.3v-8.7z"/>',
        entry: '<path d="M5 3.5h14v17H5z"/><path d="M8 8h8M8 12h8M8 16h5"/>',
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
        // 自助绘图：与上一项「科研图表」共用同一副 L 形坐标轴，只把三根柱换成
        // 三个散点——「同一个坐标系、不同的画法」一眼可见。两页在导航里相邻，
        // 若换成画笔或调色盘这类隐喻，读者得先读文字才知道它们是一回事。
        visualize: '<path d="M3.5 3.5v17h17"/>' +
            '<circle cx="8.5" cy="15.5" r="1.6"/><circle cx="12.5" cy="10.5" r="1.6"/>' +
            '<circle cx="16.5" cy="13.5" r="1.6"/>',
        // 文献检索：三本竖立的书册（书脊 + 一册抽出的斜线）。
        // 与「科研课题」的折角文档区分：那是「一份文件」，这是「一排资料」——
        // 检索的对象是整批文献，不是某一篇。三根竖条在小尺寸下也有明确边界，
        // 不会像细横线那样被行距切碎。
        literature: '<path d="M3.5 4.5h4v15h-4z"/><path d="M9.5 4.5h4v15h-4z"/>' +
            '<path d="M15.5 5.2l3.9 1v13.3l-3.9-1z"/>',
        // 折角文档：折角放大到 5.5px，小尺寸下才看得出是"翻角"而非缺角
        projects: '<path d="M14 3.5h-6.5v17h13V9.5z"/><path d="M14 3.5V9.5h6.5"/>' +
            '<path d="M10 14h6M10 17h4"/>',
        // 研究路径：一条竖线上挂三个节点，自上而下。
        // 与「血缘」的三个斜向散点区分：那是数据流向、无起点；这是流程，
        // 有明确的「从哪开始」——所以用竖线串起来，而不是斜连线。
        // 也不与「ETL」的两条平行通道混：那是一组任务，这是一条路。
        guide: '<path d="M6 4v16"/><circle cx="6" cy="7.5" r="1.7"/>' +
            '<circle cx="6" cy="13" r="1.7"/><circle cx="6" cy="18.5" r="1.7"/>' +
            '<path d="M10.5 7.5h9M10.5 13h7M10.5 18.5h9"/>',
        // 研究包：带斜切顶边的箱体。与「数据集」的三层叠片、与「科研课题」的
        // 折角文档都不同形——箱体是"已封好的外发件"，那两个是"内容"与"文件"。
        // 主形状必须占满画框，故只留顶边一条斜线作细节，不再画锁扣或封条。
        pack: '<rect x="3.5" y="9.5" width="17" height="10.5"/>' +
            '<path d="M3.5 9.5 6 4.5h12l2.5 5"/>',
        // ETL：上下两条通道各带一个右向箭头。"两条通道在推进"这个动作可读，
        // 形状也与纯横线类图标区分开了。
        etl: '<path d="M3.5 6h11M12.5 3.8 14.9 6 12.5 8.2"/>' +
            '<path d="M3.5 18h11M12.5 15.8 14.9 18 12.5 20.2"/>',
        // 血缘视图：三个节点、两条连线——「链路」的抽象。与 ETL 的「两行
        // 传送带」区分：那讲通道执行，这讲数据流向，两页在导航里相邻。
        lineage: '<circle cx="5" cy="6" r="1.6"/><circle cx="12" cy="12" r="1.6"/>' +
            '<circle cx="19" cy="18" r="1.6"/><path d="M6.6 7.6 10.4 10.4M13.6 13.6 17.4 16.4"/>',
        quality: '<rect x="3.5" y="3.5" width="17" height="17"/><path d="M8 12.3l3 3 5.5-6.3"/>',
        // 系统设置：两条轨道 + 两个定位滑块（实心小块，不是空心圆）。
        // 空心圆在 16px 下只剩 3px 直径，与线混作一团；实心块有明确边界。
        settings: '<path d="M3.5 7.5h17M3.5 16.5h17"/>' +
            '<path d="M8 4.8v5.4M16 14.4v5.4" stroke-width="3"/>',
        admin: '<circle cx="12" cy="8" r="3.2"/>' +
            '<path d="M5.5 20c0-3.6 2.9-6.5 6.5-6.5s6.5 2.9 6.5 6.5"/>',
        // 科研主题：一条主干 + 两个分支方块，读作"组织架构"。
        // 曾拟用三个小圆点做节点，16px 下只剩 3px 直径，与连线混作一团。
        topics: '<path d="M6.5 3.5v17"/><path d="M6.5 8.5h4M6.5 15.5h4"/>' +
            '<rect x="10.5" y="6" width="9.5" height="5"/><rect x="10.5" y="13" width="9.5" height="5"/>',
        // 通知与提醒：旗标。铃铛是 App 图标语言（规范 §10 明确排除），
        // 而文书系统里"标记待办"的图形就是旗；轮廓单一，缩到 16px 仍认得出。
        notify: '<path d="M6 21V3.5"/><path d="M6 4.5h12l-3 4 3 4H6"/>'
    };

    CCR.ICONS.gateway = CCR.ICONS.etl;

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

    CCR.MARK = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M2 12h5l3-8 4 16 3-8h5"/></svg>';

    // 常用入口始终可见，工具组只展开当前所在组。
    CCR.NAV = [
        {
            group: '工作台', direct: true,
            items: [
                ['dashboard', '首页', '新建或继续研究'],
                ['projects', '我的课题', '查找课题和查看进度'],
                ['entry', '研究录入', '填写授权课题的研究记录'],
                ['guide', '使用指南', '第一次使用，了解完整流程'],
                ['notify', '通知与提醒', '查看消息与到期提醒']
            ]
        },
        {
            group: '文献与选题',
            items: [
                ['literature', '文献检索', '搜索离线文献库'],
                ['topics', '科研主题', '按主题浏览研究']
            ]
        },
        {
            group: '患者与数据',
            items: [
                ['cohort', '科研查询', '筛选患者、设计宽表与绘图'],
                ['variables', '选择研究变量', '查找指标和查看覆盖率'],
                ['datasets', '数据集', '查看已保存的数据']
            ]
        },
        {
            group: '分析与导出',
            items: [
                ['baseline', '生成基线表', '比较分组特征，生成 Table 1'],
                ['charts', '科研图表', '查看队列分布与结局'],
                ['visualize', '自助绘图', '选择字段绘图'],
                ['pack', '导出研究包', '生成和下载研究包']
            ]
        },
        {
            group: '平台管理',
            items: [
                ['quality', '数据质量', '核对覆盖率和历史缺口'],
                ['etl', 'ETL 任务', '查看数据抽取与装载'],
                ['gateway', '数据接入', '配置来源与映射'],
                ['admin', '用户与权限', '管理成员与授权'],
                ['settings', '系统设置', '查看运行状态与部署设置']
            ]
        }
    ];

    /**
     * 导航项 → 所属组名。面包屑的上级一级从它取，避免每页各写一份。
     */
    CCR.navGroupOf = function (key) {
        for (let i = 0; i < CCR.NAV.length; i++) {
            if (CCR.NAV[i].items.some(function (n) { return n[0] === key; })) {
                return CCR.NAV[i].group;
            }
        }
        return '';
    };

    /** 导航项 → 显示名。 */
    CCR.navNameOf = function (key) {
        for (let i = 0; i < CCR.NAV.length; i++) {
            const hit = CCR.NAV[i].items.filter(function (n) { return n[0] === key; })[0];
            if (hit) return hit[1];
        }
        return '';
    };


    /**
     * 渲染左侧导航 + 用户区，返回当前会话。
     *
     * 构建与挂载都在 await 之前：品牌、分组、导航入口全部来自本地常量
     * （CCR.NAV / CCR.ICONS），没有任何一项需要等后端；真正依赖
     * /api/auth/status 的只有用户名与角色。早先整块 DOM 都排在 await 之后，
     * 侧栏出现时刻就被绑在一次网络往返上——换页时读者先看到一屏没有菜单的
     * 内容，再看到菜单"补上来"。现在先挂结构再补文字。
     *
     * 用户区占位用 &nbsp; 而不是空串：空的内联元素高度为 0，真实姓名填进来
     * 时用户区会从一行变成两行、往上顶 30 多像素。占位字符顶住行高，
     * 文字到位前后高度一致，侧栏内部也不跳。
     */
    CCR.shell = async function (activeKey) {
        if (window.Chart?.register) {
            Chart.register({
                id: 'ccrTheme',
                beforeUpdate(chart) {
                    const light = document.documentElement.dataset.theme === 'light';
                    for (const scale of Object.values(chart.options.scales || {})) {
                        scale.ticks.color = light ? '#606068' : '#C3C3C9';
                        scale.grid.color = light ? '#EAEAEF' : '#39393E';
                        scale.border.color = light ? '#D6D6DC' : '#515157';
                    }
                    const legend = chart.options.plugins?.legend;
                    if (legend?.labels) legend.labels.color = light ? '#47474D' : '#D9D9DF';
                }
            });
        }
        const side = document.createElement('aside');
        side.className = 'side';

        const inWorkspace = location.pathname === '/app/workspace' || location.pathname === '/app/workspace.html';
        const toolPaths = Object.values(CCR.STEP_TARGET).map(target => target.href).filter(Boolean);
        const inTool = toolPaths.includes('/app/' + activeKey);
        const project = inTool || inWorkspace ? new URLSearchParams(location.search).get('code') : '';
        const example = inWorkspace ? new URLSearchParams(location.search).get('example') || CCR.exampleId(project) : '';
        const context = project && !example ? '?code=' + encodeURIComponent(project) : '';
        let navHtml = '';
        if (context && inTool) {
            navHtml += '<a class="nav-back" href="/app/workspace' + CCR.escape(context) + '">‹ 返回课题工作台</a>';
        }
        CCR.NAV.forEach(function (g) {
            const links = g.items.map(function (n) {
                const path = '/app/' + n[0];
                const step = example && Object.keys(CCR.STEP_TARGET).find(key => CCR.STEP_TARGET[key].href === path);
                const href = step ? '/app/workspace?example=' + encodeURIComponent(example) + '&step=' + step
                    : path + (toolPaths.includes(path) ? context : '');
                const active = n[0] === activeKey ? ' class="active" aria-current="page"' : '';
                return '<a' + active + ' href="' + CCR.escape(href) + '" data-page="' + n[0] + '"' +
                    ' aria-label="' + CCR.escape(n[1] + '，' + n[2]) + '">' +
                    '<span class="ico">' + CCR.icon(n[0]) + '</span>' +
                    '<span class="t">' + CCR.escape(n[1]) + '</span></a>';
            }).join('');
            if (g.direct) {
                navHtml += '<div class="nav-main">' + links + '</div>';
            } else {
                const open = g.items.some(n => n[0] === activeKey);
                navHtml += '<details class="nav-group"' + (open ? ' open' : '') + '>' +
                    '<summary>' + CCR.escape(g.group) + '</summary>' + links + '</details>';
            }
        });

        side.innerHTML =
            '<div class="side-brand">' +
            '<span class="mark">' + CCR.MARK + '</span>' +
            '<span class="name">重症科研平台</span>' +
            '</div>' +
            '<button class="menu-close" type="button">关闭</button>' +
            '<nav id="siteMenu" class="side-nav" aria-label="主菜单">' + navHtml + '</nav>' +
            '<div class="side-user">' +
            '<span class="avatar" id="sideAvatar">&nbsp;</span>' +
            '<span class="who">' +
            '<span class="nm" id="sideName">&nbsp;</span>' +
            '<span class="rl" id="sideRole">&nbsp;</span>' +
            '</span>' +
            '<button class="link-btn" id="logout">退出登录</button>' +
            '</div>';

        // 必须插入 .shell 容器内部，而不是 body.firstChild：
        // 页面的两列横向布局由 .shell 承担，插到 .shell 外面会让侧栏与内容上下堆叠。
        const shell = document.querySelector('.shell');
        if (!shell) {
            // 页面缺 .shell 属实现错误，直接报出来而不是悄悄降级成错布局
            throw new Error('页面缺少 .shell 容器，无法挂载侧栏');
        }
        shell.insertBefore(side, shell.firstChild);
        const bar = CCR.topbar(activeKey);
        shell.insertBefore(bar, side.nextSibling);
        const opener = bar.querySelector('#menuOpen');
        const close = side.querySelector('.menu-close');
        const backdrop = document.createElement('div');
        backdrop.className = 'menu-backdrop';
        side.after(backdrop);
        const mobile = window.matchMedia('(max-width: 980px)');
        function setMenu(open) {
            side.classList.toggle('menu-visible', open);
            document.body.classList.toggle('menu-visible', open);
            opener.setAttribute('aria-expanded', String(open));
            bar.inert = open;
            shell.querySelector('.main').inert = open;
            if (open) close.focus();
            else if (mobile.matches) opener.focus();
        }
        opener.addEventListener('click', () => setMenu(true));
        close.addEventListener('click', () => setMenu(false));
        backdrop.addEventListener('click', () => setMenu(false));
        side.addEventListener('keydown', ev => {
            if (ev.key === 'Escape' && side.classList.contains('menu-visible')) setMenu(false);
        });
        mobile.addEventListener('change', () => {
            if (side.classList.contains('menu-visible')) setMenu(false);
        });

        side.querySelector('#logout').addEventListener('click', async function () {
            await fetch('/api/auth/logout', { method: 'POST', credentials: 'same-origin' });
            location.href = '/login.html';
        });

        // 侧栏已经成形，再去取身份。慢的是这一步，但它不再影响宽度与位置。
        const session = await CCR.api('/api/auth/status');
        const initial = (session.displayName || '?').slice(0, 1);
        side.querySelector('#sideAvatar').textContent = initial;
        side.querySelector('#sideName').textContent = session.displayName || '';
        side.querySelector('#sideRole').textContent = CCR.roleName(session.role);

        // 「用户与权限」只对管理员出现。隐藏不是鉴权（接口仍逐个校验），
        // 但不隐藏的代价是每个研究助理点进去吃一次 403 —— 那看起来像坏了。
        // 放在身份返回之后裁剪，是因为导航结构必须在 await 之前挂上，
        // 否则换页时会先出现一屏没有菜单的内容。
        if ((session.role || '') !== 'ADMIN') {
            const adminLink = side.querySelector('a[href="/app/admin"]');
            if (adminLink && !session.capabilities?.ACL_MANAGE) {
                adminLink.remove();
            }
            side.querySelector('a[href="/app/gateway"]')?.remove();
        }
        if (!session.capabilities?.DATA_ENTRY) side.querySelector('a[href="/app/entry"]')?.remove();
        if (session.role === 'ENTERER') {
            ['dashboard', 'cohort', 'datasets', 'variables', 'baseline', 'charts', 'visualize', 'pack', 'etl', 'quality', 'lineage', 'settings']
                .forEach(key => side.querySelector('[data-page="' + key + '"]')?.remove());
            if (activeKey === 'dashboard') window.location.replace('/app/entry');
        }
        side.querySelectorAll('.nav-group').forEach(group => {
            if (!group.querySelector('a')) group.remove();
        });
        if (session.role === 'ENTERER') side.querySelector('.nav-back')?.remove();

        return session;
    };

    /* ------------------------------------------------------------
       顶栏：面包屑（组 › 页名）+ 右侧全局搜索入口 + 通知铃
       ------------------------------------------------------------
       为什么做成"按下展开"而不是常驻输入框：常驻输入框在每页占去 260px，
       而真正用它的时刻是少数；做成胶囊按钮 + Ctrl+K，入口还在，
       首屏却把那 260px 让给了内容。
       ------------------------------------------------------------ */

    /** 顶栏里的图标（内联 SVG，与侧栏同一套画法，不引外图）。 */
    CCR.TB_ICONS = {
        search: '<circle cx="11" cy="11" r="7"/><path d="M16.5 16.5 21 21"/>',
        bell: '<path d="M18 8a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9M10 21h4"/>',
        moon: '<path d="M20.8 13A9 9 0 0 1 11 3.2a9 9 0 1 0 9.8 9.8Z"/>',
        sun: '<circle cx="12" cy="12" r="4"/><path d="M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19M5 19l1.5-1.5m11-11L19 5"/>'
    };

    CCR.tbIcon = function (key, cls) {
        const body = CCR.TB_ICONS[key] || '';
        return '<svg viewBox="0 0 24 24" aria-hidden="true" focusable="false"' +
            (cls ? ' class="' + cls + '"' : '') + '>' + body + '</svg>';
    };

    /** 首页内联搜索和全站弹窗共用请求、结果渲染及键盘交互。 */
    CCR.bindSearch = function (searchInput, suggestBox, saveSearch) {
        var searchTimer = null;
        var searchSeq = 0;          // 慢响应不得覆盖新一次输入的结果
        var projectCache = null;    // /api/projects 全量行，拉一次缓存住
        var topicCache = null;      // /api/topics 全量行，同上

        /**
         * 前端包含匹配。课题与主题没有服务端检索参数（两个接口都是全量清单），
         * 拉全量后按名称/编码过滤；文献有真检索接口，直接带 q 查。
         */
        function matchLocal(rows, fields, kw, limit) {
            var k = kw.toLowerCase();
            var out = [];
            (rows || []).forEach(function (r) {
                if (out.length >= limit) return;
                var hit = fields.some(function (f) {
                    return String(r[f] || '').toLowerCase().indexOf(k) > -1;
                });
                if (hit) out.push(r);
            });
            return out;
        }

        function suggestItem(href, title, code) {
            return '<a class="hs-item" href="' + href + '">' +
                '<span class="hs-t">' + CCR.escape(title) + '</span>' +
                (code ? '<span class="hs-c">' + CCR.escape(code) + '</span>' : '') +
                '</a>';
        }

        function renderSuggest(kw, projects, topics, lits, failed) {
            var html = '';
            if (projects.length) {
                html += '<div class="hs-grp">课题</div>' + projects.map(function (p) {
                    // 课题列表页没有检索参数，直接进工作台是比列表更有用的落点
                    return suggestItem('/app/workspace?code=' + encodeURIComponent(p.projectCode),
                        p.projectName, p.projectCode);
                }).join('');
            }
            if (topics.length) {
                html += '<div class="hs-grp">主题</div>' + topics.map(function (t) {
                    return suggestItem('/app/topics?topic=' + encodeURIComponent(t.topicCode),
                        t.topicName, t.topicCode);
                }).join('');
            }
            if (lits.length) {
                html += '<div class="hs-grp">文献</div>' + lits.map(function (r) {
                    return suggestItem('/app/literature?q=' + encodeURIComponent(kw),
                        r.title, r.journalName || '');
                }).join('');
            }
            if (failed.length) {
                html += '<div class="hs-empty">' + failed.join('、') + '暂时无法查询，请稍后重试。</div>';
            } else if (!html) {
                html = '<div class="hs-empty">没有匹配的课题、主题或文献</div>';
            }
            html += '<div class="hs-enter">回车：到文献检索查「' + CCR.escape(kw) + '」</div>';
            suggestBox.innerHTML = html;
            suggestBox.hidden = false;
        }

        async function runSuggest(kw, seq) {
            const results = await Promise.allSettled([
                projectCache || CCR.api('/api/projects').then(d => d.rows || []),
                topicCache || CCR.api('/api/topics').then(d => d.topics || []),
                CCR.api('/api/literature?mode=FUZZY&q=' + encodeURIComponent(kw) + '&page=1&size=5')
            ]);
            if (seq !== searchSeq) return;
            projectCache = results[0].value;
            topicCache = results[1].value;
            const projects = matchLocal(projectCache, ['projectName', 'projectCode'], kw, 5);
            const topics = matchLocal(topicCache, ['topicName', 'topicCode'], kw, 5);
            const failed = ['课题', '主题', '文献'].filter((name, i) => results[i].status === 'rejected');
            renderSuggest(kw, projects, topics, results[2].value?.rows || [], failed);
        }

        function clearResults() {
            clearTimeout(searchTimer);
            searchSeq++;
            suggestBox.hidden = true;
            suggestBox.innerHTML = '';
        }
        searchInput.addEventListener('input', function () {
            clearResults();
            const kw = searchInput.value.trim();
            if (!kw) return;
            suggestBox.hidden = false;
            suggestBox.innerHTML = '<div class="hs-empty">正在搜索…</div>';
            searchTimer = setTimeout(() => runSuggest(kw, searchSeq), 300);
        });

        const container = searchInput.closest('.hero-search, dialog');
        container.addEventListener('keydown', async function (ev) {
            if (ev.isComposing || ev.target.tagName === 'BUTTON') return;
            if (ev.key === 'Escape') {
                clearResults();
                return;
            }
            const links = Array.from(suggestBox.querySelectorAll('a'));
            if (links.length && (ev.key === 'ArrowDown' || ev.key === 'ArrowUp')) {
                ev.preventDefault();
                const current = links.indexOf(ev.target);
                const next = ev.key === 'ArrowDown' ? current + 1 : (current < 0 ? links.length - 1 : current - 1);
                (links[next] || searchInput).focus();
            }
            if (ev.key === 'Enter' && ev.target === searchInput) {
                ev.preventDefault();
                const kw = searchInput.value.trim();
                if (!kw) return;
                if (saveSearch) await saveSearch(kw);
                location.href = '/app/literature?q=' + encodeURIComponent(kw);
            }
        });
        if (saveSearch) {
            suggestBox.addEventListener('click', async function (ev) {
                const item = ev.target.closest('.hs-item');
                if (!item || ev.ctrlKey || ev.metaKey || ev.shiftKey) return;
                ev.preventDefault();
                await saveSearch(searchInput.value.trim());
                location.href = item.href;
            });
        }
        document.addEventListener('click', function (ev) {
            if (!container.contains(ev.target)) clearResults();
        });
        container.addEventListener('close', function () {
            clearResults();
            projectCache = null;
            topicCache = null;
        });
    };

    function openSearch() {
        let dialog = document.getElementById('globalSearch');
        if (!dialog) {
            dialog = document.createElement('dialog');
            dialog.id = 'globalSearch';
            dialog.setAttribute('aria-label', '全局搜索');
            dialog.innerHTML = '<div class="search-line">' + CCR.tbIcon('search') +
                '<input type="search" autofocus autocomplete="off" maxlength="160" ' +
                'aria-label="搜索课题、主题或文献" placeholder="搜索课题、主题或文献">' +
                '<button type="button" class="btn btn-sm">关闭</button></div>' +
                '<div class="hs-suggest" aria-live="polite" hidden></div>';
            document.body.appendChild(dialog);
            dialog.querySelector('button').addEventListener('click', () => dialog.close());
            dialog.addEventListener('click', ev => {
                if (ev.target === dialog) dialog.close();
            });
            CCR.bindSearch(dialog.querySelector('input'), dialog.querySelector('.hs-suggest'));
        }
        dialog.querySelector('input').value = '';
        dialog.showModal();
    }

    CCR.topbar = function (activeKey) {
        const bar = document.createElement('header');
        bar.className = 'topbar';

        const workspace = /^\/app\/workspace(?:\.html)?$/.test(location.pathname);
        const group = workspace ? '我的课题' : CCR.navGroupOf(activeKey);
        const name = workspace ? '课题工作台' : CCR.navNameOf(activeKey) || document.title.split('·')[0].trim();

        // 首页的组名与页名同为「首页」，两级写出来就是「首页 › 首页」。
        // 只在两者不同时才补上级：面包屑的作用是指出「你在哪一层」，
        // 重复一遍不提供任何信息。
        const hasParent = group && group !== name && group !== '工作台';

        bar.innerHTML =
            '<button id="menuOpen" class="menu-open" type="button" aria-controls="siteMenu" aria-expanded="false">菜单</button>' +
            '<div class="tb-crumb">' +
            (hasParent ? '<span>' + CCR.escape(group) + '</span>' +
                '<span class="tb-sep" aria-hidden="true">›</span>' : '') +
            '<span class="tb-here">' + CCR.escape(name) + '</span>' +
            '</div>' +
            '<div class="tb-right">' +
            '<button class="tb-search" id="tbSearch" type="button" ' +
                'aria-label="全局搜索：课题、主题、文献" title="搜索课题、主题或文献">' +
                CCR.tbIcon('search') +
                '<span class="tb-ph">搜索</span>' +
            '</button>' +
            '<button type="button" class="tb-icon theme-switch" id="themeSwitch"></button>' +
            '<button class="tb-icon" id="tbBell" type="button" title="通知与提醒" aria-label="通知与提醒">' +
            CCR.tbIcon('bell') +
            '</button>' +
            '</div>';

        bar.querySelector('#tbSearch').addEventListener('click', openSearch);
        const toggle = bar.querySelector('#themeSwitch');
        updateThemeButton(toggle, document.documentElement.dataset.theme);
        toggle.addEventListener('click', () => {
            const theme = document.documentElement.dataset.theme === 'light' ? 'dark' : 'light';
            setTheme(theme);
            try { localStorage.setItem('ccr.theme', theme); } catch (e) { /* 本页仍可切换。 */ }
        });

        bar.querySelector('#tbBell').addEventListener('click', function () {
            location.href = '/app/notify';
        });

        // Ctrl+K / ⌘K：只在没有焦点在输入控件里时接管，
        // 否则会把"在文本框里按 Ctrl+K 删到行尾"这类习惯改掉。
        document.addEventListener('keydown', function (ev) {
            if (bar.inert) return;
            if (!(ev.ctrlKey || ev.metaKey) || String(ev.key).toLowerCase() !== 'k') return;
            const el = document.activeElement;
            const editing = el && (/^(INPUT|TEXTAREA|SELECT)$/.test(el.tagName) || el.isContentEditable);
            if (editing) return;
            ev.preventDefault();
            if (!document.getElementById('globalSearch')?.open) openSearch();
        });

        return bar;
    };

    /**
     * 未读通知计数徽标：写进侧栏「通知与提醒」那一项。
     * 只在拿到真实数字时插入；拿不到就什么都不做——
     * 显示一个 "0" 会让人以为"没有未读"，而实际是"没取到"。
     */
    CCR.setNotifyBadge = function (n) {
        const link = document.querySelector('.side-nav a[href="/app/notify"]');
        if (!link) return;
        const old = link.querySelector('.badge');
        if (old) old.remove();
        if (!n) return;
        const b = document.createElement('span');
        b.className = 'badge';
        b.textContent = n > 99 ? '99+' : String(n);
        link.appendChild(b);
    };


    CCR.exampleId = function (code) {
        return /^DEMO-(LOS|OUTCOME|SCORE)$/.test(code) ? code.slice(5).toLowerCase() : '';
    };

    CCR.canCreateProject = function (session) {
        const caps = session?.capabilities;
        if (Array.isArray(caps)) return caps.includes('PROJECT_WRITE');
        return caps?.PROJECT_WRITE ?? ['ADMIN', 'PI'].includes(session?.role);
    };

    CCR.roleName = function (role) {
        return {
            ADMIN: '管理员', PI: '首席研究员', RA: '研究助理',
            ANALYST: '数据分析师', VIEWER: '只读',
            // 批次 2 新增：只有 DATA_ENTRY 一项能力，且当前没有任何录入端点消费它
            ENTERER: '数据录入员',
            // 旧值：升级前只有三种角色，历史会话/旧数据仍可能带它
            RESEARCHER: '科研人员'
        }[role] || role;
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
        // 保留调用方自己加在容器上的语义类（如首页事实记录带的 .facts）：
        // 早先这里直接 `className = cls`，会把页面上的附加类一起抹掉，
        // 表现为"数据到了以后，事实记录那一带突然变成和上面一样的四列"。
        const keep = Array.prototype.slice.call(slot.classList)
            .filter(function (c) { return c !== 'kpis' && !/^k[2-5]$/.test(c); });
        let cls = 'kpis';
        if (count === 9) cls = 'kpis k3';
        else if (count === 2) cls = 'kpis k2';
        else if (count === 3) cls = 'kpis k3';
        else if (count === 5) cls = 'kpis k5';
        else if (count > 5) cls = 'kpis k4';
        slot.className = cls + (keep.length ? ' ' + keep.join(' ') : '');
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

    /**
     * 常用队列条件的表单读写。
     *
     * <p>数据集与研究包原先要求手填整段 JSON。对研究者来说，那是一道
     * 「先学会数据结构」的门槛，而且语法错误只有提交后才暴露。这里把
     * 最常用的几项做成普通表单；表单覆盖不到的字段仍可写进「高级条件」，
     * 两边合并后再提交，原有接口与条件语义不变。
     *
     * <p>约定：根节点内的输入用 {@code data-filter-key} 标字段；常用字段
     * 永远以表单为准，高级 JSON 只承载表单没有的键，避免同一字段出现两个值。
     * 空值不写入结果（「不限」与「≥0」是两件不同的事）。
     */
    CCR.filterForm = (function () {
        const TEXT_KEYS = ['drugKeyword'];
        const NUMBER_KEYS = ['ageMin', 'ageMax', 'sofaMin', 'sofaMax'];
        const DATE_KEYS = ['inDepartFrom', 'inDepartTo'];
        const KNOWN = {
            diagnosisKeywords: 1, diagnosisMode: 1, excludedDiagnosisKeywords: 1,
            drugKeyword: 1, ageMin: 1, ageMax: 1, sofaMin: 1, sofaMax: 1,
            inDepartFrom: 1, inDepartTo: 1, onlyDeceased: 1
        };

        function field(root, key) {
            return root ? root.querySelector('[data-filter-key="' + key + '"]') : null;
        }

        function trim(v) {
            return v == null ? '' : String(v).trim();
        }

        function splitDiags(raw) {
            const out = [];
            trim(raw).split(/[,，、;；\n\r]+/).forEach(function (s) {
                const t = s.trim();
                if (t && out.indexOf(t) < 0) out.push(t);
            });
            return out;
        }

        function reset(root) {
            if (!root) return;
            root.querySelectorAll('[data-filter-key]').forEach(function (el) {
                if (el.type === 'checkbox') {
                    el.checked = false;
                } else {
                    el.value = '';
                }
            });
            const mode = field(root, 'diagnosisMode');
            if (mode) mode.value = 'ALL';
        }

        /**
         * 写入条件对象。已知字段进表单，其余字段原样留在高级 JSON。
         * @returns {string} 高级区域剩余的 JSON 文本（空表示没有额外条件）
         */
        function set(root, extraEl, obj) {
            reset(root);
            if (extraEl) extraEl.value = '';
            if (!obj || typeof obj !== 'object' || Array.isArray(obj)) {
                return '';
            }
            NUMBER_KEYS.concat(DATE_KEYS, TEXT_KEYS).forEach(function (k) {
                const el = field(root, k);
                if (el && obj[k] != null && obj[k] !== '') {
                    el.value = String(obj[k]);
                }
            });

            for (const key of ['diagnosisKeywords', 'excludedDiagnosisKeywords']) {
                const diag = field(root, key);
                if (diag && obj[key]) {
                    diag.value = Array.isArray(obj[key]) ? obj[key].join('，') : String(obj[key]);
                }
            }
            const mode = field(root, 'diagnosisMode');
            if (mode && obj.diagnosisMode === 'ANY') {
                mode.value = 'ANY';
            }
            const deceased = field(root, 'onlyDeceased');
            if (deceased) deceased.checked = obj.onlyDeceased === true;

            const extras = {};
            Object.keys(obj).forEach(function (k) {
                if (!KNOWN[k]) extras[k] = obj[k];
            });
            const text = Object.keys(extras).length
                ? JSON.stringify(extras, null, 2)
                : '';
            if (extraEl) extraEl.value = text;
            return text;
        }

        /**
         * 读取表单为条件对象。
         * @throws {Error} 高级条件不是合法 JSON 对象时抛出，文案可直接展示
         */
        function collect(root, extraEl) {
            const out = {};
            const extraText = extraEl ? trim(extraEl.value) : '';
            if (extraText) {
                let extra;
                try {
                    extra = JSON.parse(extraText);
                } catch (e) {
                    throw new Error('高级条件不是合法 JSON：' + e.message);
                }
                if (!extra || typeof extra !== 'object' || Array.isArray(extra)) {
                    throw new Error('高级条件必须是 JSON 对象，例如 {"apache2Min":12}');
                }
                Object.keys(extra).forEach(function (k) {
                    if (!KNOWN[k]) out[k] = extra[k];
                });
            }

            const diags = splitDiags(field(root, 'diagnosisKeywords')
                ? field(root, 'diagnosisKeywords').value : '');
            if (diags.length) {
                out.diagnosisKeywords = diags;
                if (diags.length > 1) {
                    const mode = field(root, 'diagnosisMode');
                    out.diagnosisMode = mode && mode.value === 'ANY' ? 'ANY' : 'ALL';
                }
            }

            const excluded = splitDiags(field(root, 'excludedDiagnosisKeywords')?.value);
            if (excluded.length) out.excludedDiagnosisKeywords = excluded;
            const drug = field(root, 'drugKeyword');
            if (drug && trim(drug.value)) out.drugKeyword = trim(drug.value);

            NUMBER_KEYS.forEach(function (k) {
                const el = field(root, k);
                if (!el || trim(el.value) === '') return;
                const n = Number(el.value);
                if (!isFinite(n)) {
                    throw new Error('「' + (el.getAttribute('data-label') || k)
                        + '」必须是数字');
                }
                out[k] = n;
            });
            DATE_KEYS.forEach(function (k) {
                const el = field(root, k);
                if (el && trim(el.value)) out[k] = trim(el.value);
            });
            const deceased = field(root, 'onlyDeceased');
            if (deceased && deceased.checked) out.onlyDeceased = true;
            return out;
        }

        function isEmpty(obj) {
            return !obj || Object.keys(obj).length === 0;
        }

        return { collect: collect, set: set, reset: reset, isEmpty: isEmpty };
    })();

    /**
     * 从课题说明里只读解析立题三项。
     *
     * <p>旧路径把三项拼成「【主终点】X　【证据层级】Y　【不做】Z」写进
     * description。解析它只是为了让升级前就推过说明的课题不至于显示成未完成；
     * 解析结果<b>不回写、不作为落库依据</b>——它是一句概括，缺项时无法区分
     * 「没做」和「做了但没写」，真正确认必须写 research_project_step。
     *
     * <p>缺任一项返回 null：三项是一组判据，凑不齐就不算完成，也不能拿
     * 半句话去回填三个输入框。
     *
     * <p>放在 app.js 而不是工作台：列表页也要用同一条判据。
     * 两处各复制一份，改了一边忘了另一边，就会出现「列表说 3/5、工作台说 2/5」。
     */
    CCR.picoFromDescription = function (desc) {
        if (!desc) return null;
        // 分隔符是全角空格 U+3000，但 JS 的 \s 已含它；这里不写死分隔符，
        // 半角空格/换行也能解析，避免手工改过描述的课题解析不出来。
        const m = /【主终点】([\s\S]*?)【证据层级】([\s\S]*?)【不做】([\s\S]*)/.exec(String(desc));
        if (!m) return null;
        const outcome = m[1].trim();
        const level = m[2].trim();
        const avoid = m[3].trim();
        if (!outcome || !level || !avoid) return null;
        return { outcome: outcome, level: level, avoid: avoid };
    };

    /**
     * 研究流程的固定顺序（七步）。判据只认这七个键，分母恒为 7。
     *
     * <p><b>为什么是七步而不是五步：</b>原五步（立题/定队列/定变量/出表/出包）
     * 只管「数据怎么变成表」，把「问题新在哪」和「结论长什么样」漏在外面。
     * 补上 {@code literature}（前）与 {@code fig}（后）之后，链条才闭合到
     * 「能支撑一篇文章」。顺序与后端 {@code ProjectService.STEP_KEYS} 逐字一致。
     */
    CCR.STEP_ORDER = ['literature', 'pico', 'cohort', 'vars', 'table', 'fig', 'pack'];

    /**
     * 步骤键 → 中文名。
     *
     * <p>里程碑提示里只有步骤键（{@code plan_date} 存在
     * {@code research_project_step.step_key}），而人要看的是「立题」。
     * 放在这里而不是各页面各写一份：三处（工作台、课题列表、通知正文）
     * 各写一份就一定会有一处把「定队列」写成「建队列」。
     */
    CCR.STEP_NAME = {
        literature: '查阅文献',
        pico: '明确研究问题',
        cohort: '筛选患者',
        vars: '选择研究变量',
        table: '生成基线表',
        fig: '绘制图表',
        pack: '导出研究包'
    };

    /** 步骤键取中文名；未知键原样返回（宁可露出键名，也不要显示成空白） */
    CCR.stepName = function (key) {
        if (!key) return '';
        return CCR.STEP_NAME[key] || String(key);
    };

    /**
     * 步骤键 → 序号（从 1 开始）。未知键返回 0。
     *
     * <p>各处文案里的「继续第 3 步」必须调它，不能写死数字：分母从五步改成七步时，
     * 写死的数字全部错位一格，而页面看起来仍然「有依据」——这类错没人会主动发现。
     */
    CCR.stepNo = function (key) {
        const i = CCR.STEP_ORDER.indexOf(key);
        return i < 0 ? 0 : i + 1;
    };

    /** 下一步的步骤键；已是最后一步或未知时返回空串。 */
    CCR.nextStepKey = function (key) {
        const i = CCR.STEP_ORDER.indexOf(key);
        return (i < 0 || i >= CCR.STEP_ORDER.length - 1) ? '' : CCR.STEP_ORDER[i + 1];
    };

    /**
     * 七步完成度的<b>唯一实现</b>。工作台与课题列表页都调它。
     *
     * <p><b>为什么不放后端算：</b>步骤判据不是「有没有行」这么简单——
     * pico 要三项内容齐、cohort 要看队列快照人数，SQL 的 COUNT(*) 数不出来。
     * 后端若再数一遍，就是两套判据，迟早出现列表 2/7、工作台 3/7。
     * 所以后端只给原始信号 {@code stepKeys}，判定留在这里。
     *
     * <p><b>新增两步的判据刻意保守：</b>{@code literature} 与 {@code fig}
     * 只认服务器上的证据行（人工确认），<b>不</b>回落本机标记、也不看「页面访问过没有」。
     * 理由是这两件事没有可自动核验的信号：看过文献不等于读过关键那三篇，
     * 出过图不等于图能放进论文。既然无法复核，宁可不给它们「自动点亮」的路径——
     * 否则又是「点一下就算做完」，正是这次要消灭的东西。
     *
     * <p>逐条：
     * <ul>
     *   <li>literature / fig：有证据行 → 完成</li>
     *   <li>pico：有证据行 → 完成；否则看说明里的旧串（只读兼容）；否则看本机标记</li>
     *   <li>cohort：有队列快照就以 {@code cohortSize > 0} 为准（0 例不算开得了课题），
     *       没快照才回落本机标记</li>
     *   <li>vars / table / pack：有证据行 → 完成；否则回落本机标记（老用户进度不凭空清零）</li>
     * </ul>
     *
     * @param proj     课题行（至少含 description / cohortSize，可为空对象）
     * @param stepKeys 服务端已有的步骤键数组；degraded 时传空数组
     * @param state    本机草稿 {done:{...}}；列表页没有草稿，传 null
     * @return {done: 已完成数, total: 7, keys: 已完成的键（按流程顺序）}
     */
    CCR.stepProgress = function (proj, stepKeys, state) {
        const p = proj || {};
        const keys = Array.isArray(stepKeys) ? stepKeys : [];
        const done = (state && state.done) || {};
        const has = function (k) { return keys.indexOf(k) > -1; };

        const out = [];
        if (has('literature')) {
            out.push('literature');
        }
        if (has('pico') || CCR.picoFromDescription(p.description) || done.pico === true) {
            out.push('pico');
        }
        // cohort 不与本机标记做「或」：队列快照存在时它就是唯一判据，
        // 否则「已存 0 例」会被一次人工勾选翻成完成——那是个结论，不是可开工的队列。
        const cohort = typeof p.cohortSize === 'number'
            ? p.cohortSize > 0
            : done.cohort === true;
        if (cohort) out.push('cohort');
        ['vars', 'table'].forEach(function (k) {
            if (has(k) || done[k] === true) out.push(k);
        });
        // 出图：只认服务器证据行，不给本机标记的「或」。
        // 与 literature 同理——「出过一张图」与「这张图能进论文」之间没有可自动核对的关系。
        if (has('fig')) {
            out.push('fig');
        }
        if (has('pack') || done.pack === true) {
            out.push('pack');
        }
        return { done: out.length, total: CCR.STEP_ORDER.length, keys: out };
    };

    /**
     * 课题上下文：全站<b>唯一</b>的「我现在在给哪个课题干活」读取点。
     *
     * <p><b>为什么必须集中在一处：</b>改造前每个下游页各自读 `?filter=`，
     * 队列页筛完人再跳过去，条件就断了——读者被要求每个页面重说一遍「算哪批人」。
     * 而课题表里其实存着 `cohort_filter` / `cohort_size`（队列页写回的快照）。
     * 一旦把这套读取逻辑复制到四页，就会出现「基线表按快照算、图表按全库算」，
     * 两边各自看都对，合起来是错的。故只在这里实现一次。
     *
     * <p><b>优先级（唯一口径）：</b>
     * <ol>
     *   <li>URL 的 {@code filter}：显式条件压过快照——用户刚从队列页带着条件过来，
     *       他要算的就是这一组，不能被课题里存的旧快照顶掉；</li>
     *   <li>URL 的 {@code scope=all}：用户明确要看全库，忽略快照，但保留课题编码
     *       （「回工作台」「记下这一步」仍要知道是哪个课题）；</li>
     *   <li>课题快照 {@code cohortFilter}；</li>
     *   <li>都没有 → 空条件（= 全库）。</li>
     * </ol>
     *
     * <p><b>失败不能抛：</b>课题表未建、课题被删、后端降级时，页面必须照常
     * 打开成原来的独立工具。异常向上抛的结果是整页白屏——那是把「上下文缺一块」
     * 升级成「页面坏了」。
     */
    /**
     * 「下一步」条：每个环节页面向前的唯一出口。
     *
     * <p><b>为什么要有它：</b>改造前各页的出口是「回工作台，继续第 N 步」，
     * 一个回退式文案。它在逻辑上正确（下一步的入口确实在工作台），
     * 但在体验上把「前进」写成了「回去」——用户做完表之后得到的第一句提示
     * 是「回去」，于是很自然地以为这一轮到此结束。
     * 真实的链路应该是：在这一页做完 → 这一页直接告诉你下一步去哪、做什么。
     *
     * <p><b>三种状态必须分开写，不能都叫「下一步」：</b>
     * <ol>
     *   <li>没有课题编码：不渲染。这时页面是独立工具，硬塞一个「下一步」
     *       等于凭空造出一个不存在的课题上下文；</li>
     *   <li>有课题且本步已完成：给出下一步的<b>具体页面与理由</b>；</li>
     *   <li>有课题但本步未完成：先说「当前这步还没记下」，再给下一步——
     *       否则用户会跳过必做的一步，而工作台显示 3/7 却不知道为什么。</li>
     * </ol>
     *
     * <p><b>为什么不查后端确认完成状态：</b>本页刚做的动作（存队列、记表、出包）
     * 是不是成功，页面自己最清楚；再发一次请求既慢又会与刚才的返回打架。
     * 完成状态由调用方用自己的判据传进来（{@code done}），这正是各页已有的信息。
     *
     * @param {Object} opt
     *   - slot       挂载容器（DOM 元素），为空时静默返回
     *   - code       课题编码；为空时不渲染
     *   - stepKey    当前页对应的步骤键（用于取下一步）
     *   - done       当前步是否已成立（boolean 或 undefined=未知）
     *   - note       当前步的补充说明（如「已存 1,807 例」）
     * @return {Element|null} 生成的容器
     */
    CCR.nextStepBar = function (opt) {
        const o = opt || {};
        const slot = o.slot;
        if (!slot || !o.code) {
            return null;
        }
        slot.innerHTML = '';
        const nextKey = CCR.nextStepKey(o.stepKey);
        const curName = CCR.stepName(o.stepKey);

        // 进入工具页本身不能确认步骤已完成。
        if (o.done !== true) {
            const box = document.createElement('div');
            box.className = 'card next-step is-pending';
            box.innerHTML = '<div class="ns-h">第 ' + CCR.stepNo(o.stepKey) + ' 步 · ' + CCR.escape(curName) + '</div>' +
                '<div class="ns-b">' + CCR.escape(o.note || '完成本页操作后，回到课题工作台核对进度并继续。') + '</div>';
            const link = document.createElement('a');
            link.className = 'btn btn-sm';
            link.href = '/app/workspace?code=' + encodeURIComponent(o.code) + '&step=' + encodeURIComponent(o.stepKey);
            link.textContent = '返回课题工作台';
            box.appendChild(link);
            slot.appendChild(box);
            return box;
        }

        // 最后一步（出包）之后没有下一步：此时的正确指引是回工作台确认整条链路，
        // 硬编一个「下一步」会指向空的 /app/。
        if (!nextKey) {
            const wrap = document.createElement('div');
            wrap.className = 'card next-step';
            wrap.innerHTML = '<div class="ns-h">' + CCR.escape(curName) + '已完成</div>'
                + '<div class="ns-b">回到工作台，检查七个步骤是否都已完成，'
                + '核对研究包内容后再交付。</div>';
            const a = document.createElement('a');
            a.className = 'btn btn-sm';
            a.href = '/app/workspace?code=' + encodeURIComponent(o.code);
            a.textContent = '返回课题工作台';
            wrap.appendChild(a);
            slot.appendChild(wrap);
            return wrap;
        }

        const tgt = (CCR.STEP_TARGET || {})[nextKey] || {};
        const no = CCR.stepNo(nextKey);
        const wrap = document.createElement('div');
        wrap.className = 'card next-step';
        const head = '<span class="ns-ok">' + CCR.escape(curName) + '已记下</span>';
        wrap.innerHTML = '<div class="ns-h">' + head + '，下一步：第 ' + no + ' 步「'
            + CCR.escape(CCR.stepName(nextKey)) + '」</div>'
            + '<div class="ns-b">' + CCR.escape(tgt.why || '') + '</div>'
            + (o.note ? '<div class="ns-note">' + CCR.escape(o.note) + '</div>' : '');

        if (tgt.href) {
            const a = document.createElement('a');
            a.className = 'btn btn-primary btn-sm';
            a.href = tgt.href + '?code=' + encodeURIComponent(o.code);
            a.textContent = tgt.cta || ('去第 ' + no + ' 步');
            wrap.appendChild(a);
        }
        const back = document.createElement('a');
        back.className = 'btn btn-sm';
        back.href = '/app/workspace?code=' + encodeURIComponent(o.code);
        back.textContent = '回工作台';
        wrap.appendChild(back);

        slot.appendChild(wrap);
        return wrap;
    };

    /**
     * 步骤键 → 该步落在哪个页面、为什么是它。
     *
     * <p>与 {@code workspace.html} 的 {@code STEPS[].href/cta} 同源含义，
     * 但不共用常量：工作台要渲染「问什么、三条判据」，这里只要一句去向理由。
     * 两处若分叉，守卫（{@code StepCaliberConsistencyTest}）会报出来。
     */
    CCR.STEP_TARGET = {
        literature: { href: '/app/literature', cta: '查找相关文献',
            why: '先看看已有研究回答了哪些问题。' },
        pico: { href: '', cta: '在工作台填写',
            why: '写清主要观察指标、证据层级和研究范围。' },
        cohort: { href: '/app/cohort', cta: '筛选并保存患者',
            why: '筛选符合研究条件的患者，核对人数并保存到课题。' },
        vars: { href: '/app/variables', cta: '选择研究变量',
            why: '选择要分析的指标，查看有多少记录可用。' },
        table: { href: '/app/baseline', cta: '生成基线表',
            why: '查看这组患者的基本情况，核对样本量和缺失数。' },
        fig: { href: '/app/charts', cta: '绘制科研图表',
            why: '选择适合的图表，检查样本量、图例和单位。' },
        pack: { href: '/app/pack', cta: '查看并生成研究包',
            why: '核对课题和数据范围，生成研究包并下载。' }
    };

    CCR.cohortUnit = function (filter) {
        if (typeof filter === 'string' && filter.trim()) {
            try { filter = JSON.parse(filter); } catch { return '条记录'; }
        }
        if (filter?.analysisUnit === 'patient') return '位患者';
        if (filter?.analysisUnit === 'admission') return '次住院';
        return '条停留';
    };

    CCR.ctx = (function () {
        'use strict';

        /** URL 参数快照。setScope / dropFilter 会就地改写它，不重新加载页面。 */
        var params = { code: '', filter: '', all: false };

        /**
         * 当前上下文。字段名是页面依赖的契约：
         * code 课题编码（空串=独立工具）、name 课题名、filter 实际生效的条件、
         * size 快照例数（null=没有快照）、topics 所属主题、filterFrom 条件来源
         * （'url' | 'project' | ''）、scope 'cohort' | 'all'、error 读取失败原因。
         */
        var state = {
            code: '', name: '', filter: '', size: null, topics: [],
            // updatedAt 是「课题最后一次被修改」，不是「队列条件存档时刻」：
            // 表里没有后者这一列，字段名若叫 snapshotAt 迟早会被当成后者用。
            filterFrom: '', scope: 'all', error: null, updatedAt: '',
            /**
             * 课题绑定队列时所用的派生批次（research_project.snapshot_batch）。
             * 空串 = 没有记录（032 之前的课题），<b>不是</b>「不分批次」。
             * 页面必须把这个区别说出来：建库、出表、出图都按它取数，
             * 没记批次时它们各自退回「当前批次」，那是一批可能已经不同的人。
             */
            snapshotBatch: '',
            /** 课题快照里的条件（与 state.filter 分开存：切到全库时它不能丢） */
            projectFilter: ''
        };

        /** load() 只打一次接口：四个调用点（页头、条件区、回工作台按钮）共用一次往返。 */
        var loading = null;

        function readParams() {
            var sp = null;
            try {
                sp = new URLSearchParams(location.search);
            } catch (e) {
                sp = null;      // 极旧浏览器或被禁用的环境下退化成「没有参数」
            }
            return {
                code: sp ? (sp.get('code') || '') : '',
                filter: sp ? (sp.get('filter') || '') : '',
                all: sp ? ((sp.get('scope') || '') === 'all') : false
            };
        }

        /**
         * 重算「实际该用哪一组条件」。优先级见上方注释，只在这里实现一次。
         */
        function recompute() {
            state.filterFrom = '';
            if (params.filter) {
                state.filter = params.filter;
                state.filterFrom = 'url';
            } else if (params.all) {
                // 显式要看全库：快照不参与，但不过滤掉它（「改回队列」要用）
                state.filter = '';
            } else if (state.projectFilter) {
                state.filter = state.projectFilter;
                state.filterFrom = 'project';
            } else {
                state.filter = '';
            }
            // scope 是「这次算出来的口径」，不是用户意图：有条件就是队列口径。
            // 让页面只认这一个字段，避免各页自己判断 filter 空不空。
            state.scope = state.filter ? 'cohort' : 'all';
        }

        /**
         * 有没有可用的队列快照。
         *
         * <p>判据是<b>条件原文非空</b>，不是 {@code cohortSize > 0}：后端用
         * {@code cohortFilter = null} 表示「这个课题没绑过队列」。若拿人数当判据，
         * 一条「有大小、无条件」的不一致记录会让口径条写着「分母是本课题队列 523 例」，
         * 而查询实际按全库跑——这是最难发现的一种谎报。
         */
        function hasSnapshot() {
            return !!state.projectFilter;
        }

        /** 把数字字段宽松地读成 number | null（后端可能给字符串或空串）。 */
        function numOrNull(v) {
            if (v === null || v === undefined || v === '') {
                return null;
            }
            var n = Number(v);
            return isFinite(n) ? n : null;
        }

        // 保存全部停留时，筛选条件是空对象。必须同时有正数规模才认作已存队列。
        function snapshotHasCondition(raw, size) {
            if (!raw) return false;
            const text = String(raw).replace(/\s+/g, '');
            return text !== 'null' && (text !== '{}' || size > 0);
        }

        async function doLoad() {
            params = readParams();
            state.code = params.code;
            state.name = '';
            state.projectFilter = '';
            state.size = null;
            state.topics = [];
            state.updatedAt = '';
            state.snapshotBatch = '';
            state.error = null;

            if (params.code) {
                try {
                    var d = await CCR.api('/api/projects/' + encodeURIComponent(params.code));
                    // 后端把「课题表未建」这类失败放在 200 的 error 字段里：
                    // 不查这一下，页面会拿着一张空快照继续走，而用户以为条件还在。
                    if (d && d.error) {
                        throw new Error(d.error);
                    }
                    var p = d || {};
                    var f = p.cohortFilter;
                    // 契约里它是字符串，但后端若直接序列化了 Map 也要能接
                    if (f && typeof f === 'object') {
                        f = JSON.stringify(f);
                    }
                    state.name = p.projectName || p.name || '';
                    state.size = numOrNull(p.cohortSize);
                    state.projectFilter = snapshotHasCondition(f, state.size) ? String(f) : '';
                    state.topics = Array.isArray(p.topics) ? p.topics : [];
                    // 课题最后一次被修改的时刻（updateTime，可能为 null）。
                    // **故意只认 updateTime，不探测 cohortUpdatedAt 之类**：
                    // 课题表里没有「队列条件存档时刻」这一列，只有通用的
                    // update_time，改标题、改阶段都会刷新它。用一个听起来更准
                    // 的名字包装它，页面就会写出「队列条件存于 11-09」这种没有
                    // 依据的话——那个时间完全可能来自前一天改了标题，而这句话
                    // 正是论文方法学要引用的那种。
                    // 它仍值得显示：与数据集建库时间并排看，能解释最常见的
                    // 分叉成因——「课题条件是昨天改的、数据集是上月建的」。
                    // 可用的时间线索，不能冒充成条件的确切存档时刻。
                    state.updatedAt = p.updateTime ? String(p.updateTime) : '';
                    // 批次照实取，空就是空：调用方据此判断「要不要说这是一次退让」
                    state.snapshotBatch = p.snapshotBatch ? String(p.snapshotBatch) : '';
                } catch (e) {
                    // 不抛：课题上下文缺一块，页面仍要能用（退化成独立工具）
                    state.error = (e && (e.detail || e.message)) || '课题信息读取失败';
                }
            }
            recompute();
            return get();
        }

        /** 拉一次上下文（并发调用共用同一次请求）。 */
        function load() {
            if (!loading) {
                loading = doLoad();
            }
            return loading;
        }

        /** 读当前上下文（浅拷贝：页面改不到内部状态）。 */
        function get() {
            return {
                code: state.code,
                name: state.name,
                filter: state.filter,
                size: state.size,
                topics: state.topics.slice(),
                filterFrom: state.filterFrom,
                scope: state.scope,
                error: state.error,
                // 字段名与含义一致：课题最后修改时间，不是队列条件存档时刻。
                updatedAt: state.updatedAt,
                snapshotBatch: state.snapshotBatch
            };
        }

        /** 实际该用的 filter 字符串。调用前须先 await load()。 */
        function effectiveFilter() {
            return state.filter;
        }

        /**
         * 本次请求该带的课题编码：<b>只在「条件来自课题快照」时返回 code</b>，
         * 其余情形返回空串。
         *
         * <p><b>为什么不能总是带：</b>后端把 {@code projectCode} 理解为
         * 「按该课题的快照取数」，其中包含它绑定时所用的<b>派生批次</b>
         * （同一个 SOFA≥8 的条件在不同批次上能筛出不同的人）。
         * 若条件是用户在队列页临时改的（{@code filterFrom='url'}）、
         * 或用户明确要看全库（{@code scope=all}），却仍带上课题编码，
         * 后端就会拿这个课题的批次去筛<b>另一组条件</b>——
         * 条件来自一处、批次来自另一处，得出的既不是课题队列，也不是全库，
         * 而页面上它会分别显示成两者之一。
         *
         * <p>故这个判断只能有一处实现。各页自己判 {@code filterFrom} 的后果是
         * 「一页判对了、另一页没判」，而这种错在页面上完全看不出来。
         */
        function scopeProjectCode() {
            return state.filterFrom === 'project' ? state.code : '';
        }

        /**
         * 就地切换口径（全库 ⇄ 课题队列），不整页 reload。
         *
         * <p>用 history.replaceState 而不是给 URL 追加一个「重载后仍然生效」的
         * 跳转：刷新之后用户应当回到同一个口径，而整页 reload 会让四页各自
         * 重新跑一遍取数、滚动位置也丢。
         *
         * @param {'all'|'cohort'} kind 目标口径
         * @returns {string} 切换后实际生效的 filter（页面拿它重新查询）
         */
        function setScope(kind) {
            var wantAll = kind === 'all';
            var url = null;
            try {
                url = new URL(location.href);
            } catch (e) {
                url = null;
            }
            if (url) {
                if (wantAll) {
                    url.searchParams.set('scope', 'all');
                } else {
                    url.searchParams.delete('scope');
                }
                try {
                    history.replaceState(null, '', url.pathname + url.search + url.hash);
                } catch (e2) {
                    // file:// 或受限环境：URL 改不动，本次会话内仍然按新口径算
                }
            }
            params = readParams();
            // readParams 读的是改写后的 URL；改写失败时以本次意图为准
            params.all = wantAll;
            recompute();
            return state.filter;
        }

        /**
         * 丢掉 URL 带来的显式条件，回到课题快照（或全库）。
         *
         * <p>「URL 条件压过快照」是判断题的正确答案，但用户可能想反悔：
         * 带着队列页的条件进来，看两眼又想按课题账号里存的快照算。
         * 没有这个出口，他只能手动去改地址栏。
         */
        function dropFilterParam() {
            var url = null;
            try {
                url = new URL(location.href);
            } catch (e) {
                url = null;
            }
            if (url) {
                url.searchParams.delete('filter');
                try {
                    history.replaceState(null, '', url.pathname + url.search + url.hash);
                } catch (e2) {
                    // 同上：改不动也不影响本次会话
                }
            }
            params = readParams();
            params.filter = '';
            recompute();
            return state.filter;
        }

        function barBtn(scope, label, title) {
            return '<button class="link-btn" type="button" data-ctx-scope="' + scope + '"' +
                (title ? ' title="' + CCR.escape(title) + '"' : '') + '>' + label + '</button>';
        }

        /**
         * 口径条 HTML。
         *
         * <p>这一条要回答的唯一问题：<b>这批人是哪来的</b>。四种情形都必须
         * 各自说清，因为它们的后果完全不同：
         * <ul>
         *   <li>按课题快照算 —— 分母是课题里那 523 例，可与论文方法学对齐</li>
         *   <li>课题在，但按全库算 —— 数字与课题快照对不上，必须当场说明</li>
         *   <li>课题在，但没绑过队列 —— 用户以为有分母，实际没有，要指路去筛</li>
         *   <li>没有课题 —— 独立工具，不显示（凭空出现一个空课题比不显示更糟）</li>
         * </ul>
         *
         * @returns {string} HTML；空串表示这一页不该显示口径条
         */
        function barHtml() {
            if (!state.code) {
                return '';          // 独立工具：保持现状，不显示
            }

            var nm = state.name ? CCR.escape(state.name) : CCR.escape(state.code);
            var queueHref = '/app/cohort?code=' + encodeURIComponent(state.code);
            const updated = state.updatedAt ? ' title="课题最后修改时间 ' + CCR.escape(CCR.time(state.updatedAt)) + '"' : '';
            const heading = '<span class="lead-label">当前课题</span><b' + updated + '>' + nm + '</b>';
            const size = state.size == null ? '规模未知' : CCR.n(state.size) + ' ' + CCR.cohortUnit(state.projectFilter);
            const screen = '<a class="link-btn" href="' + queueHref + '">筛选患者</a>';

            if (state.filterFrom === 'url') {
                return heading + '<span>' + (state.error ? '课题读取失败，' : '') + '本次使用临时筛选条件</span>' +
                    '<button class="link-btn" type="button" data-ctx-dropfilter="1">' +
                    (hasSnapshot() ? '改用课题队列' : '切回全库') + '</button>';
            }
            if (state.error) {
                return heading + '<span>课题读取失败，当前按全库计算。</span>' + screen;
            }
            if (!hasSnapshot()) {
                return heading + '<span>尚未保存队列，当前按全库计算。</span>' + screen;
            }
            if (state.filterFrom === 'project') {
                const all = state.projectFilter.replace(/\s+/g, '') === '{}';
                return heading + '<span>· 已保存 ' + (all ? '全部 ICU 停留（' + size + '）' : size) + '</span>' +
                    barBtn('all', '切回全库', '临时查看全库数据，保留课题中已保存的筛选条件');
            }
            return heading + '<span>当前按全库计算 · 课题已保存 ' + size + '</span>' +
                barBtn('cohort', '改回队列', '用课题里保存的条件重新计算');
        }

        /**
         * 把口径条挂到页头，并绑好切换行为。
         *
         * <p>与 barHtml 分开是因为「渲染」和「绑事件」必须成对：只给 HTML 的话，
         * 四个页面要各自写一遍绑定，而漏绑的表现是按钮点下去没反应——
         * 用户会以为「切回全库」坏了。
         *
         * @param slot  容器元素（各页页头那一处）
         * @param opts  {rerun(filter)：切换数据范围后重新查询的回调}
         */
        function mountBar(slot, opts) {
            if (!slot) {
                return '';
            }
            var o = opts || {};
            var html = barHtml();
            slot.innerHTML = html;
            slot.hidden = !html;
            if (!html) {
                return '';
            }
            var rerun = typeof o.rerun === 'function' ? o.rerun : null;

            Array.prototype.forEach.call(slot.querySelectorAll('[data-ctx-scope]'), function (b) {
                b.addEventListener('click', function () {
                    setScope(b.getAttribute('data-ctx-scope'));
                    // 先重画口径条：按钮文案与数字都随口径变了，
                    // 只重查不重画的话，界面上会说「按全库算」而表格已经换了一批人。
                    mountBar(slot, o);
                    if (rerun) {
                        rerun(state.filter);
                    }
                });
            });

            Array.prototype.forEach.call(slot.querySelectorAll('[data-ctx-dropfilter]'), function (b) {
                b.addEventListener('click', function () {
                    dropFilterParam();
                    mountBar(slot, o);
                    if (rerun) {
                        rerun(state.filter);
                    }
                });
            });

            return html;
        }

        return {
            load: load,
            get: get,
            effectiveFilter: effectiveFilter,
            scopeProjectCode: scopeProjectCode,
            setScope: setScope,
            dropFilterParam: dropFilterParam,
            barHtml: barHtml,
            mountBar: mountBar,
            get scope() {
                return state.scope;
            }
        };
    })();

    window.CCR = CCR;
})();
