/** 组合条件只维护一棵草稿树，提交时复制，避免正在编辑的值改变上一次查询。 */
CCR.cohortLogic = function (host, items, changed) {
    const types = {
        diagnosisKeywords: '住院诊断包含', excludedDiagnosisKeywords: '住院诊断排除',
        drugKeyword: '用药名称包含', genders: '性别', age: '年龄（岁）',
        losDays: 'ICU 停留天数', hospitalDays: '住院天数', sofa: 'SOFA',
        apache2: 'APACHE II', kdigo: 'KDIGO 分期', observations: '观察项', labs: '检验'
    };
    const ranges = ['age', 'losDays', 'hospitalDays', 'sofa', 'apache2', 'kdigo'];
    const modules = { observations: 'observe', labs: 'lab' };
    const esc = CCR.escape;
    let root = null;

    function field(rule) {
        return Object.keys(types).find(key => ranges.includes(key)
            ? key + 'Min' in rule || key + 'Max' in rule : key in rule);
    }

    function leaves(group) {
        if (!group) return [];
        return group.rules.flatMap(rule => rule.logicGroup ? leaves(rule.logicGroup) : [rule]);
    }

    function problem(group, depth = 1) {
        if (!group || depth > 3 || !['ALL', 'ANY'].includes(group.mode) || !Array.isArray(group.rules)
                || !group.rules.length || group.rules.length > 8 || Object.keys(group).length !== 2) {
            return '组合条件最多 3 层、共 1 至 8 条规则';
        }
        for (const rule of group.rules) {
            if (!rule || typeof rule !== 'object' || Array.isArray(rule)) return '规则格式错误';
            if ('logicGroup' in rule) {
                if (Object.keys(rule).length !== 1) return '子组格式错误';
                const message = problem(rule.logicGroup, depth + 1);
                if (message) return message;
                continue;
            }
            const key = field(rule);
            if (!key) return '请选择条件类型';
            if (ranges.includes(key)) {
                const lo = rule[key + 'Min'], hi = rule[key + 'Max'];
                if (!Object.keys(rule).every(k => [key + 'Min', key + 'Max'].includes(k)
                        && Number.isFinite(rule[k]))) return '请填写' + types[key] + '的范围';
                if (lo > hi) return types[key] + '下限不能超过上限';
                continue;
            }
            if (Object.keys(rule).length !== 1) return '每条规则只能包含一种条件';
            if (key !== 'drugKeyword' && (!Array.isArray(rule[key]) || rule[key].length !== 1)) {
                return '每条规则需要一个值';
            }
            const value = key === 'drugKeyword' ? rule[key] : rule[key][0];
            if (modules[key]) {
                if (!value || typeof value.itemCode !== 'string' || !value.itemCode.trim()) return '请选择' + types[key] + '项目';
                if (!Object.keys(value).every(k => ['itemCode', 'itemName', 'min', 'max', 'withinHours'].includes(k))
                        || (value.itemName != null && typeof value.itemName !== 'string')) return '项目格式错误';
                if (['min','max','withinHours'].some(k => k in value && !Number.isFinite(value[k]))
                        || value.min > value.max) return '请核对项目的数值区间';
                if ('withinHours' in value && (!Number.isInteger(value.withinHours)
                        || value.withinHours < 1 || value.withinHours > 720)) return '时间窗为 1 至 720 整小时';
            } else if (typeof value !== 'string' || !value.trim() || value.trim() !== value
                    || (key === 'genders' && !['男','女'].includes(value))
                    || (key === 'drugKeyword' && value.length < 2)) {
                return '请补全「' + types[key] + '」' + (key === 'drugKeyword' ? '，至少两个字符' : '');
            }
        }
        return depth === 1 && leaves(group).length > 8 ? '最多添加 8 条组合规则' : '';
    }

    function blank(key) {
        if (ranges.includes(key)) return { [key + 'Min']: '' };
        if (modules[key]) return { [key]: [{ itemCode: '' }] };
        return { [key]: key === 'drugKeyword' ? '' : [''] };
    }

    function describe(group) {
        return '（' + group.rules.map(rule => {
            if (rule.logicGroup) return describe(rule.logicGroup);
            const key = field(rule);
            const value = rule[key];
            let label = types[key] + ' ';
            function range(lo, hi) {
                if (lo != null && lo !== '' && hi != null && hi !== '') return lo + '–' + hi;
                if (lo != null && lo !== '') return '≥ ' + lo;
                return hi != null && hi !== '' ? '≤ ' + hi : '';
            }
            if (ranges.includes(key)) return label + (range(rule[key + 'Min'], rule[key + 'Max']) || '…');
            if (modules[key]) {
                const item = value[0];
                return label + (item.itemName || item.itemCode || '…') + ' ' + range(item.min, item.max)
                    + (item.withinHours ? ' 入科 ' + item.withinHours + 'h 内' : key === 'labs' ? ' 住院全程' : ' 停留全程');
            }
            return label + (String(value) || '…');
        }).join(group.mode === 'ALL' ? ' 且 ' : ' 或 ') + '）';
    }

    function option(value, label, current) {
        return '<option value="' + esc(value) + '"' + (current === value ? ' selected' : '') + '>' + esc(label) + '</option>';
    }
    function number(part, label, value) {
        return '<label class="logic-number">' + label + '<input type="number" step="any" data-part="' + part
            + '" placeholder="不限" aria-label="' + label + '" value="' + esc(String(value ?? '')) + '"></label>';
    }
    function controls(rule, key) {
        if (ranges.includes(key)) {
            return '<div class="logic-pair">' + number('min','下限',rule[key + 'Min'])
                + number('max','上限',rule[key + 'Max']) + '</div>';
        }
        if (modules[key]) {
            const item = rule[key][0];
            return '<select data-part="item" aria-label="选择项目"><option value="">请选择项目</option>'
                + items[modules[key]].map(it => option(it.code, it.name + (it.unit ? ' · ' + it.unit : '')
                    + (it.covered == null ? '' : ' · 覆盖 ' + it.covered), item.itemCode)).join('') + '</select>'
                + '<div class="logic-pair">' + number('min','下限',item.min) + number('max','上限',item.max) + '</div>'
                + number('withinHours','入科后小时数（可选）',item.withinHours)
                + '<small>留空按' + (key === 'labs' ? '本次住院全程。数值筛选仅用精确检验值。' : '本次停留全程。') + '</small>';
        }
        if (key === 'genders') return '<select data-part="text" aria-label="性别"><option value="">请选择</option>'
            + ['男','女'].map(v => option(v,v,rule[key][0])).join('') + '</select>';
        return '<input type="text" data-part="text" aria-label="' + types[key] + '" placeholder="输入一个关键词" value="'
            + esc(String(rule[key])) + '">';
    }
    function groupHtml(group, path, depth, full) {
        const header = '<div class="logic-head"><select aria-label="组内关系" data-part="mode">'
            + option('ALL', '且 · 全部符合', group.mode) + option('ANY', '或 · 任一符合', group.mode)
            + '</select><button type="button" class="link-btn" data-action="remove">移除组</button></div>';
        const rows = group.rules.map((rule, index) => {
            const address = path ? path + '.' + index : String(index);
            const join = index ? '<span class="logic-join">' + (group.mode === 'ALL' ? '且' : '或') + '</span>' : '';
            if (rule.logicGroup) return join + groupHtml(rule.logicGroup, address, depth + 1, full);
            const key = field(rule);
            return join + '<div class="logic-rule" data-path="' + address + '"><div class="logic-head">'
                + '<select aria-label="条件类型" data-part="type">'
                + Object.entries(types).map(([k,label]) => option(k,label,key)).join('')
                + '</select><button type="button" class="link-btn" data-action="remove" aria-label="删除规则">×</button></div>'
                + controls(rule, key) + '</div>';
        }).join('');
        return '<div class="logic-group" data-path="' + path + '">' + header + rows
            + '<div class="logic-actions">' + (full ? '<small>已达 8 条上限</small>'
                : '<button type="button" class="link-btn" data-action="add">＋ 条件</button>'
                + (depth < 3 ? '<button type="button" class="link-btn" data-action="nest">＋ 子组</button>' : ''))
            + '</div></div>';
    }
    function preview() {
        if (root) document.getElementById('logicPreview').textContent = problem(root) || describe(root);
    }
    function draw() {
        host.innerHTML = root ? groupHtml(root, '', 1, leaves(root).length >= 8) : '';
        document.getElementById('logicStart').hidden = !!root;
        document.getElementById('logicPreview').hidden = !root;
        preview();
    }
    function at(path) {
        let node = { logicGroup: root };
        for (const i of path) node = node.logicGroup.rules[i];
        return node;
    }
    function locationOf(el) {
        const path = el.closest('[data-path]').dataset.path;
        return path ? path.split('.').map(Number) : [];
    }
    function remove(path) {
        if (!path.length) { root = null; return; }
        const index = path.pop();
        const parent = at(path).logicGroup;
        parent.rules.splice(index, 1);
        if (!parent.rules.length) remove(path);
    }
    document.getElementById('logicStart').addEventListener('click', () => {
        root = { mode: 'ALL', rules: [blank('diagnosisKeywords')] };
        draw();
        changed();
    });
    host.addEventListener('click', event => {
        const button = event.target.closest('[data-action]');
        if (!button) return;
        const path = locationOf(button);
        const group = at(path).logicGroup;
        if (button.dataset.action === 'remove') remove(path);
        else if (button.dataset.action === 'add') group.rules.push(blank('diagnosisKeywords'));
        else group.rules.push({ logicGroup: { mode: group.mode === 'ALL' ? 'ANY' : 'ALL', rules: [blank('diagnosisKeywords')] } });
        draw();
        changed();
    });
    host.addEventListener('input', event => {
        const control = event.target;
        const part = control.dataset.part;
        if (!part) return;
        const path = locationOf(control);
        const rule = at(path);
        const key = field(rule);
        const value = control.value.trim();
        if (part === 'mode') {
            rule.logicGroup.mode = value;
            draw();
        } else if (part === 'type') {
            const index = path.pop();
            at(path).logicGroup.rules[index] = blank(value);
            draw();
        } else if (part === 'text') {
            rule[key] = key === 'drugKeyword' ? value : [value];
        } else if (part === 'item') {
            const item = items[modules[key]].find(it => it.code === value);
            rule[key] = [{ itemCode: value, itemName: item?.name || '' }];
            draw();
        } else {
            const target = modules[key] ? rule[key][0] : rule;
            const prop = modules[key] ? part : key + (part === 'min' ? 'Min' : 'Max');
            if (value) target[prop] = Number(value);
            else delete target[prop];
            if (!Object.keys(rule).length) rule[key + 'Min'] = '';
            if (rule[key + 'Min'] === '' && rule[key + 'Max'] != null) delete rule[key + 'Min'];
        }
        preview();
        changed();
    });
    return {
        read: () => root && JSON.parse(JSON.stringify(root)),
        replace(group) { root = group ? JSON.parse(JSON.stringify(group)) : null; draw(); },
        problem, leaves, describe
    };
};
