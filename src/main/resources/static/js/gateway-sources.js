(function () {
    'use strict';
    var CATALOG = [], DS_ROWS = [], DS_CUR = null;
    var $ = function (id) { return document.getElementById(id); };

    function dsNotice(text, kind) {
        var slot = $('dsNotice');
        slot.innerHTML = '';
        if (!text) return;
        var d = document.createElement('div');
        d.className = 'notice n-' + (kind || 'warn');
        d.innerHTML = '<span class="k">' + (kind === 'bad' ? '不可用' : '说明') +
            '</span><span class="b">' + CCR.escape(text) + '</span>';
        slot.appendChild(d);
    }

    function typeOf(t) {
        return CATALOG.filter(function (c) { return c.type === t; })[0] || null;
    }

    function dsBody() {
        return {
            dsCode: DS_CUR ? DS_CUR.dsCode : '',
            dsName: $('dName').value.trim(),
            dbType: $('dType').value,
            dbRole: $('dRole').value,
            host: $('dHost').value.trim(),
            port: $('dPort').value || null,
            dbName: $('dDb').value.trim(),
            schemaName: $('dSchema').value.trim(),
            username: $('dUser').value.trim(),
            passwordMask: $('dPwd').value.trim(),
            driverClass: $('dDriver').value.trim(),
            jdbcUrl: $('dUrl').value.trim(),
            extraParams: $('dParams').value.trim(),
            connTimeoutMs: $('dTimeout').value || 10000,
            poolMax: $('dPoolMax').value || 8,
            poolMin: $('dPoolMin').value || 1,
            enabled: $('dEnabled').checked,
            isDefault: $('dDefault').checked,
            remark: $('dRemark').value.trim()
        };
    }

    function renderExample(type) {
        var t = typeOf(type);
        var slot = $('dsExample');
        if (!t) {
            slot.innerHTML = '<div class="empty empty-tight">选择数据库类型后，' +
                '这里显示驱动类、连接串示例与现场注意事项。</div>';
            return;
        }
        // 可用性徽标必须排在最前面：下面的驱动类与示例串看上去都很像样，
        // 而「这个类型现在根本连不上」这件事只在这一行里。
        // 不标出来的后果是现场按示例配完、保存成功、以为接好了，
        // 直到真正要用它抽数的那天启动日志里出现 ClassNotFoundException。
        var badge = t.runtimeSupported
            ? '<div class="ds-ex-badge ok">驱动已预装</div>'
            : '<div class="ds-ex-badge off">当前驱动未预装</div>' +
              '<div class="ds-ex-miss">' + CCR.escape(t.runtimeNote || '') + '</div>';
        slot.innerHTML = badge +
            '<div class="ds-ex-label">驱动类</div>' +
            '<pre class="ds-ex-code">' + CCR.escape(t.driverClass) + '</pre>' +
            '<div class="ds-ex-label">连接串示例</div>' +
            '<pre class="ds-ex-code">' + CCR.escape(t.urlExample) + '</pre>' +
            '<div class="ds-ex-label">URL 模板</div>' +
            '<pre class="ds-ex-code">' + CCR.escape(t.urlTemplate) + '</pre>' +
            '<div class="ds-ex-label">依赖坐标 / 默认端口</div>' +
            '<pre class="ds-ex-code">' + CCR.escape(t.dependency) +
            (t.defaultPort ? '\n默认端口 ' + t.defaultPort : '\n无端口概念') + '</pre>' +
            '<div class="ds-ex-label">现场注意</div>' +
            '<ul class="ds-ex-notes">' +
            (t.notes || []).map(function (n) { return '<li>' + CCR.escape(n) + '</li>'; }).join('') +
            '</ul>';
    }

    function onTypeChange(prefill) {
        var t = typeOf($('dType').value);
        if (!t) { renderExample(''); return; }
        renderExample(t.type);
        if (!prefill) return;
        $('dDriver').value = t.driverClass;
        $('dPort').value = t.defaultPort || '';
        if (!$('dUrl').value.trim()) {
            $('dUrl').value = t.urlTemplate;
        }
    }

    $('dType').addEventListener('change', function () { onTypeChange(true); });

    $('dFillUrl').addEventListener('click', function () {
        var t = typeOf($('dType').value);
        if (!t) { dsNotice('先选数据库类型', 'bad'); return; }
        var host = $('dHost').value.trim() || 'HOST';
        var port = $('dPort').value || (t.defaultPort || 'PORT');
        var db = $('dDb').value.trim() || (t.type === 'SQLITE' ? '/data/ccr/source.db' : 'DB');
        var schema = $('dSchema').value.trim() || 'PUBLIC';
        $('dUrl').value = t.urlTemplate
            .replace('{host}', host)
            .replace('{port}', port)
            .replace('{db}', db)
            .replace('{schema}', schema);
    });

    function renderDsTable() {
        var el = $('dsTable');
        if (!DS_ROWS.length) {
            el.innerHTML = '<div class="empty">还没有登记任何数据源。' +
                '先填左侧表单保存一条，例如「HIS 生产库（只读）」。</div>';
            return;
        }
        var h = '<table><thead><tr><th>名称</th><th>类型</th><th>用途</th>' +
            '<th>地址</th><th>账号</th><th>状态</th><th>最近校验</th><th>操作</th>' +
            '</tr></thead><tbody>';
        DS_ROWS.forEach(function (r) {
            var addr = (r.host || '—') + (r.port ? ':' + r.port : '') +
                (r.dbName ? ' / ' + r.dbName : '');
            var on = r.enabled === '1';
            h += '<tr>' +
                '<td><div>' + CCR.escape(r.dsName) + '</div>' +
                '<div class="cell-code">' + CCR.escape(r.dsCode) + '</div></td>' +
                '<td>' + CCR.escape(r.dbLabel || r.dbType) +
                // 台账上直接标「驱动未预装」：扫一眼就该看出
                // 哪几条现在其实连不上库
                (function () {
                    var t = typeOf(r.dbType);
                    return (t && t.runtimeSupported === false)
                        ? ' ' + CCR.tag('驱动未预装', 'gray') : '';
                })() + '</td>' +
                '<td>' + CCR.escape(r.roleLabel || r.dbRole) +
                (r.isDefault === '1' ? ' ' + CCR.tag('默认', 'blue') : '') + '</td>' +
                '<td class="cell-code">' + CCR.escape(addr) + '</td>' +
                '<td class="cell-code">' + CCR.escape(r.username || '—') + '</td>' +
                '<td>' + CCR.tag(on ? '启用' : '停用', on ? 'green' : 'gray') + '</td>' +
                '<td><div class="cell-sub">' + CCR.escape(r.lastCheckTime || '—') + '</div>' +
                '<div class="cell-sub">' + CCR.escape(r.lastCheckResult || '') + '</div></td>' +
                '<td>' +
                '<button class="btn" data-dsedit="' + CCR.escape(r.dsCode) + '" type="button">编辑</button> ' +
                '<button class="btn" data-dsdel="' + CCR.escape(r.dsCode) + '" type="button">删除</button>' +
                '</td></tr>';
        });
        el.innerHTML = h + '</tbody></table>';
    }

    function fillForm(r) {
        DS_CUR = r || null;
        $('dName').value = r ? (r.dsName || '') : '';
        $('dType').value = r ? r.dbType : (CATALOG[0] ? CATALOG[0].type : '');
        $('dRole').value = r ? (r.dbRole || 'SOURCE') : 'SOURCE';
        $('dHost').value = r ? (r.host || '') : '';
        $('dPort').value = r ? (r.port || '') : '';
        $('dDb').value = r ? (r.dbName || '') : '';
        $('dSchema').value = r ? (r.schemaName || '') : '';
        $('dUser').value = r ? (r.username || '') : '';
        $('dPwd').value = r ? (r.passwordMask || '') : '';
        $('dDriver').value = r ? (r.driverClass || '') : '';
        $('dUrl').value = r ? (r.jdbcUrl || '') : '';
        $('dParams').value = r ? (r.extraParams || '') : '';
        $('dTimeout').value = r ? (r.connTimeoutMs || 10000) : 10000;
        $('dPoolMax').value = r ? (r.poolMax || 8) : 8;
        $('dPoolMin').value = r ? (r.poolMin || 1) : 1;
        $('dEnabled').checked = r ? r.enabled === '1' : true;
        $('dDefault').checked = r ? r.isDefault === '1' : false;
        $('dRemark').value = r ? (r.remark || '') : '';
        $('dsEditHint').textContent = r ? ('正在编辑 ' + r.dsCode) : '新配置；编码自动生成';
        $('dSave').textContent = r ? '保存修改' : '保存配置';
        renderExample($('dType').value);
        $('dsCheckSlot').innerHTML = '';
    }

    function renderChecks(res) {
        var slot = $('dsCheckSlot');
        slot.innerHTML = '';
        var box = document.createElement('div');
        box.className = 'notice n-' + (res.level === 'FAIL' ? 'bad' : (res.level === 'WARN' ? 'warn' : 'info'));
        box.innerHTML = '<span class="k">' + (res.level === 'FAIL' ? '未通过'
            : (res.level === 'WARN' ? '有提示' : '通过')) + '</span>' +
            '<span class="b">' + CCR.escape(res.summary) + '</span>';
        slot.appendChild(box);

        var wrap = document.createElement('div');
        wrap.style.padding = '6px 0 0';
        wrap.innerHTML = (res.checks || []).map(function (c) {
            var label = { PASS: '通过', WARN: '提示', FAIL: '不通过' }[c.status] || c.status;
            return '<div class="ds-check-row" data-st="' + CCR.escape(c.status) + '">' +
                '<span class="it">' + CCR.escape(c.item) + '</span>' +
                '<span class="st">' + CCR.escape(label) + '</span>' +
                '<span class="dt">' + CCR.escape(c.detail) + '</span>' +
                '</div>';
        }).join('');
        slot.appendChild(wrap);

        if (res.note) {
            var cap = document.createElement('p');
            cap.className = 'caption';
            cap.textContent = res.note;
            slot.appendChild(cap);
        }
    }

    $('dCheck').addEventListener('click', async function () {
        try {
            var r = await CCR.api('/api/settings/datasources/check', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(dsBody())
            });
            renderChecks(r);
        } catch (e) {
            dsNotice(e.detail || e.message, 'bad');
        }
    });

    $('dReset').addEventListener('click', function () {
        fillForm(null);
        dsNotice('');
    });

    $('dsForm').addEventListener('submit', async function (ev) {
        ev.preventDefault();
        try {
            var r = await CCR.api('/api/settings/datasources', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(dsBody())
            });
            if (!r.ok) {
                dsNotice(r.message, 'bad');
                if (r.checks) renderChecks({ level: 'FAIL', summary: r.message, checks: r.checks });
                return;
            }
            dsNotice(r.message, 'warn');
            await dsLoad();
            document.dispatchEvent(new CustomEvent('gateway:sourcesChanged', {detail:r.dsCode}));
            if (r.dsCode) {
                var saved = DS_ROWS.filter(function (x) { return x.dsCode === r.dsCode; })[0];
                if (saved) fillForm(saved);
            }
        } catch (e) {
            dsNotice(e.detail || e.message, 'bad');
        }
    });

    $('dsTable').addEventListener('click', async function (ev) {
        var b = ev.target.closest('button');
        if (!b) return;
        if (b.getAttribute('data-dsedit')) {
            var code = b.getAttribute('data-dsedit');
            var row = DS_ROWS.filter(function (x) { return x.dsCode === code; })[0];
            if (row) {
                fillForm(row);
                $('dsForm').scrollIntoView({ block: 'nearest', behavior: 'smooth' });
            }
            return;
        }
        if (b.getAttribute('data-dsdel')) {
            var code2 = b.getAttribute('data-dsdel');
            if (!window.confirm('删除配置「' + code2 + '」？\n\n关联的网关通道将无法继续读取该数据源。')) return;
            try {
                var r = await CCR.api('/api/settings/datasources/' + encodeURIComponent(code2),
                    { method: 'DELETE' });
                dsNotice(r.message, r.ok ? 'warn' : 'bad');
                if (r.ok) {
                    if (DS_CUR && DS_CUR.dsCode === code2) fillForm(null);
                    await dsLoad();
                    document.dispatchEvent(new CustomEvent('gateway:sourcesChanged'));
                }
            } catch (e) { dsNotice(e.detail || e.message, 'bad'); }
        }
    });

    async function dsLoad() {
        var d;
        try {
            d = await CCR.api('/api/settings/datasources');
        } catch (e) {
            // 非管理员：整块换成说明，而不是留一个点了没反应的表单
            if (e.status === 403) {
                $('dsCard').querySelector('.ds-grid').hidden = true;
                $('dsTable').hidden = true;
                dsNotice('数据源配置限管理员查看：这里有全院数据库的地址、库名与账号。', 'warn');
                return;
            }
            dsNotice('数据源配置加载失败：' + (e.detail || e.message), 'bad');
            return;
        }
        if (d.degraded) dsNotice(d.note || '配置表不可读', 'bad');

        CATALOG = d.catalog || [];
        DS_ROWS = d.rows || [];

        $('dType').innerHTML = (d.types || []).map(function (t) {
            // 下拉里就标出「驱动未预装」：不要等到选中、看右侧示例
            // 才发现这个类型连不上
            return '<option value="' + CCR.escape(t.type) + '">' +
                CCR.escape(t.label) + '（' + CCR.escape(t.vendor) + '）' +
                (t.runtimeSupported === false ? ' · 驱动未预装' : '') + '</option>';
        }).join('');

        $('dRole').innerHTML = Object.keys(d.roles || {}).map(function (k) {
            return '<option value="' + CCR.escape(k) + '">' +
                CCR.escape(d.roles[k]) + '</option>';
        }).join('');

        renderDsTable();
        if (!DS_CUR) fillForm(null); else fillForm(DS_CUR);
    }

        document.addEventListener('gateway:boot', dsLoad, {once: true});
        document.addEventListener('gateway:editSource', function (event) {
            var row = DS_ROWS.find(function (source) { return source.dsCode === event.detail; });
            if (row) fillForm(row);
        });
    })();
