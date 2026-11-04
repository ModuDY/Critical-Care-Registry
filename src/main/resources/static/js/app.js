/* 共享工具：鉴权跳转、数据加载、骨架渲染、占位标识 */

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

    /** 渲染左侧导航 + 用户区，返回当前会话 */
    CCR.shell = async function (activeKey) {
        const session = await CCR.api('/api/auth/status');

        const nav = [
            ['dashboard', '数据概览'],
            ['cohort', '队列检索'],
            ['datasets', '数据集'],
            ['variables', '变量字典'],
            ['projects', '科研课题'],
            ['etl', 'ETL 任务'],
            ['quality', '数据质量'],
            ['settings', '系统设置']
        ];

        const side = document.createElement('aside');
        side.className = 'side';
        side.innerHTML =
            '<div class="side-brand">重症科研数据平台</div>' +
            '<nav class="side-nav">' +
            nav.map(function (n) {
                const active = n[0] === activeKey ? ' active' : '';
                return '<a class="' + active.trim() + '" href="/app/' + n[0] + '">' +
                    '<i class="dot"></i>' + n[1] + '</a>';
            }).join('') +
            '</nav>' +
            '<div class="side-user">' +
            '<span class="who">' + session.displayName + '（' + CCR.roleName(session.role) + '）</span>' +
            '<button class="link-btn" id="logout">退出登录</button>' +
            '</div>';

        // 必须插入 .shell 容器内部，而不是 body.firstChild：
        // 页面的 flex 横向布局由 .shell 承担，插到 .shell 外面会让侧栏与内容上下堆叠。
        var shell = document.querySelector('.shell');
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

    /** 占位数据提示条：绝不让人把演示数据误当真实结果 */
    CCR.placeholderNotice = function (text) {
        const d = document.createElement('div');
        d.className = 'notice';
        d.innerHTML = '<span>●</span><span><b>演示数据</b>　' +
            (text || '当前页面尚未接入真实数据，仅用于流程验证。') + '</span>';
        return d;
    };

    /**
     * 数据加载失败提示：接口返回了 error 字段时使用。
     * <p>与 placeholderNotice 的区别：那是「数据是演的」，这是「数据没上来」。
     * 两者必须看起来不一样，否则用户会把「连不上库」误读成「还在用假数据」。
     */
    CCR.errorNotice = function (text) {
        const d = document.createElement('div');
        d.className = 'notice';
        d.style.cssText = 'border-color:var(--red,#C0392B);background:#FEF0EE;color:#A93226;';
        d.innerHTML = '<span>✕</span><span><b>加载失败</b>　' + CCR.escape(text) + '</span>';
        return d;
    };

    /**
     * 数据降质/口径说明提示：接口返回了 degraded:true 或 note 字段时使用。
     * <p>用于「数据是真数据，但不全/口径需要说明」的情况，
     * 例如某张事实表尚未装载、某规则的分母口径特殊。
     */
    CCR.warnNotice = function (text) {
        const d = document.createElement('div');
        d.className = 'notice';
        d.innerHTML = '<span>◈</span><span><b>说明</b>　' + CCR.escape(text) + '</span>';
        return d;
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

    window.CCR = CCR;
})();
