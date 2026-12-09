(function () {
        'use strict';
        var root = '/api/etl/gateway';
        var byId = function (id) { return document.getElementById(id); };
        var form = byId('gatewayForm');
        var publish = byId('gatewayPublish');
        var current = null;
        var data = {sources:[], mappings:[], published:[]};
        var busy = false;
        var fieldRequest = 0;
        var columns = [];
        var fields = [
            ['recordId', 'src_record_id', '稳定的记录唯一键', 'key', ['id','record_no','record_id']],
            ['patientId', 'src_patient_id', '已对齐的 ICU 停留来源键', '', ['patient_id','encounter_key']],
            ['itemCode', 'item_code', '科研观测字典中的项目编码', '', ['item_code','metric_code']],
            ['itemValue', 'item_value', '原始数值或文本', '', ['item_value','value_text','result_value','reading']],
            ['itemUnit', 'item_unit', '与指标口径一致的单位', '', ['item_unit','unit_code','unit']],
            ['itemTime', 'item_time', '临床观测时点', 'time', ['item_time','event_time','measured_at','measured']],
            ['isAuto', 'is_auto', '0 手工 / 1 设备', '', ['is_auto','input_type']],
            ['cursorTime', '增量时间', '用更新时间或写入时间，配合记录键续抽', 'time', ['update_time','updated_at','create_time','changed','updated']]
        ];
        var states = {READY:'可检查连接', PREVIEW_ONLY:'现用源库 · 可试抽', UNBOUND:'已登记 · 待绑定',
            UNSUPPORTED:'当前无抽取驱动适配', DISABLED:'已停用'};

        function field(name) { return form.elements.namedItem(name); }
        function selectedSource() {
            return data.sources.find(function (row) { return row.code === field('sourceCode').value; });
        }

        function sourceStatus(row) { return states[row.state] || row.type; }

        function drawSources() {
            var list = byId('gatewaySources');
            list.replaceChildren();
            if (!data.sources.length) list.textContent = '暂无源库，请在「管理数据源」登记并选择用途「源库」。';
            data.sources.forEach(function (source) {
                var button = document.createElement('button');
                button.type = 'button';
                button.className = 'btn';
                button.setAttribute('aria-pressed', String(source.code === field('sourceCode').value));
                var sub = document.createElement('small');
                sub.textContent = source.type + ' · ' + sourceStatus(source);
                button.append(source.name, sub);
                button.addEventListener('click', function () {
                    if (busy || field('sourceCode').value === source.code) return;
                    field('sourceCode').value = source.code;
                    setSourceTables();
                });
                list.appendChild(button);
            });
        }

        function sourceMeta(message) {
            var source = selectedSource();
            var slot = byId('gatewaySourceMeta');
            var callout = document.createElement('p');
            callout.textContent = source ? source.name + '（' + source.code + '） · ' + sourceStatus(source)
                + (message ? '。' + message : '') : '请选择数据源和授权的表或视图。';
            slot.replaceChildren(callout);
            if (source && source.state === 'PREVIEW_ONLY') {
                var reference = document.createElement('p');
                reference.textContent = '这里可检查现有观测表和试抽。新增正式通道请选独立授权的源库。';
                slot.appendChild(reference);
            }
            if (source) {
                data.published.filter(function (channel) { return channel.mapping.sourceCode === source.code; }).forEach(function (channel) {
                    var run = channel.latestRun;
                    var button = document.createElement('button');
                    button.type = 'button';
                    button.className = 'btn btn-sm';
                    button.textContent = channel.mapping.channelCode + (run ? ' · 最近批次 ' + run.batch
                        + (run.count == null ? ' · 抽取失败' : ' · 落地 ' + run.count + ' 条') : ' · 等待运行');
                    button.addEventListener('click', function () { if (!busy) select(channel.mapping.channelCode); });
                    slot.appendChild(button);
                });
            }
            if (source && source.state === 'UNBOUND') {
                var hint = document.createElement('p');
                hint.textContent = '请在服务端 etl.gateway.sources 下绑定该编码、只读连接、Schema 和授权对象。配置生效后刷新本页。';
                slot.appendChild(hint);
                var details = document.createElement('details');
                var title = document.createElement('summary');
                title.textContent = '展开绑定示例';
                var sample = document.createElement('pre');
                sample.className = 'ds-ex-code';
                var url = source.type === 'DM8' ? 'jdbc:dm://<HOST>:<PORT>' : 'jdbc:mariadb://<HOST>:<PORT>/<DATABASE>';
                sample.textContent = 'etl:\n  gateway:\n    sources:\n      ' + JSON.stringify('[' + source.code + ']') + ':\n'
                    + '        url: ' + JSON.stringify(url) + '\n        username: "${CCR_SOURCE_USER}"\n'
                    + '        password: "${CCR_SOURCE_PASSWORD}"\n        schema: "<SCHEMA>"\n'
                    + '        tables: ["<APPROVED_VIEW>"]';
                details.append(title, sample);
                slot.appendChild(details);
                var link = document.createElement('a');
                link.href = '#source-config';
                link.textContent = '查看该登记的连接资料';
                link.addEventListener('click', function () {
                    byId('dsCard').open = true;
                    document.dispatchEvent(new CustomEvent('gateway:editSource', {detail: source.code}));
                });
                slot.appendChild(link);
            }
            if (columns.length) {
                var columnDetails = document.createElement('details');
                var summary = document.createElement('summary');
                summary.textContent = '实际源字段（' + columns.length + ' 列）';
                var list = document.createElement('ul');
                list.className = 'gateway-column-list';
                columns.forEach(function (column) {
                    var item = document.createElement('li');
                    item.textContent = column.name + ' · ' + column.type;
                    list.appendChild(item);
                });
                columnDetails.append(summary, list);
                slot.appendChild(columnDetails);
            }
        }

        function compatible(spec, column) { return !spec[3] || spec[3] === column.role; }

        function drawMapping(keep) {
            var body = byId('gatewayMappingRows');
            body.replaceChildren();
            fields.forEach(function (spec) {
                var row = document.createElement('tr');
                var target = document.createElement('th');
                target.scope = 'row';
                var label = document.createElement('label');
                label.htmlFor = 'gatewayMap-' + spec[0];
                label.textContent = spec[1];
                var note = document.createElement('small');
                note.textContent = spec[2];
                target.append(label, note);
                var cell = document.createElement('td');
                var picker = document.createElement('select');
                picker.name = spec[0];
                picker.id = label.htmlFor;
                picker.required = true;
                picker.disabled = !columns.length;
                picker.add(new Option('选择源字段', ''));
                var previous = keep && keep[spec[0]];
                columns.filter(function (column) { return compatible(spec, column); }).forEach(function (column) {
                    picker.add(new Option(column.name + ' · ' + column.type, column.name));
                    if (previous && column.name.toLowerCase() === previous.toLowerCase()) picker.value = column.name;
                });
                cell.appendChild(picker);
                row.append(target, cell);
                body.appendChild(row);
            });
            updateActions();
        }

        function clearResults() {
            byId('gatewayPreviewResult').replaceChildren();
            byId('gatewayQueryResult').replaceChildren();
            byId('gatewayQueryResult').hidden = true;
        }

        function normalizedTime(value) {
            var raw = String(value || '');
            if (/^.{16}$/.test(raw)) return raw + ':00';
            return raw.replace(/\.0+$/, '');
        }

        function updateActions() {
            var source = selectedSource();
            var table = !!(source && source.available && field('sourceTable').value);
            var ready = table && columns.length > 0;
            byId('gatewayReadColumns').disabled = !table;
            byId('gatewaySuggest').disabled = !ready;
            byId('gatewayQuery').disabled = !ready;
            byId('gatewayPreview').disabled = !ready;
            byId('gatewaySave').disabled = !ready || source.state === 'PREVIEW_ONLY';
            var values = formValue();
            publish.disabled = !ready || !current || current.status !== 'DRAFT'
                || !Object.keys(current.mapping).every(function (key) {
                    var saved = current.mapping[key];
                    return key === 'startTime' ? normalizedTime(values[key]) === normalizedTime(saved)
                        : String(values[key]).toLowerCase() === String(saved).toLowerCase();
                });
        }

        function suggestFields() {
            fields.forEach(function (spec) {
                var picker = field(spec[0]);
                if (picker.value) return;
                var matches = columns.filter(function (column) {
                    return compatible(spec, column) && spec[4].includes(column.name.toLowerCase());
                });
                if (matches.length === 1) picker.value = matches[0].name;
            });
            clearResults();
            updateActions();
        }

        async function readColumns(keep, suggest) {
            var requestId = ++fieldRequest;
            var code = field('sourceCode').value;
            var table = field('sourceTable').value;
            columns = [];
            clearResults();
            drawMapping();
            if (!table || !selectedSource() || !selectedSource().available) { sourceMeta(); return; }
            sourceMeta('正在验证只读连接并读取结构');
            try {
                var result = await CCR.api(root + '/sources/' + encodeURIComponent(code) + '/tables/'
                    + encodeURIComponent(table) + '/columns');
                if (requestId !== fieldRequest) return;
                columns = result.columns || [];
                drawMapping(keep);
                if (suggest) suggestFields();
                sourceMeta(columns.length ? '只读连接已验证' : '未发现可映射的列');
            } catch (e) {
                if (requestId === fieldRequest) sourceMeta(e.detail || e.message);
            }
        }

        function showQueries(result) {
            var slot = byId('gatewayQueryResult');
            slot.replaceChildren();
            slot.hidden = false;
            [['试抽 SQL', result.preview], ['正式抽取 SQL', result.run]].forEach(function (entry, index) {
                var details = document.createElement('details');
                details.open = index === 0;
                var summary = document.createElement('summary');
                summary.textContent = entry[0];
                var sql = document.createElement('pre');
                sql.className = 'ds-ex-code';
                sql.textContent = entry[1].initialSql + '\n起始时间参数：' + entry[1].initialParameter
                    + '\n\n续抽：\n' + entry[1].continuationSql + '\n参数顺序：水位时间、水位时间、记录键。';
                details.append(summary, sql);
                slot.appendChild(details);
            });
        }

        function openGraph(node) {
            document.dispatchEvent(new CustomEvent('gateway:lineage', {detail:node}));
            byId('gatewayLineageSection').scrollIntoView({block:'start'});
        }

        function notice(message, failed) {
            byId('gatewayNotice').replaceChildren(failed ? CCR.errorNotice(message) : CCR.warnNotice(message));
        }

        function request(path, body) {
            var opt = {method:'POST'};
            if (body) {
                opt.headers = {'Content-Type':'application/json'};
                opt.body = JSON.stringify(body);
            }
            return CCR.api(root + path, opt);
        }

        function formValue() {
            return Object.fromEntries(Array.from(new FormData(form), function (entry) { return [entry[0], entry[1].trim()]; }));
        }

        async function perform(action) {
            if (busy) return;
            busy = true;
            try { await action(); }
            catch (e) { notice(e.detail || e.message, true); }
            finally { busy = false; }
        }

        function showHistory(code) {
            var card = byId('gatewayHistoryCard');
            var slot = byId('gatewayHistory');
            byId('gatewayRunMapping').replaceChildren();
            card.hidden = !code;
            if (!code) return;
            slot.textContent = '加载中…';
            CCR.api(root + '/' + encodeURIComponent(code) + '/runs').then(function (result) {
                if (!current || current.mapping.channelCode !== code) return;
                if (!result.rows.length) { slot.textContent = '还没有运行批次。'; return; }
                slot.innerHTML = '<table><thead><tr><th>批次</th><th>映射版本</th><th>STG 抽取</th>'
                    + '<th>落地行数</th><th>观测事实任务</th><th>开始时间</th><th>说明</th></tr></thead><tbody>'
                    + result.rows.map(function (row) {
                        var fact = {ready:'待执行', running:'执行中', success:'成功', failed:'失败', paused:'暂停', skipped:'跳过'};
                        return '<tr><td>' + CCR.escape(row.batch) + '</td><td><button class="btn btn-sm" type="button" data-version="'
                            + Number(row.revision) + '">v' + Number(row.revision) + '</button></td>'
                            + [row.status === 'SUCCESS' ? '成功' : '失败', row.count ?? '—', fact[row.factStatus] || '无同批任务状态',
                            row.started, row.error || (row.more ? '有剩余，下一批继续' : '')].map(function (value) {
                            return '<td>' + CCR.escape(String(value)) + '</td>';
                        }).join('') + '</tr>';
                    }).join('') + '</tbody></table>';
                slot.querySelectorAll('[data-version]').forEach(function (button) {
                    button.addEventListener('click', function () {
                        perform(async function () {
                            var version = await CCR.api(root + '/' + encodeURIComponent(code) + '/versions/' + button.dataset.version);
                            if (!current || current.mapping.channelCode !== code) return;
                            var m = version.mapping;
                            var fields = ['recordId', 'patientId', 'itemCode', 'itemValue', 'itemUnit', 'itemTime', 'isAuto', 'cursorTime'];
                            var details = '<p class="caption">运行使用的 v' + Number(version.revision) + ' 映射 · '
                                + CCR.escape(m.sourceCode) + ' / ' + CCR.escape(m.sourceTable) + '</p><dl>';
                            fields.forEach(function (key) {
                                var label = form.elements.namedItem(key).labels[0].textContent.trim();
                                details += '<dt>' + CCR.escape(label) + '</dt><dd>' + CCR.escape(m[key]) + '</dd>';
                            });
                            byId('gatewayRunMapping').innerHTML = details + '</dl>';
                        });
                    });
                });
            }).catch(function (e) {
                if (current && current.mapping.channelCode === code) slot.textContent = e.detail || e.message;
            });
        }

        function fillSourcePicker(preferred) {
            var picker = field('sourceCode');
            picker.replaceChildren(new Option('选择数据源', ''));
            data.sources.forEach(function (source) {
                picker.add(new Option(source.name + ' · ' + sourceStatus(source), source.code));
            });
            if (preferred) picker.value = preferred;
            else if (data.sources.length === 1) picker.selectedIndex = 1;
        }

        function select(code) {
            current = data.mappings.find(function (row) { return row.mapping.channelCode === code; }) || null;
            var active = data.published.find(function (row) { return row.mapping.channelCode === code; });
            form.reset();
            var mapping = current && current.mapping;
            fillSourcePicker(mapping && mapping.sourceCode);
            if (mapping) {
                field('channelCode').value = mapping.channelCode;
                field('startTime').value = mapping.startTime;
            }
            byId('gatewayState').textContent = current
                ? ('版本 ' + current.revision + (current.status === 'DRAFT' ? ' · 草稿' : ' · 已发布')
                    + (active ? ' · 当前发布版本 ' + active.revision + (active.scheduled ? ' · 调度已选用' : ' · 待部署选用') : ''))
                : '新建观测通道';
            byId('gatewayLineage').hidden = !active;
            showHistory(current && code);
            return setSourceTables(mapping && mapping.sourceTable, mapping);
        }

        function setSourceTables(keep, mapping) {
            var source = selectedSource();
            var tables = field('sourceTable');
            tables.replaceChildren(new Option('选择已授权的表或视图', ''));
            (source && source.available ? source.tables : []).forEach(function (table) { tables.add(new Option(table, table)); });
            if (keep) tables.value = keep;
            else if (tables.options.length === 2) tables.selectedIndex = 1;
            drawSources();
            return readColumns(mapping, !mapping);
        }

        async function load(code) {
            data = await CCR.api(root);
            var list = byId('gatewayChannels');
            list.replaceChildren();
            data.mappings.forEach(function (row) {
                var button = document.createElement('button');
                button.type = 'button';
                button.className = 'btn';
                button.textContent = row.mapping.channelCode + ' · v' + row.revision + (row.status === 'DRAFT' ? ' · 草稿' : '');
                button.addEventListener('click', function () { if (!busy) select(row.mapping.channelCode); });
                list.appendChild(button);
            });
            byId('gatewayContent').hidden = false;
            await select(code || (data.mappings[0] && data.mappings[0].mapping.channelCode));
        }

        async function refreshSources(preferred) {
            var result = await CCR.api(root);
            var values = formValue();
            data.sources = result.sources;
            var changed = preferred && !current && preferred !== values.sourceCode;
            fillSourcePicker(changed ? preferred : values.sourceCode);
            await setSourceTables(changed ? null : values.sourceTable, changed ? null : values);
        }

        byId('gatewayNew').addEventListener('click', function () { if (!busy) select(null); });
        form.addEventListener('input', function () { clearResults(); updateActions(); });
        field('sourceCode').addEventListener('change', function () { setSourceTables(); });
        field('sourceTable').addEventListener('change', function () { readColumns(null, true); });
        byId('gatewayReadColumns').addEventListener('click', function () { readColumns(formValue(), false); });
        byId('gatewaySuggest').addEventListener('click', suggestFields);
        byId('gatewayRefreshSources').addEventListener('click', function () { perform(refreshSources); });
        byId('gatewayManage').addEventListener('click', function () { byId('dsCard').open = true; });
        byId('gatewayGraph').addEventListener('click', function (event) { event.preventDefault(); openGraph(); });
        byId('gatewayLineage').addEventListener('click', function () { if (current) openGraph('gateway:' + current.mapping.channelCode); });
        byId('gatewayQuery').addEventListener('click', function () {
            if (!form.reportValidity()) return;
            perform(async function () { showQueries(await request('/query', formValue())); });
        });
        document.addEventListener('gateway:sourcesChanged', function (event) {
            perform(function () { return refreshSources(event.detail); });
        });
        document.addEventListener('gateway:channel', function (event) {
            if (busy) return;
            select(event.detail);
            byId('gatewayContent').scrollIntoView({block:'start'});
        });
        byId('gatewayPreview').addEventListener('click', function () {
            if (!form.reportValidity()) return;
            perform(async function () {
                var result = await request('/preview', formValue());
                var summary = '试抽 ' + result.sampleRows + ' 条。可入仓 ' + result.accepted + '，过滤 '
                    + result.filtered + '，需隔离 ' + result.quarantined + '。';
                if (!result.accepted || result.quarantined) summary += '请检查起点、患者键、观测字典和映射后再发布。';
                byId('gatewayPreviewResult').replaceChildren(!result.accepted || result.quarantined
                    ? CCR.errorNotice(summary) : CCR.warnNotice(summary));
            });
        });
        form.addEventListener('submit', function (event) {
            event.preventDefault();
            perform(async function () {
                var saved = await request('/draft', formValue());
                await load(saved.mapping.channelCode);
                notice('已保存草稿 v' + saved.revision, false);
            });
        });
        publish.addEventListener('click', function () {
            if (!current || !window.confirm('发布当前草稿？部署已选用此通道时，新批次将使用该版本。')) return;
            perform(async function () {
                var saved = await request('/' + encodeURIComponent(current.mapping.channelCode) + '/versions/' + current.revision + '/publish');
                await load(saved.mapping.channelCode);
                document.dispatchEvent(new CustomEvent('gateway:lineage', {detail:'gateway:' + saved.mapping.channelCode}));
                notice('已发布 v' + saved.revision + '，同页血缘已更新。', false);
            });
        });
        (async function () {
            var session = await CCR.shell('gateway');
            if (!session || session.role !== 'ADMIN') {
                byId('dsCard').hidden = true;
                byId('gatewayLineageSection').hidden = true;
                notice('数据接入工作台仅对管理员开放。', true);
                return;
            }
            if (location.hash === '#source-config') byId('dsCard').open = true;
            document.dispatchEvent(new Event('gateway:boot'));
            document.dispatchEvent(new CustomEvent('gateway:lineage'));
            var params = new URLSearchParams(location.search);
            await perform(function () { return load(params.get('channel')); });
            if (params.get('view') === 'lineage') byId('gatewayLineageSection').scrollIntoView();
        })();
    })();
