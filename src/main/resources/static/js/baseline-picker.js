// 宽表与 Table 1 使用同一份服务端统计变量清单。
CCR.baselinePicker = async function (host, group, initial, onChange, project, active = true) {
    const data = await CCR.api('/api/stats/table1/variables'
        + (project ? '?projectCode=' + encodeURIComponent(project) : ''));
    const variables = (data.groups || []).flatMap(section => section.variables);
    if (!variables.length) throw new Error('统计变量清单为空，请刷新重试');
    const selected = new Set(initial || variables.map(v => v.key));
    const missing = [...selected].some(key => !variables.some(v => v.key === key));
    host.innerHTML = '<summary>选择分析变量 <span aria-live="polite"></span></summary>'
        + '<div class="bp-actions"><button class="link-btn" type="button">全选</button>'
        + '<button class="link-btn" type="button">清空</button>'
        + '<small>分组列自动纳入，仅在表头展示</small></div>';
    const boxes = [];
    const freezeAvailable = data.freezeAvailable !== false;
    const projectKeys = new Set(variables.filter(v => v.key.startsWith('rv_')).map(v => v.key));
    if (data.projectWarning) {
        const warning = document.createElement('p');
        warning.className = 'bp-warning';
        warning.textContent = data.projectWarning;
        host.appendChild(warning);
        host.open = true;
    }
    if (projectKeys.size) {
        const button = document.createElement('button');
        button.className = 'link-btn';
        button.type = 'button';
        button.dataset.projectOnly = 'true';
        button.textContent = '只选课题变量';
        button.addEventListener('click', () => {
            selected.clear();
            projectKeys.forEach(key => selected.add(key));
            refresh();
        });
        host.querySelector('.bp-actions small').before(button);
    }
    for (const section of data.groups) {
        const row = document.createElement('div');
        row.className = 'bp-section';
        if (section.variables.some(v => projectKeys.has(v.key))) row.dataset.projectOnly = 'true';
        const heading = document.createElement('strong');
        heading.textContent = section.group;
        row.appendChild(heading);
        const items = document.createElement('div');
        for (const v of section.variables) {
            const label = document.createElement('label');
            const box = document.createElement('input');
            box.type = 'checkbox';
            box.value = v.key;
            box.checked = selected.has(v.key);
            box.addEventListener('change', () => {
                if (box.checked) selected.add(v.key);
                else selected.delete(v.key);
                refresh();
            });
            label.title = v.note || v.key;
            label.append(box, v.label + (v.unit ? '（' + v.unit + '）' : ''));
            boxes.push(box);
            items.appendChild(label);
        }
        row.appendChild(items);
        host.appendChild(row);
    }
    function keys() {
        return variables.filter(v => selected.has(v.key) && v.key !== group.value
            && (active || !projectKeys.has(v.key))).map(v => v.key);
    }
    function refresh() {
        for (const box of boxes) {
            box.disabled = box.value === group.value;
            box.checked = box.disabled || selected.has(box.value);
        }
        host.querySelectorAll('[data-project-only]').forEach(el => { el.hidden = !active; });
        const picked = keys();
        const custom = picked.filter(key => projectKeys.has(key)).length;
        host.querySelector('summary span').textContent = picked.length + ' 项'
            + (active && projectKeys.size ? ' · 课题变量 ' + custom + '/' + projectKeys.size : '')
            + (group.value ? ' + 1 个分组列' : '');
        if (onChange) onChange();
    }
    function selectAll() {
        variables.forEach(v => selected.add(v.key));
        refresh();
    }
    const actions = host.querySelectorAll('button');
    actions[0].addEventListener('click', selectAll);
    actions[1].addEventListener('click', () => {
        selected.clear();
        refresh();
    });
    group.onchange = refresh;
    refresh();
    function setActive(value) {
        active = value;
        refresh();
    }
    return { keys, selectAll, missing, variables, setActive, freezeAvailable, warning: data.projectWarning };
};
