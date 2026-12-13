// 用已登录用户的常用检索保存完整规则。地址只携带模板编号，勾选的患者不进入模板。
CCR.wideTemplates = async function (selectedCode, project) {
    const data = await CCR.api('/api/home/searches?type=cohort');
    const templates = [];
    for (const row of data.rows || []) {
        try {
            const config = JSON.parse(row.paramsJson);
            if (config.kind === 'wide-v2' && config.filter && Array.isArray(config.variables) && Array.isArray(config.rules)) {
                templates.push({code:row.searchCode, name:row.searchName, config});
            }
        } catch { /* 旧版常用条件按 URL 查询串保存。 */ }
    }
    if (!selectedCode) return templates;
    const saved = templates.find(t => t.code === selectedCode);
    if (!saved || saved.config.project !== project) throw new Error('找不到此课题的查询模板');
    return saved;
};

CCR.diagnosisSearch = function (input, list) {
    let timer;
    let version = 0;
    let prefix = '';
    input.addEventListener('input', () => {
        clearTimeout(timer);
        const id = ++version;
        const value = input.value;
        const q = value.split(/[,，、;；]/).pop().trim();
        prefix = value.slice(0, value.length - value.split(/[,，、;；]/).pop().length);
        list.hidden = true;
        if (q.length < 2) return;
        timer = setTimeout(async () => {
            try {
                const data = await CCR.api('/api/cohort/diagnoses?q=' + encodeURIComponent(q));
                if (id !== version || value !== input.value) return;
                list.replaceChildren();
                const names = new Set();
                for (const item of data.items || []) {
                    if (!item.name || names.has(item.name) || /[,，、;；]/.test(item.name)) continue;
                    names.add(item.name);
                    const btn = document.createElement('button');
                    btn.type = 'button';
                    btn.textContent = item.name + ' · ' + item.admissions + ' 次住院';
                    btn.onclick = () => {
                        input.value = prefix + item.name;
                        input.dispatchEvent(new Event('input', {bubbles:true}));
                        clearTimeout(timer);
                        list.hidden = true;
                        input.focus();
                    };
                    list.appendChild(btn);
                }
                list.hidden = !names.size;
            } catch { list.hidden = true; }
        }, 300);
    });
    input.addEventListener('keydown', event => {
        if (event.key === 'Escape') list.hidden = true;
        if (event.key === 'ArrowDown' && !list.hidden) {
            event.preventDefault();
            list.firstElementChild?.focus();
        }
    });
    list.onkeydown = event => {
        if (event.key === 'Escape') { list.hidden = true; input.focus(); }
        if (event.key === 'ArrowDown') { event.preventDefault(); event.target.nextElementSibling?.focus(); }
        if (event.key === 'ArrowUp') { event.preventDefault(); (event.target.previousElementSibling || input).focus(); }
    };
    document.addEventListener('click', event => {
        if (event.target !== input && !list.contains(event.target)) list.hidden = true;
    });
};

CCR.cohortWide = function (session, projectCode, scope, saved) {
    const byId = id => document.getElementById(id);
    const toggle = byId('wideToggle');
    const host = byId('widePanel');
    if (!(session?.capabilities?.DATASET_BUILD ?? session?.capabilities?.WRITE)) return null;
    toggle.hidden = false;
    const esc = CCR.escape;
    const modules = {lab:'检验', observe:'监护观察', drug:'用药执行', abs:'血气', io:'出入量', measure:'措施记录', tube:'导管记录'};
    const events = {measure:[{code:'*',name:'全部措施'}],
        tube:[{code:'observations',name:'导管观察（含已拔管）'},{code:'removed',name:'导管已拔管标记'}]};
    const methods = {MAX:'最大值', MIN:'最小值', AVG:'平均值', MEDIAN:'中位数', SUM:'合计', COUNT:'记录数', USED:'是否有执行记录'};
    const matches = {all:'仅展示',present:'须有匹配记录',absent:'须无匹配记录'};
    const rules = saved?.config.rules || [];
    const selected = new Set();
    let picker;
    let loading = false;
    let revision = 0;
    let previewKey = '';
    let building = false;
    let chart;
    let plotVersion = 0;
    let plotConfig;
    let canQuery = false;
    let currentPage = 1;

    function reset() {
        canQuery = false;
        plotVersion++;
        plotConfig = null;
        revision++;
        previewKey = '';
        selected.clear();
        toggle.disabled = host.hidden;
        if (!picker) return;
        byId('wideResult').inert = false;
        chart?.destroy();
        chart = null;
        byId('wideResult').replaceChildren();
        byId('wideMessage').textContent = '';
        byId('wideSave').hidden = true;
        byId('widePreview').disabled = true;
        byId('wideSaveTemplate').disabled = true;
        byId('wideReceipt').replaceChildren();
    }
    function setReady(ready) {
        if (!ready) reset();
        canQuery = ready;
        toggle.disabled = !ready && host.hidden;
        if (picker) {
            byId('widePreview').disabled = !ready || building;
            byId('wideSaveTemplate').disabled = !ready || building;
        }
    }
    function invalidate() {
        const ready = canQuery;
        reset();
        setReady(ready);
    }
    function options(obj) {
        return Object.entries(obj).map(([key,label]) => '<option value="' + esc(key) + '">' + esc(label) + '</option>').join('');
    }
    function drawRules() {
        byId('wideRules').innerHTML = rules.map(({module, code, name, analysis:a}, index) => {
            const window = a.days ? a.days.map(d => 'D'+d).join(' + ') : a.hours ? '前 '+a.hours+'h' : '至出科';
            const range = (a.min == null ? '' : ' ≥'+a.min) + (a.max == null ? '' : ' ≤'+a.max);
            return '<div><span><b>' + esc(modules[module]) + '</b>　' + esc(name || code) + ' · ' + esc(window) +
                ' · ' + esc(events[module] && a.aggregation === 'USED' ? '有无记录' : methods[a.aggregation]) + esc(range) + ' ' + esc(a.unit || '') +
                (a.match && a.match !== 'all' ? ' · ' + esc(matches[a.match]) : '') + '</span><span class="rule-tools">' +
                ['编辑','复制','移除'].map((label,i) => '<button type="button" class="link-btn" data-index="' + index +
                    '" data-action="' + i + '">' + label + '</button>').join('') + '</span></div>';
        }).join('');
        invalidate();
    }
    function setupSearch() {
        const module = byId('wideModule');
        const query = byId('wideQuery');
        const item = byId('wideItem');
        const method = byId('wideMethod');
        const state = byId('wideSearchStatus');
        let found = [];
        let editing = -1;
        let sequence = 0;
        function clear() {
            sequence++;
            editing = -1;
            byId('wideAdd').textContent = '添加列';
            byId('wideCancel').hidden = true;
            found = [];
            byId('wideAddRow').hidden = true;
            state.textContent = '';
        }
        function populate(items) {
            found = items;
            item.innerHTML = found.map((v, i) => '<option value="' + i + '">' + esc(v.name || v.code) +
                (events[module.value] ? '' : ' · ' + esc(v.code) + ' ' + esc(v.sourceUnit || '')) + '</option>').join('');
            item.onchange();
            byId('wideAddRow').hidden = false;
        }
        module.onchange = () => {
            clear();
            query.value = '';
            query.hidden = byId('wideLookup').hidden = module.value === 'tube';
            if (events[module.value]) populate(events[module.value]);
            if (!query.hidden) query.focus();
        };
        byId('wideCancel').onclick = () => module.onchange();
        query.oninput = clear;
        byId('wideHours').onchange = () => { byId('wideDays').hidden = byId('wideHours').value !== 'days'; };
        item.onchange = () => {
            const entry = found[Number(item.value)];
            const drug = module.value === 'drug';
            const event = !!events[module.value];
            const numeric = !event && (drug || (entry.sourceUnit?.trim() && entry.type !== '文本'));
            method.innerHTML = event ? options({COUNT:'记录数',USED:'有无记录'}) : options(Object.fromEntries(Object.entries(methods).filter(([key]) =>
                key === 'USED' ? drug : numeric || key === 'COUNT')));
            if (drug) method.value = 'COUNT';
            byId('wideDose').hidden = !drug;
            byId('wideDose').value = '';
            for (const id of ['wideMin','wideMax']) {
                byId(id).value = '';
                byId(id).disabled = !numeric;
                byId(id).hidden = !numeric;
            }
            byId('wideMatch').value = 'all';
        };
        byId('wideSearch').onsubmit = async event => {
            event.preventDefault();
            clear();
            const id = sequence;
            const term = query.value.trim();
            if (term.length < 2) { state.textContent = '请输入至少两个字或编码字符'; return; }
            state.textContent = '正在查字典…';
            try {
                const data = await CCR.api('/api/variables/search?module=' + module.value + '&q=' + encodeURIComponent(term));
                if (id !== sequence) return;
                if (data.error) throw new Error('字典查询失败');
                found = data.items || [];
                state.textContent = found.length ? (data.truncated ? '仅显示部分结果，请细化搜索词' : '') : '未找到项目';
                if (!found.length) return;
                populate(found);
            } catch (e) {
                if (id === sequence) state.textContent = '未能读取字典，请重试。';
            }
        };
        byId('wideAdd').onclick = () => {
            const entry = found[Number(item.value)];
            if (!entry) return;
            const hours = byId('wideHours').value;
            const a = {aggregation:method.value, hours:hours === 'days' ? 0 : Number(hours), match:byId('wideMatch').value};
            for (const [key,id] of [['min','wideMin'],['max','wideMax']]) {
                const input = byId(id);
                if (!input.reportValidity()) return;
                if (input.value !== '') a[key] = Number(input.value);
            }
            if (a.min > a.max) { state.textContent = '下限不能高于上限'; return; }
            const numeric = !['COUNT','USED'].includes(a.aggregation) || a.min != null || a.max != null;
            a.unit = numeric ? (module.value === 'drug' ? byId('wideDose').value : entry.sourceUnit).trim() : '';
            if (numeric && !a.unit) { state.textContent = '请填写原始剂量单位，例如 mg。'; return; }
            let additions = [a];
            if (hours === 'days') {
                const days = Array.from(host.querySelectorAll('[data-day]:checked'), el => Number(el.value));
                if (!days.length) { state.textContent = '请选择至少一个入组日'; return; }
                additions = byId('wideSplit').checked ? days.map(day => ({...a, days:[day]})) : [{...a, days}];
            }
            if (rules.length + additions.length - Number(editing >= 0) > 48) { state.textContent = '最多添加 48 个项目列'; return; }
            if (additions.some(analysis => rules.some((r,i) => i !== editing && r.module === module.value && r.code === entry.code &&
                JSON.stringify(r.analysis) === JSON.stringify(analysis)))) {
                state.textContent = '存在相同取值规则，请核对已添加的列。';
                return;
            }
            const added = additions.map(analysis => ({module:module.value,code:entry.code,name:entry.name || entry.code,analysis}));
            if (editing >= 0) rules.splice(editing, 1, ...added);
            else rules.push(...added);
            if (events[module.value]) module.onchange();
            else clear();
            state.textContent = '';
            drawRules();
        };
        byId('wideRules').onclick = async event => {
            const {index, action} = event.target.dataset;
            if (index === undefined) return;
            clear();
            if (action === '2') {
                rules.splice(Number(index), 1);
                drawRules();
                return;
            }
            const rule = rules[Number(index)];
            const a = rule.analysis;
            module.value = rule.module;
            module.onchange();
            const id = sequence;
            try {
                let entry = events[rule.module]?.find(v => v.code === rule.code);
                if (!entry) {
                    const data = await CCR.api('/api/variables/search?' + new URLSearchParams({module:rule.module,q:rule.code,exactCode:true}));
                    if (sequence !== id) return;
                    entry = data.items?.find(v => v.code === rule.code);
                }
                if (!entry) throw new Error('项目已停用或编码已变化');
                populate([entry]);
                method.value = a.aggregation;
                if (!method.value) throw new Error('项目类型已变化，请重新选择');
                byId('wideHours').value = a.days ? 'days' : String(a.hours);
                byId('wideHours').onchange();
                for (const el of host.querySelectorAll('[data-day]')) el.checked = (a.days || [1]).includes(Number(el.value));
                byId('wideDays').querySelector('details').open = !!a.days?.some(day => day > 7);
                byId('wideSplit').checked = !a.days || a.days.length === 1;
                byId('wideMin').value = a.min ?? '';
                byId('wideMax').value = a.max ?? '';
                byId('wideDose').value = a.unit || '';
                byId('wideMatch').value = a.match || 'all';
                editing = action === '0' ? Number(index) : -1;
                byId('wideAdd').textContent = editing >= 0 ? '更新列' : '添加副本';
                byId('wideCancel').hidden = false;
                byId('wideHours').focus();
            } catch (e) { clear(); state.textContent = e.detail || e.message; }
        };
    }
    function settings() {
        return {includeTime:byId('wideTime').checked, diagnosis:byId('wideDiagnosis').checked,
            enrollment:byId('wideAnchor').value};
    }
    function queryPayload() {
        return {projectCode, filter:scope().filter, variables:picker.keys(), scope:settings(),
            outputRules:rules.map(({module, code, analysis}) => ({module, code, analysis}))};
    }
    async function queryResult(extra) {
        const payload = {...queryPayload(), previewKey, ...extra};
        if (extra.chart && selected.size) payload.scope.selected = [...selected];
        const data = await CCR.api('/api/datasets/preview-wide', {
            method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(payload)
        });
        if (data.error) throw new Error(data.error);
        return data;
    }
    function clearPlot() {
        plotVersion++;
        chart?.destroy();
        chart = null;
        byId('widePlotStatus').textContent = '';
        byId('wideFigure').hidden = true;
        byId('wideDownload').hidden = true;
        byId('wideDraw').disabled = false;
    }
    function updateSelection() {
        clearPlot();
        byId('wideBuild').textContent = selected.size ? '保存勾选的 ' + selected.size + ' 行' : '保存全部查询结果';
        byId('wideTarget').textContent = selected.size ? '已选 ' + selected.size + ' 行' : '全部查询结果';
        byId('wideClear').hidden = !selected.size;
        const rows = [...host.querySelectorAll('[data-stay]')];
        rows.forEach(el => { el.checked = selected.has(el.value); });
        const page = byId('wideSelectPage');
        page.checked = rows.length > 0 && rows.every(el => el.checked);
        page.indeterminate = !page.checked && rows.some(el => el.checked);
    }
    function changeSelection(set, inputs, checked, message) {
        const adding = inputs.filter(input => !set.has(input.value)).length;
        if (checked && set.size + adding > 500) {
            message.textContent = '最多勾选 500 行';
            return;
        }
        inputs.forEach(input => checked ? set.add(input.value) : set.delete(input.value));
    }
    function setupDiagnosis() {
        const dialog = byId('widePatients');
        const input = byId('wideFind');
        const result = byId('wideMatches');
        const status = byId('wideFindStatus');
        let draft;
        let sequence = 0;
        function refresh() {
            byId('wideChosen').textContent = '已选 ' + draft.size + ' 行';
            byId('wideApply').textContent = draft.size ? '应用勾选' : '使用全部结果';
            const rows = [...result.querySelectorAll('[data-choice]')];
            rows.forEach(el => { el.checked = draft.has(el.value); });
            const all = byId('wideCheckMatches');
            if (all) {
                all.checked = rows.every(el => el.checked);
                all.indeterminate = !all.checked && rows.some(el => el.checked);
            }
        }
        async function search(page) {
            const findDiagnosis = input.value.trim();
            if (findDiagnosis.length < 2) { status.textContent = '请输入至少两个字'; return; }
            const id = ++sequence;
            result.replaceChildren();
            status.textContent = '正在查找…';
            try {
                const data = await queryResult({findDiagnosis, page, size:10});
                if (id !== sequence || !dialog.open) return;
                status.textContent = data.rows.length ? '' : '当前结果中没有匹配的诊断';
                if (!data.rows.length) return;
                result.innerHTML = '<div class="table-wrap"><table><thead><tr><th><input type="checkbox" id="wideCheckMatches" aria-label="选择本页"></th>' +
                    '<th>研究编号</th><th>入科时间</th><th>匹配诊断</th></tr></thead><tbody>' +
                    data.rows.map(([stay,subject,time,dx]) => '<tr><td><input data-choice type="checkbox" value="' + esc(stay) +
                        '" aria-label="选择停留 ' + esc(stay) + '"></td><td>' + esc(String(subject ?? '—').slice(0,12)) +
                        '</td><td>' + esc(String(time ?? '—').replace('T',' ')) + '</td><td>' + esc(dx) + '</td></tr>').join('') +
                    '</tbody></table></div><div class="wide-actions"><button class="btn btn-sm" id="wideBack">上一页</button>' +
                    '<span>第 ' + page + ' 页</span><button class="btn btn-sm" id="wideMore">下一页</button></div>';
                byId('wideBack').disabled = page === 1;
                byId('wideMore').disabled = !data.hasNext;
                byId('wideBack').onclick = () => search(page - 1);
                byId('wideMore').onclick = () => search(page + 1);
                if (data.overLimit) status.textContent = '超过 5 万行，请细化诊断词';
                refresh();
            } catch (e) { if (id === sequence) status.textContent = e.detail || e.message; }
        }
        byId('widePick').onclick = () => {
            draft = new Set(selected);
            input.value = scope().filter.diagnosisKeywords?.[0] || '';
            result.replaceChildren();
            status.textContent = '';
            refresh();
            dialog.showModal();
            input.focus();
            if (input.value.length >= 2) search(1);
        };
        input.oninput = () => { sequence++; result.replaceChildren(); status.textContent = ''; };
        byId('wideFindForm').onsubmit = e => { e.preventDefault(); search(1); };
        result.onchange = e => {
            const inputs = e.target.id === 'wideCheckMatches' ? [...result.querySelectorAll('[data-choice]')] : [e.target];
            changeSelection(draft, inputs, e.target.checked, status);
            refresh();
        };
        byId('wideUncheck').onclick = () => { draft.clear(); refresh(); };
        byId('wideDismiss').onclick = () => dialog.close();
        byId('wideApply').onclick = () => {
            selected.clear();
            draft.forEach(id => selected.add(id));
            updateSelection();
            dialog.close();
        };
    }
    function setupPlot(fields) {
        const group = byId('wideX');
        const metric = byId('wideY');
        const method = byId('wideStatistic');
        const type = byId('wideType');
        const numeric = fields.filter(f => f.numeric);
        const fieldOptions = list => options(Object.fromEntries(list.map(f => [f.key,f.label])));
        group.innerHTML = '<option value="">不分组</option>' + fieldOptions(fields);
        group.value = fields.find(f => !f.numeric)?.key || '';
        metric.innerHTML = fieldOptions(numeric);
        method.innerHTML = options(numeric.length ? {ROWS:'总行数',AVG:'平均值',MEDIAN:'中位数',MAX:'最大值',MIN:'最小值',SUM:'合计',COUNT:'有效数'} : {ROWS:'总行数'});
        if (numeric.length) method.value = 'AVG';
        function configure() {
            clearPlot();
            metric.hidden = method.value === 'ROWS';
            plotConfig = {group:group.value, metric:metric.value, method:method.value, type:type.value};
        }
        if (plotConfig) {
            group.value = plotConfig.group;
            metric.value = plotConfig.metric;
            method.value = plotConfig.method;
            type.value = plotConfig.type;
        }
        group.onchange = metric.onchange = method.onchange = type.onchange = configure;
        configure();
        byId('wideDraw').onclick = async () => {
            clearPlot();
            const id = plotVersion;
            const status = byId('widePlotStatus');
            const draw = byId('wideDraw');
            status.textContent = '正在汇总…';
            draw.disabled = true;
            try {
                const data = await queryResult({chart:plotConfig});
                if (id !== plotVersion) return;
                const points = data.points;
                const label = (metric.hidden ? '' : metric.selectedOptions[0].text + ' · ') + method.selectedOptions[0].text;
                status.textContent = '共 ' + data.total + ' 行 · 有效 ' + data.valid + ' · 缺失 ' + data.missing;
                if (!data.valid && !['COUNT','ROWS'].includes(method.value)) return;
                byId('wideFigure').hidden = false;
                chart = new Chart(byId('wideChart'), {type:type.value, data:{
                    labels:points.map(p => p.label),
                    datasets:[{label,data:points.map(p => p.value),backgroundColor:'#1676cd',borderColor:'#1676cd',
                        borderWidth:2,maxBarThickness:68,pointRadius:4}]
                },options:{responsive:true, maintainAspectRatio:false, animation:false,
                    scales:{y:{beginAtZero:type.value === 'bar'},x:{title:{display:!!group.value,text:group.selectedOptions[0].text}}},
                    plugins:{legend:{display:false},title:{display:true,text:label},subtitle:{display:true,text:status.textContent},
                        tooltip:{callbacks:{afterLabel:ctx => {
                            const p = points[ctx.dataIndex];
                            return '有效 ' + p.valid + ' / ' + p.rows;
                        }}}}
                }});
                byId('wideDownload').hidden = false;
            } catch (e) { if (id === plotVersion) status.textContent = e.detail || e.message; }
            finally { if (id === plotVersion) draw.disabled = false; }
        };
        byId('wideDownload').onclick = () => {
            const link = document.createElement('a');
            link.download = '科研查询.png';
            link.href = chart.toBase64Image();
            link.click();
        };
    }
    function showPage(data) {
        const box = byId('wideResult');
        box.innerHTML = `
            <div class="wide-actions">
                <button type="button" class="btn btn-sm" id="widePick">按诊断选患者</button>
                <strong id="wideTarget"></strong>
                <button type="button" class="link-btn" id="wideClear">清除勾选</button>
            </div>
            <dialog id="widePatients" aria-labelledby="widePatientsTitle">
                <h3 id="widePatientsTitle">按住院诊断选择 · ${esc(byId('analysisRow')?.selectedOptions[0]?.text || scope().unit)}</h3>
                <form id="wideFindForm" class="wide-actions">
                    <input type="search" id="wideFind" aria-label="诊断关键词" placeholder="输入诊断名称" maxlength="64" required>
                    <button class="btn btn-sm btn-primary">查找</button>
                </form>
                <div id="wideFindStatus" role="status"></div>
                <div id="wideMatches"></div>
                <div class="wide-actions">
                    <span id="wideChosen"></span><button type="button" class="link-btn" id="wideUncheck">清空</button>
                    <button type="button" class="btn btn-sm" id="wideDismiss">取消</button>
                    <button type="button" class="btn btn-primary btn-sm" id="wideApply">应用勾选</button>
                </div>
            </dialog>
            <div class="table-wrap"><table><thead><tr><th><input type="checkbox" id="wideSelectPage" aria-label="全选本页"></th>
            ${data.headers.map(h => '<th>' + esc(h) + '</th>').join('')}</tr></thead><tbody>
            ${data.rows.map(row => '<tr><td><input type="checkbox" data-stay value="' + esc(row[0]) +
                '" aria-label="选择停留 ' + esc(row[0]) + '"></td>' +
                row.map((v,i) => '<td>' + esc(i === 1 && v ? String(v).slice(0,12) : v ?? '—') + '</td>').join('') + '</tr>').join('')}
            </tbody></table></div>
            <div class="wide-actions"><button type="button" class="btn btn-sm" id="widePrev">上一页</button>
                <span>第 ${currentPage} 页</span><button type="button" class="btn btn-sm" id="wideNext">下一页</button>
            </div>
            <details id="widePlot"><summary>科研绘图</summary>
                <div class="wide-actions">
                    <select id="wideType" aria-label="图型"><option value="bar">柱状图</option><option value="line">折线图</option></select>
                    <label for="wideX">分组</label><select id="wideX"></select>
                    <select id="wideY" aria-label="数值字段"></select>
                    <select id="wideStatistic" aria-label="统计方式"></select>
                    <button type="button" id="wideDraw" class="btn btn-sm btn-primary">生成图表</button>
                    <button type="button" id="wideDownload" class="link-btn" hidden>下载 PNG</button>
                </div>
                <div role="status" id="widePlotStatus"></div>
                <div id="wideFigure" class="chart-wrap" hidden><canvas id="wideChart"></canvas></div>
            </details>`;
        box.onchange = event => {
            const el = event.target;
            if (el.id === 'wideSelectPage' || el.hasAttribute('data-stay')) {
                const affected = el.id === 'wideSelectPage' ? [...box.querySelectorAll('[data-stay]')] : [el];
                changeSelection(selected, affected, el.checked, byId('wideMessage'));
                updateSelection();
            }
        };
        byId('wideClear').onclick = () => { selected.clear(); updateSelection(); };
        byId('widePrev').disabled = currentPage === 1;
        byId('wideNext').disabled = !data.hasNext;
        byId('widePrev').onclick = () => request(false, currentPage - 1);
        byId('wideNext').onclick = () => request(false, currentPage + 1);
        setupDiagnosis();
        setupPlot(data.fields || []);
        updateSelection();
    }
    async function request(save, page = 1) {
        if (building || !canQuery || (save && !previewKey)) return;
        const status = byId('wideMessage');
        const payload = queryPayload();
        if (!payload.variables.length && !rules.length) { status.textContent = '至少选择一列'; return; }
        if (!byId('wideAnchor').reportValidity()) return;
        if (save) {
            payload.datasetName = byId('wideName').value.trim();
            payload.description = byId('wideDesc').value.trim();
            if (!payload.datasetName) { status.textContent = '请填写数据集名称'; return; }
            payload.previewKey = previewKey;
            if (selected.size) payload.scope.selected = [...selected];
            building = true;
        } else {
            payload.page = page;
            payload.size = Number(byId('wideSize').value);
        }
        const version = ++revision;
        if (!save && byId('widePlot')) clearPlot();
        byId('widePreview').disabled = true;
        byId('wideBuild').disabled = true;
        byId('wideResult').inert = true;
        status.textContent = save ? '正在生成数据集…' : '正在计算所选列…';
        try {
            const data = await CCR.api('/api/datasets/' + (save ? 'build' : 'preview-wide'), {
                method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(payload)
            });
            if (version !== revision && !save) return;
            if (data.error) throw new Error(data.error);
            if (save) {
                if (!data.datasetCode || !data.frozenBaseline) throw new Error('请在数据集列表核对生成状态。');
                byId('wideSave').hidden = true;
                const receipt = byId('wideReceipt');
                receipt.textContent = '已生成 ' + data.datasetCode + ' · ' + data.rowCount + ' 行。' + (data.scopeWarning || '');
                const link = document.createElement('a');
                link.href = '/app/datasets?exportCode=' + encodeURIComponent(data.datasetCode);
                link.textContent = '导出 CSV 或 Excel';
                link.className = 'link-btn';
                receipt.appendChild(link);
                status.textContent = '';
                return;
            }
            if (!data.previewKey || (previewKey && previewKey !== data.previewKey)) {
                throw new Error('批次或字典已变化，请重新查询。');
            }
            if (scope().batch && scope().batch !== data.batch) throw new Error('课题批次与本次筛选不同，请先核对并保存队列。');
            if (!data.rows?.length) {
                throw new Error(page === 1 ? '没有符合取值要求的记录，请检查入组时间和匹配条件。' : '本页已无记录，请重新查询。');
            }
            currentPage = page;
            previewKey = data.previewKey;
            status.textContent = '基础队列 ' + scope().total + ' ' + scope().unit + ' · 本页 ' + data.rows.length + ' 行 · ' + data.headers.length + ' 列';
            showPage(data);
            if (data.overLimit) status.textContent += '。超过 5 万行，请缩小范围或勾选所需结果。';
            if (picker.freezeAvailable) byId('wideSave').hidden = false;
            else status.textContent += '。生成数据集前需安装 053 基线快照表。';
        } catch (e) {
            if (!save && version === revision) {
                invalidate();
                status.textContent = e.detail || e.message;
            } else if (save) status.textContent = e.detail || e.message;
        } finally {
            if (save) building = false;
            if (version === revision || save || !previewKey) {
                byId('wideResult').inert = false;
                byId('wideBuild').disabled = building;
                byId('widePreview').disabled = !canQuery || building;
            }
        }
    }

    async function listTemplates() {
        const select = byId('wideTemplates');
        try {
            const entries = (await CCR.wideTemplates()).filter(t => t.config.project === projectCode);
            select.innerHTML = '<option value="">套用我的模板</option>' +
                entries.map(t => '<option value="' + esc(t.code) + '">' + esc(t.name) + '</option>').join('');
            select.disabled = !entries.length;
            select.onchange = () => {
                if (select.value) location.href = '/app/cohort?' + new URLSearchParams({code:projectCode,template:select.value});
            };
        } catch { select.disabled = true; }
    }
    async function saveTemplate() {
        const name = byId('wideTemplateName').value.trim();
        const state = byId('wideTemplateState');
        if (!name) { state.textContent = '请先填写模板名称'; return; }
        if (scope().filter.keyword) { state.textContent = '请清除住院号或停留号后再保存通用模板。'; return; }
        const update = saved && name === saved.name;
        const config = {kind:'wide-v2', project:projectCode, filter:scope().filter, variables:picker.keys(), rules, scope:settings()};
        byId('wideSaveTemplate').disabled = true;
        try {
            const result = await CCR.api('/api/home/searches' + (update ? '/' + encodeURIComponent(saved.code) : ''), {
                method:update ? 'PUT' : 'POST',headers:{'Content-Type':'application/json'},
                body:JSON.stringify({searchType:'cohort',searchName:name,paramsJson:JSON.stringify(config)})
            });
            if (!result.ok) throw new Error(result.message || '保存失败');
            saved = {code:result.searchCode || saved?.code, name, config};
            state.textContent = '已保存筛选、入组时间、展示列与各项规则。';
            await listTemplates();
        } catch (e) { state.textContent = e.detail || e.message; }
        finally { byId('wideSaveTemplate').disabled = !canQuery; }
    }
    toggle.onclick = async () => {
        host.hidden = !host.hidden;
        toggle.disabled = host.hidden && !canQuery;
        toggle.textContent = host.hidden ? '设计宽表与绘图' : '返回筛选结果';
        toggle.setAttribute('aria-expanded', String(!host.hidden));
        if (host.hidden || loading || picker) return;
        if (!projectCode && session.role !== 'ADMIN') {
            host.innerHTML = '<p>从有导出权限的课题进入筛选，即可预览和保存自选列。</p><a href="/app/projects">选择课题</a>';
            return;
        }
        loading = true;
        host.innerHTML = `
            <div class="wide-actions">
                <select id="wideTemplates" aria-label="我的查询模板" disabled><option>套用我的模板</option></select>
                <input id="wideTemplateName" maxlength="60" aria-label="查询模板名" placeholder="查询模板名">
                <button type="button" class="btn btn-sm" id="wideSaveTemplate" disabled>保存模板</button>
            </div>
            <div id="wideTemplateState" role="status"></div>
            <details class="baseline-picker" id="wideFields">正在加载可选列…</details>
            <div class="wide-actions">
                <label><input type="checkbox" id="wideTime" checked> 入组时间</label>
                <label><input type="checkbox" id="wideDiagnosis"> 住院推断主诊断</label>
            </div>
            <details class="wide-anchor"><summary>入组起点 · 默认采用每次 ICU 入科时间</summary>
                <div class="wide-actions"><label>指定时间 <input type="datetime-local" step="1" id="wideAnchor"></label></div>
                <p class="caption">指定后仅保留该时刻仍在 ICU 的代表停留，各项取值从此时开始。清空可恢复默认。</p>
            </details>
            <h3>按来源添加项目列</h3>
            <form class="wide-actions" id="wideSearch">
                <select id="wideModule" aria-label="数据来源">${options(modules)}</select>
                <input type="search" id="wideQuery" aria-label="搜索名称或编码" placeholder="输入项目名称或编码" maxlength="64">
                <button class="btn btn-sm" id="wideLookup">搜索字典</button>
            </form>
            <div id="wideAddRow" hidden>
                <div class="wide-actions">
                    <select id="wideItem" aria-label="选择项目"></select>
                    <select id="wideHours" aria-label="时间范围">
                        <option value="days">按入组日</option>
                        ${[6,12,24,48,72,0].map(h => '<option value="'+h+'"'+(h===24?' selected':'')+'>'+(h?'前 '+h+' 小时':'至出科')+'</option>').join('')}
                    </select>
                    <select id="wideMethod" aria-label="取值方式"></select>
                </div>
                <div id="wideDays" hidden>
                    <div class="wide-day-grid">${dayChoices(1, 7)}</div>
                    <details><summary>D8 至 D30</summary><div class="wide-day-grid">${dayChoices(8, 30)}</div></details>
                    <label><input type="checkbox" id="wideSplit" checked> 每天单独一列</label>
                    <p class="caption">D1 从入组起至满 24 小时前，D2 从满 24 小时起，以此类推。</p>
                </div>
                <div class="wide-actions">
                    <input id="wideMin" type="number" step="any" placeholder="原值下限" aria-label="原值下限">
                    <input id="wideMax" type="number" step="any" placeholder="原值上限" aria-label="原值上限">
                    <input id="wideDose" maxlength="96" placeholder="原始剂量单位" aria-label="原始剂量单位" hidden>
                    <select id="wideMatch" aria-label="是否必须匹配">${options(matches)}</select>
                    <button type="button" class="btn btn-sm btn-primary" id="wideAdd">添加列</button>
                    <button type="button" class="link-btn" id="wideCancel" hidden>取消</button>
                </div>
            </div>
            <div role="status" id="wideSearchStatus"></div><div id="wideRules"></div>
            <details class="wide-help"><summary>取值规则</summary>
                <p>先按原值区间筛选，再汇总至出科。多项条件须同时满足。未匹配的记录数为 0，缺失数值留空。</p>
                <p>取消分日后，所选日期合并统计。</p>
            </details>
            <div class="wide-actions">
                <button class="btn btn-sm btn-primary" id="widePreview" disabled>查询并预览</button>
                <select id="wideSize" aria-label="每页条数">${[10,20,50,100].map(n => '<option value="'+n+'" '+(n===20?'selected':'')+'>'+n+' 条/页</option>').join('')}</select>
                <span role="status" id="wideMessage"></span>
            </div>
            <div id="wideResult"></div>
            <div class="wide-actions" id="wideSave" hidden>
                <input id="wideName" maxlength="100" aria-label="数据集名称" placeholder="数据集名称">
                <input id="wideDesc" maxlength="255" aria-label="数据集描述" placeholder="数据集描述（选填）">
                <button class="btn btn-sm btn-primary" id="wideBuild">保存全部查询结果</button>
            </div>
            <div id="wideReceipt" role="status"></div>`;
        try {
            const config = saved?.config;
            picker = await CCR.baselinePicker(byId('wideFields'), {value:''}, config?.variables || ['age','gender','losDays','outcome'], invalidate, projectCode);
            byId('wideFields').querySelector('summary').firstChild.textContent = '选择展示列 ';
            byId('wideFields').querySelector('small').textContent = '默认保留停留键与患者研究编号';
            byId('wideFields').open = false;
            if (config) {
                byId('wideTemplateName').value = saved.name;
                byId('wideTime').checked = config.scope.includeTime;
                byId('wideDiagnosis').checked = config.scope.diagnosis;
                byId('wideAnchor').value = config.scope.enrollment;
                host.querySelector('.wide-anchor').open = !!config.scope.enrollment;
                if (picker.missing) throw new Error('模板包含已停用的列，请在课题中核对变量。');
            }
            setupSearch();
            drawRules();
            listTemplates();
            byId('wideSaveTemplate').onclick = saveTemplate;
            byId('widePreview').onclick = () => request(false);
            byId('wideBuild').onclick = () => request(true);
            byId('wideSize').onchange = () => { if (previewKey) request(false); };
            for (const id of ['wideTime','wideDiagnosis','wideAnchor']) byId(id).oninput = () => {
                if (byId('wideAnchor').value) byId('wideTime').checked = true;
                byId('wideTime').disabled = !!byId('wideAnchor').value;
                invalidate();
            };
            byId('wideTime').disabled = !!byId('wideAnchor').value;
            setReady(canQuery);
        } catch (e) {
            picker = null;
            host.textContent = '无法加载列清单，请核对模板或收起再展开重试。' + (e.detail || e.message);
        } finally { loading = false; }
    };
    function dayChoices(start, end) {
        return Array.from({length:end - start + 1}, (_, index) => {
            const day = start + index;
            return '<label><input type="checkbox" data-day value="' + day + '"' +
                (day === 1 ? ' checked' : '') + '>D' + day + '</label>';
        }).join('');
    }
    return {reset, setReady};
};
