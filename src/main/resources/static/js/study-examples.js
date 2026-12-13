// 示例只读取固定模拟批次。研究工具中的真实查询、保存与任务提交走各自原有的入口。
CCR.showStudyExample = async function (id, session) {
    const root = document.getElementById('bodySlot');
    const head = document.getElementById('wsHead');
    const esc = CCR.escape;
    const params = new URLSearchParams(location.search);
    const step = CCR.STEP_ORDER.includes(params.get('step')) ? params.get('step') : 'literature';
    const index = CCR.STEP_ORDER.indexOf(step);
    const names = { los: '停留时长', outcome: '出科去向', score: 'SOFA 分项' };
    const canDownload = !!session.capabilities?.EXPORT;
    const href = key => '/app/workspace?example=' + encodeURIComponent(id) + '&amp;step=' + key;
    const api = '/api/stats/examples/' + encodeURIComponent(id);
    const file = name => api + '/files/' + name;
    const download = (name, title, primary = false) => canDownload
        ? '<a class="btn btn-sm' + (primary ? ' btn-primary' : '') + '" download="DEMO-' + id + '-' + name +
            '" href="' + file(name) + '">' + title + '</a>' : '';
    const steps = CCR.STEP_ORDER;
    root.classList.add('study-example');
    root.innerHTML = '<p role="status">正在读取研究示例…</p>';

    function table(columns, rows) {
        return '<div class="table-wrap"><table><thead><tr>' +
            columns.map(c => '<th scope="col">' + esc(c) + '</th>').join('') +
            '</tr></thead><tbody>' + rows.map(row => '<tr>' + row.map(cell => '<td>' + cell + '</td>').join('') +
            '</tr>').join('') + '</tbody></table></div>';
    }
    function cell(c) {
        if (!c) return '—';
        if (c.categories) return c.categories.map(x => esc(x.label + ' ' + x.display)).join('<br>');
        return esc(c.display ?? '—');
    }
    function patientRows(study, host) {
        const headers = study.headers;
        host.innerHTML = '<h3>患者宽表 · 每人一行</h3><p class="caption">从入科起算，最晚到出科。空白表示缺失，0 条表示窗口内未见记录。</p>' +
            '<details><summary>选择展示和下载的列</summary><div class="ex-columns">' +
            headers.map((name, i) => '<label><input type="checkbox" value="' + i + '" checked ' +
                (i === 0 ? 'disabled' : '') + '> ' + esc(name) + '</label>').join('') + '</div></details>' +
            '<div class="ex-actions"><span role="status"></span>' +
            (canDownload ? '<button type="button" class="btn btn-sm" id="exCsv">下载所选列 CSV</button>' : '') +
            '</div><div id="exRows"></div>';
        const columns = () => Array.from(host.querySelectorAll('input:checked'), input => Number(input.value));
        function refresh() {
            const keys = columns();
            host.querySelector('[role=status]').textContent = study.rows.length + ' 人 · ' + keys.length + ' 列 · 预览前 5 人';
            host.querySelector('#exRows').innerHTML = table(keys.map(i => headers[i]),
                study.rows.slice(0, 5).map(row => keys.map(i => esc(row[i] || '—'))));
        }
        host.onchange = refresh;
        if (canDownload) host.querySelector('#exCsv').onclick = () => {
            const keys = columns();
            const csv = [headers, ...study.rows].map(row => keys.map(i =>
                '"' + row[i].replaceAll('"', '""') + '"').join(',')).join('\r\n');
            const url = URL.createObjectURL(new Blob(['\uFEFF', csv], {type: 'text/csv;charset=utf-8'}));
            const link = document.createElement('a');
            link.href = url;
            link.download = study.code + '-patients.csv';
            link.click();
            setTimeout(() => URL.revokeObjectURL(url), 1000);
        };
        refresh();
    }
    function figure(study, key) {
        const data = study.charts[key];
        const values = data.buckets || data.rows || data.items;
        const score = key === 'score';
        return '<div class="ex-plot"><img src="' + file(key + '.png') + '" alt="模拟数据 · ' + names[key] +
            '，详细数值见附表"><div>' + table([names[key], score ? '均值（分）' : '人数'],
                values.map(v => [esc(v.label), esc(score ? v.value : v.n)])) +
            '<p class="caption">' + esc(data.note) + '</p></div></div>' +
            '<div class="ex-actions">' + ['png', 'svg', 'pdf', 'csv'].map(ext =>
                download(key + '.' + ext, ext === 'csv' ? '绘图数据 CSV' : ext.toUpperCase())).join('') + '</div>';
    }
    try {
        if (!Object.hasOwn(names, id)) throw new Error('找不到该示例');
        const d = await CCR.api(api);
        if (!d.design || d.design.id !== id) throw new Error('示例数据暂不可用');
        const design = d.design;
        const t = d.table;
        document.title = design.title + ' · 研究示例';
        const themes = { los:'肺部感染与长住 ICU', outcome:'高龄慢病与出科去向', score:'连续监测与 SOFA 完整度' };
        head.innerHTML = '<div class="page-head"><div><div class="eyebrow">完整研究示例 · 模拟数据</div>' +
            '<h1 class="page-title">' + esc(design.title) + '</h1><p class="page-desc">' + esc(d.summary) +
            '</p></div><div class="page-actions"><select id="exampleSwitcher" aria-label="切换研究主题">' +
            Object.keys(themes).map(k => '<option value="' + k + '"' + (k === id ? ' selected' : '') + '>' +
                themes[k] + '</option>').join('') + '</select><a class="btn" href="/app/dashboard">返回首页</a></div></div>';
        document.getElementById('exampleSwitcher').onchange = event => {
            location.href = '/app/workspace?example=' + event.target.value + '&step=' + step;
        };
        const nav = '<div class="ws-list"><h2>研究流程</h2><div class="progress-text">已完成 7/7 步 · 只读示例</div>' +
            steps.map((k, i) => '<a class="ws-pick done" href="' + href(k) + '"' +
                (k === step ? ' aria-current="step"' : '') + '><span class="ws-dot">' + (i + 1) + '</span>' +
                esc(CCR.stepName(k)) + '</a>').join('') +
            '<select id="exStep" class="ws-task-select" aria-label="查看研究步骤">' +
            steps.map((k, i) => '<option value="' + k + '"' + (k === step ? ' selected' : '') + '>' +
                (i + 1) + '. ' + esc(CCR.stepName(k)) + '</option>').join('') + '</select></div>';
        const next = steps[index + 1];
        const foot = '<div class="ex-foot">' + (index ? '<a class="link-btn" href="' + href(steps[index - 1]) +
            '">上一步</a>' : '') + (next ? '<a class="btn btn-primary" href="' + href(next) + '">下一步 · ' +
            esc(CCR.stepName(next)) + '</a>' : '<a class="btn" href="' + href(steps[0]) + '">从头查看</a>') + '</div>';
        root.innerHTML = '<div class="card ws-flow">' + nav + '<section class="ws-detail"><div class="ws-step-state">第 ' +
            (index + 1) + ' 步 · ' + t.total + ' 位模拟患者</div><h2>' + esc(CCR.stepName(step)) +
            '</h2><div id="exContent"></div>' + foot + '</section></div>';
        document.getElementById('exStep').onchange = event => {
            location.href = '/app/workspace?example=' + id + '&step=' + event.target.value;
        };
        const body = document.getElementById('exContent');
        switch (step) {
            case 'literature':
                body.innerHTML = '<p class="ws-instruction">' + esc(design.question) + '</p><h3>参考文献</h3><p>' +
                    esc(design.citation) + '</p><a class="link-btn" target="_blank" rel="noopener noreferrer" href="https://pubmed.ncbi.nlm.nih.gov/' +
                    encodeURIComponent(design.pmid) + '/">在 PubMed 查看题录 ↗</a><h3>如何用于本研究</h3><p>' +
                    esc(design.reading) + '</p><p class="caption">文献用于说明研究思路。示例数值由程序生成，仅供学习操作流程。</p>';
                break;
            case 'pico':
                body.innerHTML = '<h3>研究问题</h3><p>' + esc(design.question) + '</p><h3>主要指标</h3><p>' +
                    esc(design.measure) + '</p><h3>研究范围 · E2 描述统计</h3><p>' + esc(design.limitation) + '</p>';
                break;
            case 'cohort':
                body.innerHTML = '<p>先逐次核对 ICU 停留，再按患者去重。同一患者多次符合条件时，只保留最早一次。</p>' +
                    table(['筛选条件', '本步排除', '剩余记录'], d.steps.map((s, i) => [esc(s.label), i ? s.excluded : '—', s.remaining])) +
                    '<div id="exWide"></div><details><summary>查看完整纳排流程图</summary><img class="ex-flow" src="' + file('flow.png') + '" alt="纳排流程图"></details>';
                patientRows(d, document.getElementById('exWide'));
                break;
            case 'vars':
                body.innerHTML = '<p>共 ' + d.variables.length + ' 项指标。按「' + esc(t.groupLabel) + '」分组，缺失值保留为空。</p>' +
                    table(['来源', '指标', '单位', '有记录', '覆盖率'], d.variables.map(v =>
                        [esc(v.module), esc(v.name), esc(v.unit || '—'), v.available + ' / ' + t.total, (v.available * 100 / t.total).toFixed(1) + '%'])) +
                    '<p class="caption">首日 SOFA 六项齐全时才计算总分。缺失项数单独统计。</p>';
                break;
            case 'table':
                body.innerHTML = '<p>按' + esc(t.groupLabel) + '分组。每项有效记录数 n 见第二列。</p>' +
                    table(['指标', 'n', '总体', ...t.groupValues.map(k => k + ' · ' + t.groupSizes[k])],
                        t.rows.map(r => [esc(r.label + (r.unit ? '（' + r.unit + '）' : '')), r.overall.n,
                            cell(r.overall), ...t.groupValues.map(k => cell(r.byGroup[k]))])) +
                    '<p class="caption">连续指标按均值 ± 标准差或中位数 [下四分位数，上四分位数] 展示。类别占比按非缺失数计算。</p>' +
                    download('table1.csv', '下载完整基线表 CSV');
                break;
            case 'fig':
                body.innerHTML = '<div class="ex-tabs" aria-label="选择图表">' + Object.keys(names).map(k =>
                    '<button type="button" data-chart="' + k + '">' + names[k] + '</button>').join('') +
                    '</div><div id="figurePreview" aria-live="polite"></div>';
                function choose(key) {
                    body.querySelectorAll('[data-chart]').forEach(b => b.setAttribute('aria-pressed', String(b.dataset.chart === key)));
                    document.getElementById('figurePreview').innerHTML = figure(d, key);
                }
                body.querySelectorAll('[data-chart]').forEach(b => b.onclick = () => choose(b.dataset.chart));
                choose(id);
                break;
            case 'pack': {
                body.innerHTML = '<p role="status">正在核对样本量、图表与基线表…</p>';
                const pack = await CCR.api(api + '/pack');
                if (!pack.files || !pack.sha256) throw new Error('研究包尚未生成');
                body.innerHTML = '<div class="ex-thumbs">' + Object.keys(names).map(key =>
                    '<figure><img src="' + file(key + '.png') + '" alt="' + names[key] + '"><figcaption>' +
                    names[key] + '</figcaption></figure>').join('') + '</div><h3>示例研究包 · ' + pack.files.length + ' 个文件</h3>' +
                    '<p>解压后先打开 INDEX.md。data 目录有一人一行的分析宽表、原始模拟住院记录和事件明细。包内还有纳排流程、基线表、三组图表、绘图数据和校验清单。</p>' +
                    (canDownload ? download('study.zip', '下载研究包 ZIP · ' + Math.ceil(pack.bytes / 1024) + ' KB', true)
                        : '<p>当前账号可预览文件清单，下载需要导出权限。</p>') +
                    '<details><summary>查看文件和 SHA-256 校验值</summary><code>' + esc(pack.sha256) +
                    '</code><ul>' + pack.files.map(f => '<li>' + esc(f) + '</li>').join('') + '</ul></details>';
                break;
            }
        }
    } catch (error) {
        root.innerHTML = '<div class="card"><p>暂时无法打开研究示例，请刷新重试。</p><a href="/app/dashboard">返回首页</a></div>';
    }
};
