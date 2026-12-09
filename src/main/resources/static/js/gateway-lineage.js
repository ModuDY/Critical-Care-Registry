(function () {
        'use strict';

        // 图层与边色：与后端 layers 顺序一致；色值与整站令牌同族。
        // 暗底上不能再用"浅底深字"的胶囊：五个浅色块并排会像五张贴纸贴在
        // 暗画布上，而且每块的明度都比画布高两档，视线全被块本身吸走。
        // 改成"深底 + 同族色描边 + 同族亮色字"：色相仍在，但明度压在
        // surface 一档，节点读起来是"嵌在画布里的格子"，不是浮起来的物件。
        var LAYER_STYLE = {
            source: { fill: '#1B1A16', stroke: '#8A6E33', text: '#FFC782' },
            stg: { fill: '#141B27', stroke: '#3C5A78', text: '#7CAFF1' },
            core: { fill: '#11201D', stroke: '#2E6A57', text: '#5ED8A8' },
            derived: { fill: '#191829', stroke: '#4B477E', text: '#A6A4FF' },
            view: { fill: '#16202A', stroke: '#3A4C5C', text: '#9FB3C6' }
        };
        var EDGE_STYLE = {
            extract: { color: '#7CAFF1', label: '抽取（含逐列映射）' },
            configured: { color: '#9FB3C6', label: '已发布待启用', dashed: true },
            dict: { color: '#A6A4FF', label: '字典同步' },
            load: { color: '#5ED8A8', label: '事实装载' },
            derive: { color: '#FFC782', label: '派生计算' },
            grain: { color: '#9FB3C6', label: '研究视图粒度' }
        };

        var GRAPH = null;         // 接口返回的原图
        var BY_ID = {};           // id → node
        var EDGES = [];           // 边数组（带索引）
        var ADJ_OUT = {};         // id → [edgeIdx]
        var ADJ_IN = {};          // id → [edgeIdx]
        var selectedNode = null;  // 当前选中节点 id
        var selectedEdge = null;  // 当前选中边索引

        function buildIndex(g) {
            BY_ID = {};
            EDGES = g.edges || [];
            ADJ_OUT = {};
            ADJ_IN = {};
            (g.nodes || []).forEach(function (n) { BY_ID[n.id] = n; });
            EDGES.forEach(function (e, i) {
                (ADJ_OUT[e.from] = ADJ_OUT[e.from] || []).push(i);
                (ADJ_IN[e.to] = ADJ_IN[e.to] || []).push(i);
            });
        }

        /**
         * 上下游追踪：从选中点出发沿边双向 BFS。
         * 血缘图是 DAG（无环是结构保证），但仍加 visited 防重——
         * 防御性写法，图出错时页面不死循环。
         */
        function trace(id) {
            var up = { nodes: {}, edges: {} };
            var down = { nodes: {}, edges: {} };
            function walk(start, adj, bag) {
                var queue = [start];
                var seen = {};
                seen[start] = true;
                while (queue.length) {
                    var cur = queue.shift();
                    (adj[cur] || []).forEach(function (ei) {
                        var e = EDGES[ei];
                        var next = adj === ADJ_OUT ? e.to : e.from;
                        bag.edges[ei] = true;
                        if (!seen[next]) {
                            seen[next] = true;
                            bag.nodes[next] = true;
                            queue.push(next);
                        }
                    });
                }
            }
            walk(id, ADJ_IN, up);
            walk(id, ADJ_OUT, down);
            return { up: up, down: down };
        }

        function render(g) {
            GRAPH = g;
            buildIndex(g);
            var slot = document.getElementById('graphSlot');
            var layers = g.layers || [];
            var nodes = g.nodes || [];
            if (!nodes.length) {
                slot.innerHTML = '<div class="empty-line">血缘数据为空。</div>';
                return;
            }

            // 按图层分列，列内顺序 = 接口顺序（后端已按声明顺序排好）
            var cols = layers.map(function () { return []; });
            var colIndex = {};
            layers.forEach(function (l, i) { colIndex[l.id] = i; });
            nodes.forEach(function (n) {
                var ci = colIndex[n.layer];
                if (ci === undefined) { ci = cols.length - 1; }
                cols[ci].push(n);
            });

            // 节点尺寸：宽度必须由容器反算，不能写死。
            // 原先固定 W=168 / GX=52，五列算下来 1088px，而卡片内容区只有
            // 724px（页宽 1186 - 侧栏 222 后，右边还钉着 340px 详情面板）——
            // 结果最右的「研究视图层」整个被卡片裁掉，读者看到的链路止于
            // 派生层，会以为血缘就画到这里。注释里写着「五层要在一屏装下」，
            // 但算式与容器宽度从来没有联系。
            // 现在按 slot 实际宽度反算 W，并给下限：真的窄到放不下时
            // 宁可横向滚动（.lg-wrap 有 overflow-x:auto），也要保证节点完整。
            var slotW = slot.clientWidth || 724;
            var GX = 24, PADX = 12, H = 40, GY = 12, PADY = 44;
            var W = Math.floor((slotW - PADX * 2 - GX * (cols.length - 1)) / cols.length);
            W = Math.max(104, Math.min(168, W));
            var ROUTE_Y = 28; // 路由通道高度：图层标题之下、首行节点之上
            // 截断长度跟着 W 走：写死 22 字在窄节点里会溢出到相邻列，
            // 在宽节点里又白白丢掉半行信息。
            // 比例取 7px/字符（不是理论上的 6px）：容器里若有字体回退，
            // 实际等宽字宽会到 6.6–6.9px，按 6px 算出的 16 字会溢出 1–2 字。
            // 中文按 11px/字同理。宁可早截一个字，也不让表名压在隔壁节点上——
            // 完整名在 tooltip 与详情面板里，不丢信息。
            var NAME_MAX = Math.max(8, Math.floor((W - 16) / 7));
            var SUB_MAX = Math.max(6, Math.floor((W - 16) / 11));
            var maxRows = 0;
            cols.forEach(function (c) { maxRows = Math.max(maxRows, c.length); });
            var pos = {};
            cols.forEach(function (c, ci) {
                c.forEach(function (n, ri) {
                    pos[n.id] = { x: PADX + ci * (W + GX), y: PADY + ri * (H + GY) };
                });
            });
            var vw = PADX * 2 + cols.length * W + (cols.length - 1) * GX;
            var vh = PADY * 2 + maxRows * H + Math.max(0, maxRows - 1) * GY + 20;

            var s = '<div class="lg-wrap"><svg width="' + vw + '" height="' + vh
                + '" viewBox="0 0 ' + vw + ' ' + vh + '" role="img" aria-label="血缘图">';
            // 箭头标记按边类型各配一个、显式着色：
            // fill:context-stroke 在部分浏览器（含院内旧版 Edge）不生效，
            // 会退回默认黑箭头悬浮在边上，看起来像乱纹
            s += '<defs>';
            Object.keys(EDGE_STYLE).forEach(function (k) {
                s += '<marker id="lgArrow-' + k + '" viewBox="0 0 8 8" refX="7" refY="4"'
                    + ' markerWidth="7" markerHeight="7" orient="auto-start-reverse">'
                    + '<path d="M0,0 L8,4 L0,8 z" style="fill:' + EDGE_STYLE[k].color + '"/></marker>';
            });
            s += '</defs>';

            // 图层标题：钉在列上方，长图滚动时仍知道这是哪一层
            layers.forEach(function (l, ci) {
                var x = PADX + ci * (W + GX);
                s += '<text x="' + x + '" y="' + (PADY - 4) + '" font-size="11"'
                    + ' style="fill:var(--sub);font-weight:600">' + CCR.escape(l.label) + '</text>';
            });

            // 边：先画，压在节点下
            EDGES.forEach(function (e, i) {
                var f = pos[e.from], t = pos[e.to];
                if (!f || !t) { return; }
                var st = EDGE_STYLE[e.kind] || EDGE_STYLE.grain;
                var x1 = f.x + W, y1 = f.y + H / 2, x2 = t.x, y2 = t.y + H / 2;
                // 跨列边（config 字典 → dim_item 这类）绕顶部路由通道：
                // 直线会横穿中间列的节点，从节点间隙露出的残段像乱纹
                var span = (colIndex[BY_ID[e.to].layer] || 0)
                    - (colIndex[BY_ID[e.from].layer] || 0);
                var d;
                if (span >= 2) {
                    d = 'M' + x1 + ',' + y1
                        + ' C' + (x1 + 30) + ',' + y1 + ' ' + (x1 + 30) + ',' + ROUTE_Y
                        + ' ' + (x1 + 54) + ',' + ROUTE_Y
                        + ' L' + (x2 - 54) + ',' + ROUTE_Y
                        + ' C' + (x2 - 30) + ',' + ROUTE_Y + ' ' + (x2 - 30) + ',' + y2
                        + ' ' + x2 + ',' + y2;
                } else {
                    var mx = (x1 + x2) / 2;
                    d = 'M' + x1 + ',' + y1 + ' C' + mx + ',' + y1 + ' '
                        + mx + ',' + y2 + ' ' + x2 + ',' + y2;
                }
                s += '<g class="lg-edge" data-idx="' + i + '">'
                    + '<title>' + CCR.escape(BY_ID[e.from].label + ' → ' + BY_ID[e.to].label
                        + '\n' + (e.note || '')) + '</title>'
                    + '<path d="' + d + '" fill="none"'
                    + ' style="stroke:' + st.color + '" stroke-width="1.4"'
                    + (st.dashed ? ' stroke-dasharray="5 4"' : '')
                    + ' marker-end="url(#lgArrow-' + (EDGE_STYLE[e.kind] ? e.kind : 'grain') + ')"/></g>';
            });

            // 节点
            nodes.forEach(function (n) {
                var p = pos[n.id];
                var st = LAYER_STYLE[n.layer] || LAYER_STYLE.view;
                var label = n.label.length > NAME_MAX
                    ? n.label.substring(0, NAME_MAX - 1) + '…' : n.label;
                var sub = (n.sub || '');
                sub = sub.length > SUB_MAX ? sub.substring(0, SUB_MAX - 1) + '…' : sub;
                s += '<g class="lg-node" data-id="' + CCR.escape(n.id) + '">'
                    + '<title>' + CCR.escape(n.label + (n.sub ? '\n' + n.sub : '')) + '</title>'
                    + '<rect x="' + p.x + '" y="' + p.y + '" width="' + W + '" height="' + H + '" rx="6"'
                    + ' style="fill:' + st.fill + ';stroke:' + st.stroke + '" stroke-width="1.2"/>'
                    + '<text x="' + (p.x + 10) + '" y="' + (p.y + 17) + '" font-size="10"'
                    + ' style="font-family:var(--mono);fill:' + st.text + '">'
                    + CCR.escape(label) + '</text>'
                    + '<text x="' + (p.x + 10) + '" y="' + (p.y + 33) + '" font-size="10"'
                    + ' style="fill:' + st.text + '">' + CCR.escape(sub) + '</text>'
                    + '</g>';
            });

            s += '</svg></div>';
            slot.innerHTML = s;

            /* 文字截断的兜底：字符宽度随字体回退变化，用常量估算总有偏差
               （本机实测 derived_apache2 这类 22 字符的等宽表名，按 7px/字符
               算出的 16 字仍然超出节点右边界 20 多像素）。渲染完拿
               getComputedTextLength() 实测，超宽就继续删字。
               这是唯一能保证不溢出的做法——估算再保守，也会在某个
               没装等宽字体的机器上破功，而溢出的表名会压到隔壁节点上，
               读者分不清它属于哪一列。 */
            var avail = W - 20;
            slot.querySelectorAll('.lg-node').forEach(function (g) {
                g.querySelectorAll('text').forEach(function (t) {
                    var full = t.textContent || '';
                    var i = full.length;
                    if (!i) { return; }
                    while (i > 1 && t.getComputedTextLength() > avail) {
                        i--;
                        t.textContent = full.substring(0, i - 1).replace(/…$/, '') + '…';
                    }
                });
            });

            document.getElementById('lgCount').textContent =
                nodes.length + ' 个节点 · ' + EDGES.length + ' 条链路';

            // 图例
            document.getElementById('graphLegend').innerHTML =
                Object.keys(EDGE_STYLE).map(function (k) {
                    return '<span class="li"><span class="sw" style="background:'
                        + EDGE_STYLE[k].color + '"></span>' + EDGE_STYLE[k].label + '</span>';
                }).join('');

            slot.querySelectorAll('.lg-node').forEach(function (el) {
                el.addEventListener('click', function () {
                    selectNode(el.getAttribute('data-id'));
                });
            });
            slot.querySelectorAll('.lg-edge').forEach(function (el) {
                el.addEventListener('click', function () {
                    selectEdge(Number(el.getAttribute('data-idx')));
                });
            });
        }

        /** 选中节点：上下游全亮、其余压暗，右侧出详情 */
        function selectNode(id) {
            selectedNode = id;
            selectedEdge = null;
            // 深链：选中状态进 URL——「这条链路的源头你点这里看」
            // 贴出去的链接自带上下文，不用口头描述找哪个节点
            try { location.hash = encodeURIComponent(id); } catch (e) { /* 非关键 */ }
            document.getElementById('lgClear').hidden = false;
            var t = trace(id);
            var keep = {};
            keep[id] = true;
            Object.keys(t.up.nodes).forEach(function (k) { keep[k] = true; });
            Object.keys(t.down.nodes).forEach(function (k) { keep[k] = true; });
            var keepEdges = {};
            Object.keys(t.up.edges).forEach(function (k) { keepEdges[k] = true; });
            Object.keys(t.down.edges).forEach(function (k) { keepEdges[k] = true; });

            document.querySelectorAll('.lg-node').forEach(function (el) {
                var nid = el.getAttribute('data-id');
                el.classList.toggle('lg-dim', !keep[nid]);
                el.classList.toggle('lg-hit', nid === id);
            });
            document.querySelectorAll('.lg-edge').forEach(function (el) {
                el.classList.toggle('lg-dim', !keepEdges[el.getAttribute('data-idx')]);
            });

            renderNodeDetail(id, t);
            scrollToNode(id);
        }

        /** 选中边：右侧出加工说明 / 逐列映射 */
        function selectEdge(idx) {
            selectedEdge = idx;
            selectedNode = null;
            try { location.hash = 'edge:' + idx; } catch (e) { /* 非关键 */ }
            document.getElementById('lgClear').hidden = false;
            document.querySelectorAll('.lg-node').forEach(function (el) {
                el.classList.remove('lg-dim');
                el.classList.remove('lg-hit');
            });
            document.querySelectorAll('.lg-edge').forEach(function (el) {
                el.classList.toggle('lg-dim',
                    el.getAttribute('data-idx') !== String(idx));
            });
            renderEdgeDetail(idx);
        }

        function clearSelection() {
            selectedNode = null;
            selectedEdge = null;
            try { history.replaceState(null, '', location.pathname); } catch (e) { /* 非关键 */ }
            document.getElementById('lgClear').hidden = true;
            document.querySelectorAll('.lg-node,.lg-edge').forEach(function (el) {
                el.classList.remove('lg-dim');
                el.classList.remove('lg-hit');
            });
            document.getElementById('detailSlot').innerHTML =
                '<div class="lg-empty"><p>点图中的<b>节点</b>看它的上下游链路；点<b>连线</b>看加工说明。</p>'
                + '<p>源→STG 的连线带逐列映射明细；STG→事实的连线带装载口径。</p></div>';
        }

        function scrollToNode(id) {
            var el = document.querySelector('.lg-node[data-id="' + id + '"]');
            if (el && el.scrollIntoView) {
                el.scrollIntoView({ block: 'nearest', inline: 'nearest' });
            }
        }

        /** 节点详情：档案 + 上游链路 + 下游链路（链路可点，继续跳转） */
        function renderNodeDetail(id, t) {
            var n = BY_ID[id];
            var st = LAYER_STYLE[n.layer] || LAYER_STYLE.view;
            var html = '<div class="lg-d-title">' + CCR.escape(n.label) + '</div>'
                + '<div class="lg-d-sub">' + CCR.escape(n.sub || '') + '</div>'
                + '<div style="margin-top:8px">' + layerTag(n.layer, st) + '</div>';

            var d = n.detail || {};
            var kv = [];
            Object.keys(d).forEach(function (k) {
                if (k === 'note') { return; }
                kv.push('<div class="k">' + CCR.escape(kvLabel(k)) + '</div>'
                    + '<div class="v">' + CCR.escape(String(d[k])) + '</div>');
            });
            if (kv.length) {
                html += '<div class="lg-d-sec"><div class="lg-d-sec-t">档案</div>'
                    + '<div class="lg-kv">' + kv.join('') + '</div></div>';
            }
            if (d.note) {
                html += '<div class="lg-d-sec"><div class="lg-d-sec-t">说明</div>'
                    + '<div class="lg-note">' + CCR.escape(d.note) + '</div></div>';
            }
            if (n.gatewayChannel) {
                html += '<p><button class="btn btn-sm" id="lineageChannelJump" type="button">打开对应通道</button></p>';
            }

            html += ioSection('上游（数据来源）', t.up, id, ADJ_IN, 'from');
            html += ioSection('下游（数据去向）', t.down, id, ADJ_OUT, 'to');
            document.getElementById('detailSlot').innerHTML = html;
            bindIoLinks();
            var jump = document.getElementById('lineageChannelJump');
            if (jump) jump.addEventListener('click', function () {
                document.dispatchEvent(new CustomEvent('gateway:channel', {detail: n.gatewayChannel}));
            });
        }

        /** 边详情：加工说明 + 逐列映射（抽取边才有 columns） */
        function renderEdgeDetail(idx) {
            var e = EDGES[idx];
            var st = EDGE_STYLE[e.kind] || EDGE_STYLE.grain;
            var html = '<div class="lg-d-title">' + CCR.escape(BY_ID[e.from].label)
                + ' <span style="color:' + st.color + '">→</span> '
                + CCR.escape(BY_ID[e.to].label) + '</div>'
                + '<div class="lg-d-sub">' + CCR.escape(st.label) + '</div>';
            if (e.note) {
                html += '<div class="lg-d-sec"><div class="lg-d-sec-t">加工说明</div>'
                    + '<div class="lg-note">' + CCR.escape(e.note) + '</div></div>';
            }
            if (e.columns && e.columns.length) {
                html += '<div class="lg-d-sec"><div class="lg-d-sec-t">逐列映射（'
                    + e.columns.length + ' 列）</div>'
                    + '<table class="lg-cols"><thead><tr><th>目标列</th><th>源表达式</th></tr></thead><tbody>'
                    + e.columns.map(function (c) {
                        return '<tr><td>' + CCR.escape(c.target) + '</td>'
                            + '<td>' + CCR.escape(c.source) + '</td></tr>';
                    }).join('')
                    + '</tbody></table></div>';
            }
            document.getElementById('detailSlot').innerHTML = html;
        }

        /** 上下游链路清单：每条边一行，点击跳转选中对应节点 */
        function ioSection(title, bag, selfId, adj, otherKey) {
            var idxs = Object.keys(bag.edges);
            if (!idxs.length) {
                return '<div class="lg-d-sec"><div class="lg-d-sec-t">' + title + '</div>'
                    + '<div class="lg-io"><span class="dir">无'
                    + (otherKey === 'from' ? '上游，是链路起点' : '下游，是链路终点')
                    + '</span></div></div>';
            }
            var rows = idxs.map(function (k) {
                var e = EDGES[Number(k)];
                var otherId = otherKey === 'from' ? e.from : e.to;
                var other = BY_ID[otherId];
                return '<div><a class="lg-link" data-id="' + CCR.escape(otherId) + '">'
                    + CCR.escape(other ? other.label : otherId) + '</a></div>';
            });
            return '<div class="lg-d-sec"><div class="lg-d-sec-t">' + title
                + '（' + idxs.length + ' 条）</div><div class="lg-io">' + rows.join('') + '</div></div>';
        }

        function bindIoLinks() {
            document.querySelectorAll('.lg-link').forEach(function (el) {
                el.addEventListener('click', function () {
                    selectNode(el.getAttribute('data-id'));
                });
            });
        }

        function layerTag(layer, st) {
            var names = { source: '源系统', stg: 'STG 层', core: '核心层',
                derived: '派生层', view: '研究视图' };
            return '<span style="display:inline-block;padding:2px 8px;border-radius:10px;'
                + 'font-size:11px;background:' + st.fill + ';color:' + st.text + '">'
                + (names[layer] || layer) + '</span>';
        }

        function kvLabel(k) {
            var m = { channel: '通道', cursor: '游标', chunkSize: '批量', scope: '取数范围',
                shards: '分片数', tables: '包含表', revision: '当前映射版本', schedule: '调度',
                batch: '最近批次', runRevision: '运行使用版本', runStatus: 'STG 抽取',
                rowCount: '落地行数', factStatus: '观测事实任务', backlog: '取数积压' };
            return m[k] || k;
        }

        /** 搜索：命中项加环；回车选中第一个命中并滚动过去 */
        function applySearch(q) {
            q = q.trim().toLowerCase();
            document.querySelectorAll('.lg-node').forEach(function (el) {
                el.classList.remove('lg-hit');
            });
            if (!q) { return []; }
            var hits = [];
            document.querySelectorAll('.lg-node').forEach(function (el) {
                var id = el.getAttribute('data-id');
                var n = BY_ID[id];
                var text = (n.label + ' ' + (n.sub || '')).toLowerCase();
                if (text.indexOf(q) >= 0) {
                    el.classList.add('lg-hit');
                    hits.push(id);
                }
            });
            return hits;
        }

        document.getElementById('lgSearch').addEventListener('input', function (ev) {
            applySearch(ev.target.value);
        });
        document.getElementById('lgSearch').addEventListener('keydown', function (ev) {
            if (ev.key === 'Enter') {
                var hits = applySearch(ev.target.value);
                if (hits.length) {
                    selectNode(hits[0]);
                }
            }
        });
        document.getElementById('lgClear').addEventListener('click', clearSelection);

        var refreshRequest = 0;
        async function refreshLineage(node) {
            var request = ++refreshRequest;
            var slot = document.getElementById('lineageNotice');
            slot.replaceChildren();
            try {
                var g = await CCR.api('/api/lineage');
                if (request !== refreshRequest) return;
                if (g.gatewayWarning) slot.appendChild(CCR.warnNotice(g.gatewayWarning));
                var hash = '';
                try { hash = decodeURIComponent(location.hash.slice(1)); } catch (_) {}
                var preferred = node || selectedNode || hash;
                render(g);
                if (BY_ID[preferred]) selectNode(preferred);
                else if (/^edge:\d+$/.test(preferred) && EDGES[Number(preferred.slice(5))]) selectEdge(Number(preferred.slice(5)));
            } catch (e) {
                if (request !== refreshRequest) return;
                slot.appendChild(CCR.errorNotice('血缘数据加载失败：' + (e.detail || e.message)));
            }
        }
        document.addEventListener('gateway:lineage', function (event) { refreshLineage(event.detail); });
    })();
