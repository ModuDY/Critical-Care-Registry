# UI 结构统一规范（草案 v1）

> 状态：**待评审**，本文件只描述结构与尺寸，不改动任何 `.html / .css / .js`。
> 范围：`src/main/resources/static/app/` 下 15 个页面 + `src/main/resources/static/css/app.css`。
> 基线：视觉规范 v4.0「墨蓝学术」（app.css 文件头 1–18 行）。**不换风格，只修结构。**

---

## 0. 结论摘要

用户说的"不好看"不是配色问题，是三类结构错位，全站共 **71 处**可点名缺陷：

| 类别 | 处数 | 根因一句话 |
|---|---|---|
| 栅格 | 20 | 每个页面自己写一套 `repeat(auto-fit, minmax(…)` —— 全站 **8 种不同最小宽**（150/190/220/230/240/258/2 列/3 列）+ 1 处根本没有定义，列数随视口变，字段数从不与列数对齐 |
| 说明错位 | 17 | 解释性小字被 `margin-left:auto` / 尾随 flex 项推到行的最右端，离被解释的控件一整屏；另有 3 页提示条结构写错 |
| 表注位置 | 8 | 15 页中只有 2 页有 `#tableNote` 槽；其中 cohort 把 3 条口径说明全部放在表格**上方**，与同文件 300–301 行注释自相矛盾 |
| 空状态 | 13 | `.empty` 有 13 种内联 `padding` 覆盖值（16/18/20/24/32/40/56px），未填条件时单块占 180–236px |
| 主按钮 | 13 | 5 个页面主操作与次操作同尺寸并排；3 个页面完全没有主操作；charts 的 12 个按钮丢了 `.btn` 基类 |

逐页分布见 §2 末尾汇总表。

3 个必须先修的**硬缺陷**（不是审美问题，是坏的）：

1. `admin.html` 用了 6 次 `.pf-grid`，但本页**没有 `<style>` 块**，`.pf-grid` 只定义在 `projects.html:87` → admin 的 5 张表单全部退化为整列堆叠。
2. `charts.html:62-65 / 86-89 / 110-113` 共 12 个按钮写成 `class="btn-xs"`（缺 `.btn`）→ 没有 border/background/font-family，渲染成浏览器默认按钮。
3. `admin.html:217`、`notify.html:419`、`topics.html:342` 的提示条用 `.notice-body`，而 app.css 的结构契约是 `.notice > .k` + `.notice > .b` → 这 3 处提示条没有色条标签、内部 `<p>` 带 UA 的 16px 外边距。

---

## 1. 现状盘点（读 `app.css` 全文，1680 行）

### 1.1 令牌表

| 变量 | 值 | 用途 / 限制（来自源码注释） | 行 |
|---|---|---|---|
| `--navy` | `#1B3A5C` | 主色。主按钮底、链接、进度条 | 26 |
| `--navy-hover` | `#142C46` | 主按钮 hover | 27 |
| `--navy-active` | `#0E2135` | 主按钮 active | 28 |
| `--navy-tint` | `#EEF2F6` | 选中行底、树节点 hover | 29 |
| `--navy-line` | `#C9D6E2` | 着色框边、提示条左色条 | 30 |
| `--brass` | `#9A7B3F` | **只允许三处**：侧栏品牌下细线、当前页标记、登录页封面装饰。不承担交互含义，不得用于按钮/链接/状态 | 35 |
| `--brass-text` | `#8F7238` | 11px 章号文字（AA 4.53:1） | 36 |
| `--brass-soft` | `#C4A46A` | 深底上的铜（导航激活图标） | 38 |
| `--teal` | `#14605C` | 图表色序第 2 位，仅图形 | 43 |
| `--teal-deep` | `#0E4A47` | 青系**文字**必须用这一档 | 44 |
| `--ok` / `--ok-bg` / `--ok-text` | `#2E7D5B` / `#EDF3EF` / `#1B5840` | 语义成功；文字必须用 `-text` | 47–49 |
| `--warn` / `--warn-bg` / `--warn-text` | `#B0742A` / `#F8F2E8` / `#7D4E12` | 语义警告 | 50–52 |
| `--bad` / `--bad-bg` / `--bad-text` | `#A8443F` / `#F9EFEE` / `#8C2F2B` | 语义失败 | 53–55 |
| `--ink` | `#16222E` | 标题、度量值 | 58 |
| `--ink-2` | `#24313F` | 次级标题 | 59 |
| `--text` | `#1C2A38` | 控件内文字 | 60 |
| `--text-2` | `#3C4C5E` | 正文、表格内容 | 61 |
| `--sub` | `#59697B` | 字段标签、表头、必读说明（白底 5.63:1） | 62 |
| `--muted` | `#93A0AE` | **仅时间戳与占位符，不得承载信息** | 63 |
| `--line` | `#D8DFE6` | 分节线、控件边框 | 64 |
| `--line-2` | `#EDF0F3` | 行分隔线 | 65 |
| `--paper` / `--card` | `#FFFFFF` | 主区就是纸，不铺灰底 | 66–67 |
| `--input-bg` | `#FFFFFF` | 控件底 | 68 |
| `--fs-note` | `12.5px` | 读者真要读的口径（表注、度量第三行） | 77 |
| `--fs-micro` | `11.5px` | 只留给扫一眼的微注 | 78 |
| `--r` / `--r-sm` | `3px` / `2px` | 形状：小圆角 | 82–83 |
| `--side-w` | `256px` | 侧栏宽 | 86 |
| `--side-bg` / `--side-line` / `--side-text` / `--side-text-dim` / `--side-active-text` | `#14283D` / `#2A4058` / `#C3CFDB` / `#8B9AAC` / `#FFFFFF` | 侧栏 | 87–91 |
| `--shadow-pop` | `0 16px 44px rgba(20,40,61,.18)` | **唯一允许的两处阴影**：弹层与吸顶元素。内容不用阴影 | 94 |
| `--sans` / `--serif` / `--mono` | 系统字体栈 | **不加载任何外部字体**（内网约束） | 96–98 |

**结论**：令牌够用，不需要新增任何色值。所有"边界感不足"的问题都能用既有令牌解决（见 §3.3）。

### 1.2 表单相关类现状

| 类 | 行 | 规格 | 使用者 |
|---|---|---|---|
| `.field` | 845 | `margin-bottom: 18px` | 全部含表单页 |
| `.field label` | 847–853 | `display:block; 11.5px; color:--sub; margin-bottom:6px` | 全站 |
| `.field label .req` | 855 | `color: --bad-text; margin-left:2px` | 全站（但 datasets/pack/projects 又各自重写了一次 `.req`） |
| 控件基样式 | 857–877 | `.field input[type=text\|password\|number\|date]`, `select`, `textarea`, `.form-input` → `width:100%; height:36px; padding:0 10px; 13px; border:1px solid --line; radius:--r-sm; appearance:none` | 全站 |
| `.field textarea` | 879 | `height:auto; padding:9px 10px; line-height:1.65; resize:vertical` | 全站 |
| `.field select` | 882–890 | 两条 `linear-gradient` 画箭头，`background-position: calc(100% - 14px) 15px` | 全站 |
| focus | 892–898 | `border-color:--navy; box-shadow:0 0 0 3px rgba(27,58,92,.09)` | 全站 |
| placeholder | 900–901 | `color: --muted` | 全站 |
| disabled | 903–904 | `background:#F5F7F9; color:--muted` | 部分 |
| `.range` | 907–910 | `display:flex; gap:6px`，`> span` 12px `--muted` | cohort 9 处 |
| `.chk` | 912–926 | `inline-flex; gap:6px; 12.5px`，checkbox 13×13 `accent-color:--navy` | cohort 3 处 |
| `.form-grid` | 929–937 | `repeat(auto-fit, minmax(220px,1fr)); gap:18px 20px; align-items:end` | **仅 workspace.html:629 用过 1 次** |
| `.form-actions` | 939–948 | `flex; gap:10px; margin-top:22; padding-top:18; border-top:1px solid --line-2`；`.spacer{margin-left:auto}` | **0 次使用**（各页自己写 `.xx-actions`） |
| `.form-error` | 951–959 | 左侧 3px 红条 + `--bad-bg` | **0 次使用**（各页都用 `.filter-error`） |
| `.filter-error` | 962–971 | 同 `.form-error` 的重复实现 | 8 处 |

**关键缺口**：
- `app.css` 里**没有"说明小字"类**（`.field-hint` 不存在），所以每个页面自己造：`.item-hint`(cohort:359)、`.pk-hint`(pack:185)、`.nt-hint`(notify:337)、`.tp-hint`(topics:289)、`.ds-hint`(settings:254)、`.v-stats`(variables:100) —— **6 份等价实现**，其中只有 pack 与 settings 的位置是对的。
- `app.css` 里**没有网格内 `.field` 归零的契约**。6 个页面各写一次 `.xx-grid .field { margin:0 }`（baseline:86、cohort:316、datasets:98、pack:182、projects:93 = 5 处），而 notify / topics / settings **漏了**，导致这三页网格纵向节奏是 14+18=32px、横向 16px。

### 1.3 按钮层级类

| 类 | 行 | 高度 | 内边距 | 字号 | 字重 | 底色/边 | 用在哪 |
|---|---|---|---|---|---|---|---|
| `.btn` | 785–804 | 34px | `0 15px` | 13px | 400 | `#FFF` / `--line` | 全站次操作 |
| `.btn-primary` | 807–815 | 34px | 同上 | 13px | **500** | `--navy` / `--navy` | 全站主操作 |
| `.btn-danger` | 825–827 | 34px | 同上 | — | — | 文字转 `--bad-text` | **0 次**（死） |
| `.btn-sm` | 829 | 28px | `0 10px` | 12px | — | 继承 | cohort 3、notify 3、topics 1 |
| `.btn-xs` | 835 | 26px | `0 9px` | 12px | — | 继承 | charts 12（**全部缺 `.btn`**）、settings 1 |
| `.btn-block` | 837 | — | — | — | — | — | **0 次**（死） |
| `.link-btn` | 377–398 | 行内 | 0 | 13px | — | 无 | 20 处（侧栏退出、展开、跳转） |

**层级差实测**：主 / 次之间**只差底色与 500 字重**，高度、内边距、字号完全相同。在 1 倍屏上，一个 34px 高、13px 字的墨蓝块与白块并排，"主"只靠颜色区分 —— 这是"查询按钮不突出"的直接原因。

### 1.4 表格相关类

| 类 | 行 | 规格 |
|---|---|---|
| `table` | 657–662 | `width:100%; border-collapse:collapse; 13.5px; background:transparent` |
| `thead th` | 664–678 | `11.5px; weight:500; color:--sub; padding:0 20px 9px 0; border-bottom:1px solid --line; nowrap; vertical-align:bottom` |
| `tbody td` | 680–689 | `padding:13px 20px 13px 0; color:--text-2; border-bottom:1px solid --line-2` |
| 行 hover | 690 | `#FAFBFC` |
| `td.num, th.num` | 693 | `text-align:right`（等宽靠 `.num`） |
| `.cell-sub` | 696–701 | 12px `--sub`，格内第二行 |
| `.cell-code` | 703–709 | 11px mono `--muted`，格内编码 |
| `.table-wrap` | 712 | `padding:0`（**空壳类**：除 admin 4 处、settings 2 处外无作用） |
| `.table-foot` | 714–722 | `margin-top:14; padding-top:12; border-top:1px --line-2; 11.5px --sub` —— **0 次使用（死）** |
| `.caption` | 524–533 | `margin:10px 0 0; var(--fs-note)=12.5px; line-height:1.7; color:--sub; max-width:88ch`；`b` → weight 500 `--ink-2` |
| `.empty` | 1028–1078 | `padding:56px 0 48px`；`.t` 衬线 15px/600 `--ink-2`；`.d` 12.5px `--sub` `max-width:52ch`；`.acts` margin-top 16 |
| `.empty .icon` | 1043–1063 | 40×30 空心方框 —— **0 次使用（死）** |

**表注位置实测**：

| 页面 | 表注槽 | 位置 | 与表格顺序 |
|---|---|---|---|
| cohort | `#resultNote`(286) `#coverageNote`(291) `#itemCoverageNote`(298) `#tableNote`(302) | 前 3 个在 `#tableSlot`(299) **之前** | ❌ 3 上 1 下 |
| baseline | `#tableNote`(70) | `#tableSlot`(69) 之后 | ✅ |
| charts | `.caption` ×11 | `.figure` 之后 | ✅ |
| etl / projects / quality / datasets / variables / pack / topics / notify / admin / dashboard | 无 `#tableNote` 槽 | 由 JS 直接拼在 `<table>` 后面 | ⚠️ 无统一出口 |

### 1.5 死样式清单（`app.css` 内 0 次引用）

| 类 / 规则 | 行 | 行数 | 说明 |
|---|---|---|---|
| `.card-body` | 519 | 1 | 0 次 |
| `.card.lead` | 521–522 | 2 | 0 次 |
| `.table-foot` | 714–722 | 9 | 0 次 |
| `.chart` + `.chart .col` + `.chart .col.n2` | 1198–1226 | 29 | 0 次（图表全走 `chart.umd.js`） |
| `.chart-axis` | 1228–1239 | 12 | 0 次 |
| `.btn-danger` + hover | 825–827 | 3 | 0 次 |
| `.btn-block` | 837 | 1 | 0 次 |
| `.form-error` | 950–959 | 10 | 0 次（被 `.filter-error` 取代） |
| `.skel` + `@keyframes skelPulse` | 1082–1092 | 11 | 0 次（全站已改用 `.sk`） |
| `.bar.inline` | 1137–1138 | 2 | 0 次 |
| `.empty .icon` + `::after` | 1043–1063 | 21 | 0 次（所有空态只有 `.t`/`.d`） |
| `.empty .acts` | 1080 | 1 | 0 次 |
| `.chip-warn` | 777 | 1 | 0 次 |
| `.chip-bad` | 778 | 1 | 0 次 |
| `.kpi .ico` | 607 | 1 | 防御性隐藏，`.kpi` 内已无 `.ico` |
| `.side-nav .dot` | 320–321 | 2 | 旧标记兼容，0 次 |
| `.form-grid` | 928–937 | 10 | 仅 1 次（workspace:629），与 8 套页面内联网格重复 |

**合计可删 107 行**（占 1680 行的 6.4%）。

### 1.6 重复内联（同一视觉 N 处实现 → 这是本次收敛的重点）

| 视觉 | 实现处 | 份数 |
|---|---|---|
| **表单栅格** | `baseline:79 .stat-form(240px)` `charts:201 .excluded(150px)` `cohort:309 .filter-grid(230px)` `datasets:92 .bf-grid(230px)` `pack:176 .pk-grid(240px)` `projects:87 .pf-grid(220px)` `settings:238 .ds-form(2列)` `notify:329 .nt-form(3列)` `topics:277 .tp-form(3列)` `workspace:69 .tpls(258px)` + app.css `.form-grid(220px)` | **11** |
| **说明小字** | `.item-hint` ` .pk-hint` `.nt-hint` `.tp-hint` `.ds-hint` `.v-stats` | **6** |
| **表单动作行** | `.filter-grid .actions` ` .stat-form .actions` ` .bf-actions` ` .pk-actions` ` .pf-actions` ` .ds-actions` ` .nt-actions` ` .tp-form-actions`（+ 死掉的 `.form-actions`） | **9** |
| **整行跨列** | `.field-wide` ` .bf-wide` ` .pk-wide` ` .pf-wide` ` .ds-span2` ` .nt-span2/.nt-span3` ` .tp-span2` | **7** |
| **必填星号 `.req`** | app.css:855 + `datasets:116` + `pack:206` + `projects:96`（后者重复覆盖） | **4** |
| **`#projLine`/`#ctxBar` 的负边距覆盖** | `baseline:27` `charts:31` `datasets:26` `pack:31` `variables:27` —— 同一串 `style="margin:-10px 0 22px;border-top:0;padding-top:0"` | **5** |
| **页内 tab 条**（`.page-actions` 当 tab 用） | `admin:26` `notify:29` `topics:135`，均无选中态类 | **3** |
| **空态内联 padding** | `16px 0`(settings:355) `18px 0`(topics:558) `20px 0`(settings:458) `24px 0`(notify:556/578/681、topics:435、settings:509) `24px 0 8px`(pack:1635) `32px 0`(notify:463) `32px 0 16px`(pack:1679) `40px 24px`(datasets:645) `40px 0`(workspace `.empty-ws`) | **13** |
| **`page-desc` 内联 margin 覆盖** | `datasets:39` `pack:147` `settings:38` `settings:83` `workspace:624` | **5** |
| **v3.1 卡片残留（圆角 8–10px + 白底 + 边框）** | `workspace:42 .step-body` `workspace:71 .tpl` `workspace:104 .verdict` | **3** |

---

## 2. 逐页体检

> 记法：`G`=栅格，`H`=说明错位，`C`=表注位置，`E`=空状态，`B`=主按钮。
> 列宽算式：`.main` padding `40px 52px 96px`（左右各 52px）、`max-width:1480px`、侧栏 256px。
> 1440 视口 → 内容宽 **1080px**；1920 视口 → 内容宽 **1376px**。

### 2.1 admin.html（524 行，**无 `<style>` 块**）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `.pf-grid` 用了 6 次，但本页无 style 块；`.pf-grid` 只在 `projects.html:87-96` 定义 → **5 张表单全部退化为整列堆叠**，"创建账号"表单的 4 个字段会竖排占 4×54=216px，而设计意图是一排 4 个 | 37, 77, 91, 122, 136, 172 |
| G | tab 条借用 `.page-actions` + 内联 `style="margin-bottom:24px"`，与页头动作区同名不同义 | 26 |
| H | 用 `<label>&nbsp;</label>` 撑出标签行高，让按钮与输入框底对齐 —— 6 处 | 61, 83, 107, 128, ~155, ~178 |
| C | 4 张表（账号/成员/授权/审计）全部无表注槽，列口径（如 `READ < EXPORT < EDIT` 写进了标题） | 69, 114, 164, ~200 |
| E | 4 个 `data-panel` 的空表 `div.table-wrap` 无空态文案 | 同上 |
| B | 4 个 tab 都是 `.btn`，无 `.on` 选中态类 → 当前在哪一页不可辨 | 27–30 |

### 2.2 baseline.html（748 行，style 77–279）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `.stat-form` = `repeat(auto-fit, minmax(240px,1fr))`；1080px 下 `floor((1080+20)/260)=4` 列，实际只有 3 项（分组变量/关键词/动作）→ **右侧空 1 列 260px** | 79–87 |
| G | `.field.actions` 作为第 3 个栅格项落进 240px 的格子里，两个按钮（生成 Table 1 ≈ 104px + 刷新 ≈ 60px + gap 10）挤在格内左缘，不贴形态右边界 | 54–57 |
| H | `#projLine` 用负边距覆盖 `.filter-echo`：`style="margin:-10px 0 22px;border-top:0;padding-top:0"` —— 全站 5 处同一串 | 27–28 |
| C | ✅ `#tableNote`(70) 在 `#tableSlot`(69) 之后，位置正确 | 69–70 |
| E | 空态 495 起走默认 `.empty`，`56+48=104px` padding；`.card-title + div > .empty` 生效但只把 56→20，实测空块仍 ≈ 20+22+6+44+48 = **140px**，加标题 62px = 202px | 494–499 |
| B | 主操作"生成 Table 1"(`.btn-primary`) 与次操作"刷新"(`.btn`) 同高同字号，只差底色 | 55–56 |

### 2.3 charts.html（1261 行，style 138–~300）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `.excluded` = `repeat(auto-fit, minmax(150px,1fr))`；1080px 下 `floor(1100/170)=6` 列，而排除项实际 4–5 个 → 每张图的排除区右端留白宽度不一致 | 199–205 |
| H | `.chart-legend` 内 `style="margin-left:auto"` 把轴说明推到图注行最右端（x≈满宽）| 71 |
| H | 同上，`#mortalityNote` | 95 |
| C | ✅ 3 处 `.caption` 都在 `.figure` 之后 | 75, 99, 123 |
| E | 4 处空态（486/554/648/761）写入的 `#losSlots/#outcomeSlots/#scoreSlots/#layerSlots` 都在 `.figure` **之后**，而 `.chart-wrap` 高度恒为 340px → 数据为 0 时页面上先出现 **340px 空白画布 + 一行图例**，空态文字在其下方 → 单节空态高度 ≈ 340+30+120 = **490px** | 486, 554, 648, 761（`.chart-wrap` 见 app.css:1170–1174） |
| B | **12 个按钮缺 `.btn` 基类**（`class="btn-xs"`）：无 border、无 `#FFF` 底、无 `font-family:inherit` → 浏览器默认按钮外观，与全站按忸不同族 | 62–65, 86–89, 110–113 |
| B | 每张图 4 个导出按钮平权，无主次 | 同上 |

### 2.4 cohort.html（1829 行，style 307–475）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `.filter-grid` = `repeat(auto-fit, minmax(230px,1fr))`；1080px 下 `floor((1080+20)/250)=4` 列。字段数按行是 **3 / 1(wide) / 1(wide) / 4 / 4 / 2** → 第一行空 1 列、最后一行空 2 列，中间 4 列行的列宽（255px）与 3 字段行不同，**每行左右边界都不在同一竖线上** | 309–315 |
| G | `.field.actions`（查询/重置）作为最后一个 `.field` 落进 255px 的格子，位置随列数漂移 | 259–262 |
| H | `.item-hint { margin-left:auto }` 把"不填数值=只看做过这个项目"推到 `.item-foot` 最右端；`.item-foot` 宽 1080px，而它解释的"＋ 添加观察项"按钮在 x≈40 → 相隔 ≈1000px | 359（使用于 140、168） |
| C | `#coverageNote`/`#itemCoverageNote`/`#resultNote` 三块口径说明在 `#tableSlot` **之前**；只有 `#tableNote` 在之后。而 300–301 行注释写的是"表注放在表格之后，与全站先看数字再看口径的顺序一致" —— **实现与自己的注释相反** | 286, 291, 298 vs 299 |
| E | 未设条件时"纳排归因"整块仍渲染：`card-title` 62px + `.empty` 20+22+6+44+48 = 140px → **≈202px**；同时"结果"块也有一个空态（走 56px 顶距，≈216px）。两块空态叠起来 ≈ 420px，接近一屏 | 952–960, 1601–1604 |
| B | "查 询"(`.btn-primary`) 与"重 置"(`.btn`) 同尺寸并排；页头另有 `.btn-primary`"存为本课题队列"（默认 hidden）与两个 `.btn`，**同一页面出现两个 primary 语义** | 260–261, 20–25 |

### 2.5 dashboard.html（466 行，style 103–165）

| 类 | 问题 | 位置 |
|---|---|---|
| G | ✅ `.trend-layout` 显式 `minmax(0,1fr) 208px` + 1100px 断点，是全站最规范的一处 | 106–111, 152–164 |
| H | `.chart-legend` 内 `style="margin-left:auto"` 推 `#trendCaption` 到最右端 | 68 |
| C | ✅ `#kpiNote` 在度量带之后；`#axisNote` 在图注之后 | 54, 70–73 |
| E | `#myWorkList` 空态 + 一个 `.btn-primary` 紧跟其后，但空态 `.d` 是三行长文（≈66px）→ 整块 ≈ 20+22+6+66+48+34 = 196px | 328–337 |
| B | 全页无主操作（只读页，可接受）；但空态里的"去新建课题"用 `.btn-primary`，是页内第二个视觉焦点 | 336 |

### 2.6 datasets.html（880 行，style 91–137）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `.bf-grid` = `auto-fit minmax(230px)`；1080px → 4 列。字段按行 **2 / 1(wide) / 1(wide) / 1(wide)** → 第一行空 2 列 | 92–99, 46–67 |
| H | 动作行末尾 `<a class="link-btn" style="margin-left:auto">去队列检索试条件</a>` —— 与主操作"构 建"相隔一整行宽 | 66 |
| H | `#ctxBar` 负边距覆盖 | 26–27 |
| C | 无 `#tableNote` 槽；"分层资产""已登记数据集"两表的口径只写在 `.layer-hint`（页脚一行） | 78, 86, 131–136 |
| E | 预览弹层空态内联 `padding:40px 24px` | 645 |
| B | 页头"构建数据集" `.btn-primary` ✅ 正确；弹层内主次正确 | 20 |

### 2.7 etl.html（353 行，style 50–116）

| 类 | 问题 | 位置 |
|---|---|---|
| G | ✅ `.cfg-list` 显式 2 列 + 980px 断点，规范 | 88–92, 113–115 |
| G | 页头 `.page-actions` 里"刷 新"(`.btn`) 在**左**、"立即执行一轮"(`.btn-primary`) 在右 —— 与"次操作在左、主操作在右"一致 ✅ | 20–21 |
| H | 无 | — |
| C | 无表注槽（任务队列表的"窗口外不执行"写在 `page-desc`） | 35 |
| E | 空态 243 走默认 padding（≈140px） | 241–245 |
| B | 主次仅差底色 | 20–21 |

### 2.8 notify.html（819 行，style 278–401）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `.nt-form` = `repeat(3, minmax(0,1fr))` + `.nt-span2/.nt-span3` —— **栅格模型正确**，但缺 `.nt-form .field { margin:0 }` → 纵向节奏变成 `14(row-gap)+18(field margin-bottom)=32px`，横向 16px，**行距是列距的两倍** | 329–335 |
| H | `.nt-hint` 作为 `.nt-actions` flex 行的**尾项**跟在按钮后面，而不是在被解释的控件下方 | 153, 250 |
| H | 提示条结构错：`el.innerHTML = '<div class="notice-body"><p>'` —— app.css 契约是 `.notice > .k` + `.notice > .b`，`.notice-body` 无定义 | 419 |
| C | ✅ 预览区 `.caption` 在 `<pre>` 之后 | 272 |
| E | 4 处空态 4 种 padding：`32px 0`(463)、`24px 0`(556, 578, 681) | 463, 556, 578, 681 |
| B | 3 个 tab 用 `.btn` 无选中态；表单内"发送/保存规则/保存通道"为 `.btn btn-primary btn-sm`（28px），比页头 `.btn`(34px) 矮一档 → 同一页出现两种"主按钮"尺寸 | 29–32, 84, 151, 248 |

### 2.9 pack.html（1898 行，style 173–370）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `.pk-grid` = `auto-fit minmax(240px)`；1080px → 4 列；字段按行 **4 / 1(wide) / 1(wide) / 1(wide)** ✅ 首行刚好填满，但 1280px 视口下变 3 列 → 变 3+1，**字段数与列数随视口漂移** | 176–183, 47–95 |
| G | `align-items: start`（本页）vs `align-items: end`（baseline/cohort/datasets/projects）—— **同一种表单，两种对齐基准**，带 hint 的字段会与同行无 hint 的字段顶部不齐 | 180 |
| H | ✅ `.pk-hint`(185–190) 位置正确：在被解释控件正下方、6px 间距 | 52, 58, 82 |
| H | 动作行末尾 `margin-left:auto` 的链接 | 94 |
| C | 20 处 `class="caption"` 基本都在表后 ✅ | 多处 |
| E | 两处内联 padding：`24px 0 8px`(1635)、`32px 0 16px`(1679) | 1635, 1679 |
| B | 主操作"预 检"在表单最后一行（页内），页头只有次操作"看数据集" → 主操作不在视线起点 | 92, 24 |

### 2.10 projects.html（428 行，style 86–134）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `.pf-grid` = `auto-fit minmax(220px)`；1080px → 4 列，首行 5 个字段 → **第 5 个换行，第二行只剩 1 个字段 + 3 列空白** | 87–94, 35–67 |
| H | `pProgress` 的标签里塞内联 span：`style="font-weight:400;color:var(--sub);font-size:11.5px"` —— 手写复刻 `.field label` 的规格 | 56–57 |
| C | 无表注槽 | 81 |
| E | 空态 259 走默认 padding | 257–262 |
| B | 页头"新建课题" `.btn-primary` ✅；表单内"保 存" `.btn-primary` + "取 消" `.btn` ✅ | 20, 69–70 |

### 2.11 quality.html（206 行，style 36–81）

| 类 | 问题 | 位置 |
|---|---|---|
| G | 无表单；`.dq-bar` 用固定 108px 轨道 ✅ | 45–51 |
| H | 无 | — |
| C | ✅ 表注由 `CCR.caption` 拼在 `</table>` 之后 | 195–198 |
| E | 无空态（六条规则恒定返回） | — |
| B | 无主操作（只读页，可接受） | — |

### 2.12 settings.html（703 行，style 187–326）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `.ds-form` = `repeat(2, minmax(0,1fr))` + `.ds-span2` —— 模型正确，但**缺 `.field { margin:0 }`** → 纵向 14+18=32px vs 横向 16px | 238–244 |
| G | `.rt-grid` = 2 列（4 项刚好 2×2 ✅），880px 落单列 ✅ | 190–195, 224 |
| G | `.ds-grid` = `minmax(0,1fr) 380px` ✅ 显式两栏 | 231–236 |
| H | `#dsEditHint` 作为 `.ds-actions` 的尾项跟在 3 个按钮之后 | 170 |
| H | ✅ `.ds-hint`(254) 在 URL 输入框下方，位置正确 | 139 |
| C | 无表注槽；`.ds-aside` 承担了说明职责 | 174–177 |
| E | 3 种内联 padding：`16px 0`(355)、`20px 0`(458)、`24px 0`(509) | 355, 458, 509 |
| B | "保存配置" `.btn-primary` + "检测连接串"/"新建" `.btn` ✅ 层级正确，但四者挤在同一行且 hint 在末尾 | 167–170 |

### 2.13 topics.html（854 行，style 213–324）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `.tp-form` = 3 列 + `.tp-span2`（6 字段 + 2 span2）→ 行 **3 / 3 / span2(剩 1 空) / span2(剩 1 空)** → **第 3、4 行各空 1 列** | 277–282, 67–110 |
| G | `.tp-form` 缺 `.field { margin:0 }` → 纵向 14+18=32 vs 横向 16 | 277–281 |
| G | 另一张 `.tp-form`（成果登记，164–201）8 字段 → 3+3+2，同样尾部留空 | 164–201 |
| H | `.tp-hint` 作为 `.tp-form-actions` 尾项跟在保存按钮后 | 108 |
| H | 提示条结构错：`<div class="notice-body"><p>` | 342 |
| C | 无表注槽 | 205 |
| E | `<p class="empty">` 静态空态（带 UA 16px 外边距）+ 3 种内联 padding：`24px 0`(435)、`18px 0`(558) | 114, 435, 558 |
| B | "新建主题" `.btn-primary` ✅；`.page-actions` 当内联动作条用（135） | 23, 135 |

### 2.14 variables.html（879 行，style 55–~200）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `.v-toolbar` 用 flex：输入框 `flex:1 max-width:320px` + 下拉定宽 168px ✅ 可接受 | 57–66 |
| H | `.v-group-head .g-act { margin-left:auto }` —— 覆盖率按钮推到组头最右；组头是跨全宽的细线标题行，这是**页头式右侧动作**，可接受但应改用统一的 `.page-actions` 语义 | 96 |
| H | `#projLine` 负边距覆盖（第 5 处） | 27–28 |
| C | ✅ `#kpiNote` 在度量带之后 | 33, 378 |
| E | 无表区空态（分组由接口返回） | — |
| B | 无页头主操作；组内"覆盖率"按钮无层级（`.btn-xs`？） | — |

### 2.15 workspace.html（954 行，style 在 `<head>` 8–111）

| 类 | 问题 | 位置 |
|---|---|---|
| G | `<style>` 放在 `<head>`，其余 14 页都在 `</main>` 之后 → 与全站不一致（不影响渲染，影响维护） | 8 |
| G | `.step` = `64px 1fr` ✅；`.tpls` = `auto-fill minmax(258px)` → 1080px 下 4 列，模板卡实际 2–3 张 → 尾部留白 | 14, 69 |
| H | `#bodySlot` 由 JS 拼接，`.form-grid`(629) 是 app.css 里唯一被使用的一次 | 629 |
| G | **v3.1 卡片残留**：`.step-body { border:1px solid --line; border-radius:10px; background:#FFF }` —— v4.0 只有 `--r:3px`，且"不用卡片包内容" | 40–46 |
| G | `.tpl { border-radius:10px; background:#FFF }`、`.verdict { border-radius:0 8px 8px 0 }` —— 同页 3 处 8–10px 圆角，与 `--r:3px` 冲突 | 71, 104 |
| H | 无 `margin-left:auto` | — |
| C | 无表注槽 | 205 |
| E | `.empty-ws { padding:40px 0; text-align:center }` —— **另造了一套空态**，与 app.css `.empty`（左对齐、56/48）并列 | 110 |
| B | "保存第 1 步"等 `.btn-primary` 分散在 5 个 step 里，同页出现 5 个 primary | 644 等 |

---

### 2.16 逐页汇总

| 页面 | G | H | C | E | B | 计 |
|---|---:|---:|---:|---:|---:|---:|
| cohort.html | 2 | 1 | 1 | 1 | 1 | **6** |
| topics.html | 3 | 2 | 1 | 1 | 1 | **8** |
| workspace.html | 4 | 0 | 1 | 1 | 1 | **7** |
| charts.html | 1 | 2 | 0 | 1 | 2 | **6** |
| admin.html | 2 | 1 | 1 | 1 | 1 | **6** |
| baseline.html | 2 | 1 | 0 | 1 | 1 | **5** |
| datasets.html | 1 | 2 | 1 | 1 | 0 | **5** |
| notify.html | 1 | 2 | 0 | 1 | 1 | **5** |
| pack.html | 2 | 1 | 0 | 1 | 1 | **5** |
| settings.html | 1 | 1 | 1 | 1 | 1 | **5** |
| projects.html | 1 | 1 | 1 | 1 | 0 | **4** |
| dashboard.html | 0 | 1 | 0 | 1 | 1 | **3** |
| etl.html | 0 | 0 | 1 | 1 | 1 | **3** |
| variables.html | 0 | 2 | 0 | 0 | 1 | **3** |
| quality.html | 0 | 0 | 0 | 0 | 0 | **0** |
| **合计** | **20** | **17** | **8** | **13** | **13** | **71** |

`quality.html` 是 0 —— 它没有表单、没有空态、表注由 `CCR.caption` 拼在 `</table>` 之后、也没有主操作。**它可以当作改造的对照组**：§3 的规格落地后，其余 14 页在这 5 个维度上都应长成它现在的样子。

---

## 3. 统一规格（可直接照做）

### 3.1 表单栅格 —— 12 栅格 + 显式 span

**为什么不是 `auto-fit`**：`auto-fit` 的列数由视口决定，列宽由字段数重新分配。字段数是 3 时每列 1/3 宽，是 4 时每列 1/4 宽 —— 同一个表单在不同行、不同视口下**左边界永远对不齐**，且当最后一行字段数少于列数时右半必留白。这两件事是"看着拉"的结构性原因，靠调 `minmax` 的值治不好。

**`app.css` 新增（唯一一处定义）**：

```css
/* 表单栅格：12 列。字段显式声明 span，每行 span 之和必须等于 12。
   12 可被 2/3/4/6 整除，因此任何字段组合都能填满一行，不会出现右半留白。 */
.fgrid {
    display: grid;
    grid-template-columns: repeat(12, minmax(0, 1fr));
    gap: 20px;                 /* 行距 = 列距，去掉 .field 的 18px 下边距 */
    align-items: start;        /* 统一 start：带 hint 的字段不会把同行其它字段压到底部 */
}
.fgrid > .field { margin: 0; grid-column: span 3; }   /* 默认 4 个一排 */
.fgrid > .field.w2  { grid-column: span 2; }          /* 6 个一排（短字段：数字/日期） */
.fgrid > .field.w4  { grid-column: span 4; }          /* 3 个一排 */
.fgrid > .field.w6  { grid-column: span 6; }          /* 2 个一排（区间、排序） */
.fgrid > .field.w12 { grid-column: span 12; }         /* 整行（观察项、检验、文本域） */
.fgrid > .field.acts {                                 /* 动作行：独占一行、右对齐 */
    grid-column: span 12;
    display: flex;
    align-items: center;
    justify-content: flex-end;
    gap: 10px;
    padding-top: 4px;
}
.fgrid > .field.acts .spacer { margin-right: auto; }    /* 需要时把「去…」链接放左端 */

@media (max-width: 1280px) {
    .fgrid { gap: 18px 16px; }
    .fgrid > .field { grid-column: span 4; }           /* 3 个一排 */
    .fgrid > .field.w6  { grid-column: span 6; }
    .fgrid > .field.w12 { grid-column: span 12; }
    .fgrid > .field.acts { grid-column: span 12; }
}
@media (max-width: 980px) {                            /* 侧栏转横条，主区 24/20 */
    .fgrid { grid-template-columns: minmax(0, 1fr); gap: 16px; }
    .fgrid > .field,
    .fgrid > .field.w2,
    .fgrid > .field.w4,
    .fgrid > .field.w6,
    .fgrid > .field.w12,
    .fgrid > .field.acts { grid-column: 1 / -1; }
    .fgrid > .field.acts { justify-content: flex-start; }
}
```

**`.fgrid` 之上叠的三层结构**（`cohort` 已落地；字段数 ≥ 10 的页面可复用，否则不必）：

```css
/* ① 分组：一条细上边线 + 标题 + 一句「这组回答什么」。
   border-top 只有组与组之间才有，首组去掉——否则表单顶部会多一条悬空的线。 */
.fgroup { padding: 14px 0 6px; border-top: 1px solid var(--line-2); }
.fcond > .fgroup:first-child { border-top: 0; padding-top: 2px; }
.fgroup-h { display: flex; align-items: baseline; gap: 10px; margin-bottom: 12px; }
.fgroup-t { font-size: 12.5px; font-weight: 600; color: var(--navy); }
.fgroup-n { font-size: 11.5px; color: var(--muted); }

/* ② 可重复项入口：span 12 的 flex 行，两个虚线按钮并排只占 34px。
   .popen 是 span 12，在 Grid 自动放置里必然独占一行——它不能与前一项同行。 */
.popen { grid-column: span 12; display: flex; flex-wrap: wrap; gap: 10px; }
.popen-btn {
    height: 34px; padding: 0 14px;
    border: 1px dashed var(--navy-line);      /* 虚线 = 可以往里加，与实线输入框区分 */
    border-radius: 6px; background: transparent; color: var(--ink-2);
}

/* ③ 常驻动作条：sticky 只在表单可见时起作用，表单收起来它自然消失。
   底色必须盖住下方内容，否则滚过时会与字段文字叠在一起。 */
.fbar {
    position: sticky; bottom: 0; z-index: 3;
    display: flex; align-items: center; justify-content: flex-end; gap: 10px;
    padding: 14px 0 12px; border-top: 1px solid var(--line-2);
    background: var(--paper);
}
```

> 用了 `.fbar` 的页面不再写 `.field.acts`。两者语义相同（整行、右对齐、主操作最右），差别只有「滚不滚得走」；**同一页只能出现一个**，否则一行里会有两处主操作。

**列宽实测（1080px 内容宽，gap 20）**：单列 = `(1080 − 11×20)/12 = 71.67px`。
`span 2 = 163px`、`span 3 = 255px`、`span 4 = 347px`、`span 6 = 530px`、`span 8 = 713px`、`span 12 = 1080px`。

**每页 span 分配表**（每行之和必须 = 12）：

| 页面 | 字段分配（按行，从左到右） |
|---|---|
| **cohort**（三组 + 常驻动作条） | **组① 病种与暴露**　关键词 4 · 诊断 4 · 用药 4<br>**组② 指标与时间**（两行）　年龄 3 · 性别 3 · SOFA 3 · APACHE II 3<br>　　　　　　　　　　　　　KDIGO 3 · 入 ICU 日期 `w4` · 停留天数 3 · 结局 `w2`<br>**组③ 按项目筛**　入口行 `.popen`（`span 12`，两个虚线按钮并排）<br>　　　　　　　　　观察项 `w12`（默认 `hidden`）· 检验 `w12`（默认 `hidden`）<br>**动作条** `.fbar`（`span 12`、`sticky bottom`、右对齐：重 置 · 查 询） |
| **baseline**（2 + 动作） | ① 分组变量 `w6` · 关键词 `w6`<br>② 动作 `acts` |
| **datasets**（2 + 2 整行 + 动作） | ① 名称 `w6` · 课题编码 `w6`<br>② 说明 `w12`<br>③ 条件 JSON `w12`<br>④ 动作 `acts`（「去队列检索试条件」用 `.spacer` 放左端） |
| **pack**（4 + 2 整行 + 动作） | ① 数据集编码 4 · 分组键 4 · 接收方 4<br>② 用途 `w6` · 备注 `w6`<br>③ 条件 JSON `w12`<br>④ 动作 `acts` |
| **projects**（6 + 动作） | ① 名称 `w6` · 负责人 3 · 阶段 3<br>② 自报进度 3 · 伦理批件号 3 · 说明 `w6`<br>③ 动作 `acts` |
| **admin**（4 + 按钮） | ① 登录名 4 · 显示名 4 · 角色 4<br>② 初始口令 `w6` · 动作 `w6`（左对齐） |
| **settings .ds-form**（13 字段 + 勾选 + 动作） | ① 配置名称 `w6` · 类型 3 · 用途 3<br>② 主机 `w6` · 端口 3 · 库名 3<br>③ 模式 4 · 账号 4 · 口令 4<br>④ 驱动类 `w6` · 超时 3 · 池上限 3<br>⑤ 池下限 3 · 启用/默认勾选 `w9`<br>⑥ 连接串 `w12`<br>⑦ 附加参数 `w12`<br>⑧ 备注 `w12`<br>⑨ 动作 `acts` |
| **notify**（3 列表单） | 默认 `w4`；`.nt-span2` → `w8`；`.nt-span3` → `w12`；动作 `acts` |
| **topics**（3 列表单） | 默认 `w4`；`.tp-span2` → `w8`；整行 → `w12`；动作 `acts` |

> 关键约束写成一句话给改造者：**每行 `span` 之和必须等于 12，不允许出现"最后一格空着"**。做不到就说明这一行的字段该合并成 `w6`×2 或降为 3 个一排。

**cohort 为什么是「三组 + 常驻动作条」**（2026-11 重设计，取代原先 7 行平铺）：

原先把 14 个条件块按顺序铺进同一个栅格，问题不在跨列宽度，在**没有分组**：

| 症状 | 后果 |
|---|---|
| 观察项、检验两块各占一整行（`w12`），空着时也占满 | 表单被撑到 500px 以上，主操作压在坑底 |
| 排序和结局混在同一行 | 「怎么排」和「谁进来」写在同一份提交表单里，读起来像又一条筛人条件 |
| 没有动作条 | 改一个条件要「滚到底 → 点查询 → 再滚回顶部」看结果 |

改法三条，都是语义判断不是样式调整：

1. **按「回答什么问题」分组**，不按字段类型排。组①=谁进这个队列（住院号/病种/药）；组②=生理与时间边界（年龄/评分/ICU 日期/结局）；组③=可选的明细项。
2. **可重复项收成一个入口行**。`.popen` 是 `span 12` 的 flex 行，两个虚线按钮并排只占 34px；点一下直接添加一行（不是先展开再点「添加」），块里有内容时入口自动隐藏、内容块自动展开。虚线边框表示「这里可以往里加」，与实线输入框区分。
3. **排序移出表单，动作条常驻**。排序决定的是「这批人怎么排」不是「谁进这批」，搬到结果标题右侧 `#sortBy/#sortDesc`，`change` 即重算；`.fbar` 用 `position: sticky; bottom: 0`，只在表单可见时起作用，收起后自然消失。

配套的**条件回显改成可点的 chip**：回显在表单之上，每枚 chip 自带 `focus`（跳到哪个输入 id）与 `clear`（清哪几个控件）。注意 `data.filter` 是后端生成的「人读得懂」的文本，与页面控件没有映射关系——想「× 掉用药这一条」时不知道清哪个框，所以映射必须由前端 `chipSpecs()` 显式给出。两端措辞允许不同：一份是证据（进 `filter_json`、进研究包），一份是操作入口。

**改造动作**（每页一行）：把 `<form class="filter-grid">` 改为 `<form class="fgrid">`，删掉页面内联的 `.filter-grid/.bf-grid/.pk-grid/.pf-grid/.stat-form/.ds-form/.tp-form/.nt-form` 定义，字段上加 `w2/w4/w6/w12`，整行类 `.field-wide/.bf-wide/.pk-wide/.pf-wide/.span2/.span3` 统一改 `w12`。

### 3.2 字段标签

| 项 | 规格 |
|---|---|
| 字号 | `11.5px`（不新造字号，app.css 现用值） |
| 行高 | `1.5`（固定 17px，保证 `align-items:start` 时同一行控件顶边对齐） |
| 颜色 | `var(--sub)` `#59697B`（白底 5.63:1，达 AA） |
| 与控件间距 | `margin-bottom: 6px` |
| 必填标记 | `<span class="req">*</span>` → `color: var(--bad-text)` `margin-left: 2px`（app.css:855 已有，**删除 datasets:116 / pack:206 / projects:96 三处重复定义**） |
| 补充说明（如"不作判据"） | 不再用内联 span（projects:56-57），改用 `.label-note`：`11.5px; font-weight:400; color:var(--muted); margin-left:6px` |
| 禁止 | `<label>&nbsp;</label>` 占位（admin 6 处）—— 用 `.field.acts` 承担基线对齐 |
| 不允许换行 | `label { display:block }` 保持；超长标签自然换行后，同格控件下移，因此**同一行的字段标签字数应相近**；否则改用 `w12` |

### 3.3 控件

| 项 | 现值 | 新值 | 理由 |
|---|---|---|---|
| 高度 | `36px` | **`38px`** | 13px 中文 + 上下各 12px ≈ 38 才不显扁；36 在 1 倍屏上字贴着边 |
| 内边距 | `0 10px` | `0 12px` | 与 `.btn` 的 15px 收敛到同一档位 |
| 边框 | `1px solid var(--line)` `#D8DFE6` | **`1px solid var(--navy-line)` `#C9D6E2`** | **`--line` 在白纸上是 1.28:1，肉眼读不到边界** —— 这是"输入框没有边界感"的根因。`--navy-line` 是既有令牌，冷一档深一档，仍属同一中性梯，**不新增色值** |
| 圆角 | `var(--r-sm)` = 2px | 保持 2px | v4.0 只允许 2/3px |
| 字号 | `13px` | 保持 13px | |
| 文字色 | `var(--text)` | 保持 | |
| 底色 | `var(--input-bg)` `#FFFFFF` | 保持（不铺灰底，符合 v4.0） | |
| focus | `border-color:--navy` + `box-shadow: 0 0 0 3px rgba(27,58,92,.09)` | `border-color: var(--navy)` + `box-shadow: 0 0 0 3px rgba(27,58,92,.14)` + **`background: #FFF`** | 必须有可见变化；`.09` 在白底上几乎不可见，同色提高到 `.14` 不改色相 |
| focus（键盘） | 无 | 补 `.fgrid input:focus-visible, .fgrid select:focus-visible { outline: 2px solid var(--navy); outline-offset: 1px }` | `appearance:none` 后 Safari/Edge 会丢默认焦点环 |
| placeholder | `var(--muted)` `#93A0AE` | 保持 | 令牌注释已限定"仅时间戳与占位符" |
| disabled | `#F5F7F9` + `--muted` | 保持 | |
| select 箭头 | 两条 `linear-gradient`，`background-position: calc(100% - 14px) 15px` | 高度改 38 后 → `calc(100% - 16px) 17px`，`padding-right: 30px` | 箭头必须垂直居中，否则 38px 下会偏上 3px |
| textarea | `padding:9px 10px; line-height:1.65` | `padding:10px 12px; line-height:1.7; min-height:88px`（3 行） | |
| number 输入下限 | cohort 内联 `88px` | **`min-width: 88px`**。`.range` 里两个 number 加中间连字符，在 `span 3`（255px）下每框 = `(255−6×2−10)/2 ≈ 116px`，够；在 `span 2`（163px）下每框只有 ≈70px，**会挤出"上限"两个字** → **区间字段最低用 `w3`，`w2` 只用于单个 number** | 88px 是 "130"+"–"+"130" 三段并排在 13px 等宽字下不挤的数 |
| `.range` | `gap:6px`，中间 `>span` 12px `--muted` | 保持；把 `align-items:center;gap:16px` 的内联（cohort:183、254）改为类 `.range.chks` | 2 处内联复刻 |
| `.chk` | 13×13 checkbox，`accent-color:--navy` | 保持 | |

### 3.4 按钮层级（三档 + 两个缩小档）

| 档 | 类 | 高度 | 内边距 | 字号 | 字重 | 底色 | 边 | 色 | 用在哪 |
|---|---|---|---|---|---|---|---|---|---|
| **主操作** | `.btn.btn-primary` | **38px** | `0 20px` | **13.5px** | **600** | `--navy` | `--navy` | `#FFF` | 每屏最多 1 个；动作行最右；表单提交 |
| **次操作** | `.btn` | 34px | `0 15px` | 13px | 400 | `#FFF` | `--navy-line` | `--text-2` | 重置/刷新/取消/导出 |
| **文字链接** | `.link-btn` | 行内 | 0 | 13px | 400 | 无 | 无 | `--navy` | 展开/收起、跨页跳转、侧栏退出 |
| 行内小按钮 | `.btn.btn-sm` | 28px | `0 10px` | 12px | 400 | `#FFF` | `--navy-line` | `--text-2` | **仅表格行内** |
| 图注小按钮 | `.btn.btn-xs` | 26px | `0 9px` | 12px | 400 | `#FFF` | `--navy-line` | `--text-2` | **仅 `.export-bar`**；**必须同时写 `.btn`** |

**层级差的量化**：主操作比次操作 **高 4px、左右各多 5px 内边距、字重 600 vs 400** —— 三处同时不同，才能在 1 倍屏上读出主次。只靠底色不够。

**位置规则**：
1. 页头动作区（`.page-actions`）：次操作在左、主操作在右；`.page-actions .btn { height: 34px }`（app.css:840 已有）。
2. 表单动作行（`.fgrid > .field.acts`，或表单需要常驻时用 `.fbar`）：`justify-content: flex-end`，"重 置"在左、"查 询"在右。**主操作永远在最右**。
3. 表内动作：`.btn.btn-sm`，不出现 `.btn-primary`（表内一次出现 N 个主按钮等于没有主按钮）。
4. **禁止**：`class="btn-xs"` 单独使用（charts 12 处）；`<label>&nbsp;</label>` 撑对齐（admin 6 处）；同一视图 ≥2 个 `.btn-primary`（cohort、workspace 各 2+）。

**按钮文字**：两个汉字的按钮写"查 询"（中间一个半角空格）—— app.css:783–784 已说明理由，保持。

### 3.5 说明文字归位

**新类 `.hint`（写入 app.css，全站唯一）**：

```css
/* 字段级说明：紧贴被解释控件的下方。
   不得使用 margin-left:auto / float / text-align:right ——
   说明与被解释对象之间一旦隔开，读者会把它读成"另一个字段的说明"。 */
.hint {
    display: block;
    margin: 6px 0 0;
    font-size: 11.5px;
    line-height: 1.6;
    color: var(--sub);
}
.hint-tight { margin-top: 4px; }
```

**三类错位的具体改法**：

| 现状 | 位置 | 改法 |
|---|---|---|
| `.item-hint { margin-left:auto }` | cohort:359（用 140、168） | 删 `margin-left:auto`，加 `.item-foot .hint { flex: 1 0 100%; }` → `flex-basis:100%` 强制换行到按钮下方独占一行、左对齐，与"＋ 添加观察项"同一起点 |
| `.chart-legend` 内 `style="margin-left:auto"` | charts:71、95；dashboard:68 | `.chart-legend { flex-wrap: wrap }` + `.chart-legend .legend-note { flex: 1 0 100%; margin-top: 4px; font-size: 11.5px; color: var(--sub) }` → 轴说明换到图例行下方独占一行，跟着图走 |
| `.nt-hint` / `.tp-hint` / `#dsEditHint` 作为动作行尾项 | notify:153、250；topics:108；settings:170 | 移入被解释控件的 `.field` 内，用 `.hint`；动作行只放按钮 |
| `.v-group-head .g-act { margin-left:auto }` | variables:96 | 保留（它是组头右侧动作，与 `.page-actions` 同义），但改名为 `.page-actions` 内的 `.btn.btn-xs`，不单独定义 |

**允许的右对齐**（不属于错位）：`.page-actions`（页头动作）、`.fgrid .field.acts`（动作行）、`.fn-nums`（数字列）、`td.num`。判断标准：**它是不是在解释另一个控件**。是 → 必须贴身；不是 → 可以靠边。

### 3.6 表注位置

**规则：口径说明（`.caption`）一律在表格之后。**

```css
/* .caption 已有（app.css:524-533），不改规格，只约束使用位置 */
.caption { margin: 10px 0 0; font-size: var(--fs-note); line-height: 1.7; color: var(--sub); max-width: 88ch; }
```

**结构契约**（每一节一律按此顺序，不得调整）：

```html
<section class="card">
    <h2 class="card-title">标题 <span class="meta">6,623 例 · 1,032,481 条</span></h2>
    <div id="tableSlot"></div>        <!-- 1. 数字 -->
    <p class="caption">…口径…</p>     <!-- 2. 口径（可多条） -->
    <div class="table-foot">…出口…</div> <!-- 3. 可选：跳转/展开 -->
</section>
```

**具体整改**：
- **cohort**：`#resultNote`(286) 的内容拆两半 —— "共 N 条停留"进 `.card-title .meta`；口径段进 `.caption`。`#coverageNote`(291)、`#itemCoverageNote`(298) 两个槽整体移到 `#tableSlot`(299) 之后，与 `#tableNote` 并列。**这样 5 条说明全在表格下方，与 300–301 行注释一致。**
- **其余 13 页**：新增 `<div id="tableNote"></div>` 槽（或直接让 JS 输出 `CCR.caption(...)`），放在 `<div id="tableSlot"></div>` 之后。基线表已是正确范例（baseline:69–70）。
- **字号**：`--fs-note` 12.5px，颜色 `--sub`。**不得**用 `--fs-micro` 11.5px 写需要阅读的口径（token 注释已限定 11.5px 只给"扫一眼即可的微注"）。现状违反：charts `.excluded .x .d` 10.5px、baseline `.t1-cell .d` 10.5px、settings `.ds-ex-code` 11.5px 承载 URL 模板。

### 3.7 空状态

**三档，按"这个区块此刻该不该存在"选择**：

| 档 | 类 | 规格 | 何时用 |
|---|---|---|---|
| **行内空态** | `.empty-line` | `display:block; padding:10px 0; font-size:12.5px; color:var(--sub)` → **总高 40px** | 前置条件未满足：未设筛选条件、未点"生成"、未选数据集。**不渲染大块空态** |
| **区块空态** | `.empty`（收紧） | `padding: 28px 0 24px`；`.t` 15px 衬线/600 `--ink-2`；`.d` 12.5px `--sub` `max-width:52ch`；无 `.icon` → **实测总高 ≤ 120px**（标题 62 + 28 + 22 + 6 + 4×22 + 24 ≈ 224px 上限） | 请求已发出、后端返回 0 条 |
| **整页空态** | `.empty.empty-page` | 居中 `padding: 88px 0`，可带 `.acts` | 全页无数据（如首次进入、无任何数据集） |

**硬性数字**：
- `.empty` 的 `padding-top` 从 `56px` 收到 `28px`，`padding-bottom` 从 `48px` 收到 `24px`（app.css:1029）。
- **未填筛选条件时，"纳排归因"整节不渲染**（改用 `.empty-line`，40px）：cohort 的 `#funnelSection` 在 `steps.length === 0` 且从未查询过时 `hidden = true`；只有"查过但 0 条"才显示 `.empty`。当前实现两块空态叠加 ≈ 420px，改后 ≈ 40px。
- **禁止 `<p class="empty">`**（topics:114、notify:463/556/578/681、settings:355/458/509）—— `p` 带 UA 的 `margin:16px 0`，`.empty` 的 padding 完全失控。一律改 `<div>`。
- **禁止内联 `style="padding:…"` 覆盖**（13 处）。若确需不同高度，用 `.empty-tight`（`padding:16px 0`）。
- `.empty .acts`（app.css:1080，当前 0 使用）**启用**：空态必须给出下一步（"去放宽条件""去新建课题"）。

### 3.8 提示条结构（顺带修，因为它是"看着乱"的一部分）

`app.css` 的契约是：

```html
<div class="notice n-warn"><span class="k">说明</span><span class="b">正文</span></div>
```

`.notice` 是 `display:flex`，`.k` 是固定左标签（`--navy`/语义色），`.b` 是 `flex:1 1 auto; min-width:0`。

**必须修**：
- `admin.html:217`、`notify.html:419`、`topics.html:342` 改用 `CCR.notice(kind, label, text)` 或手写 `.k`+`.b` 结构。当前用的 `.notice-body` 在 app.css 中**不存在**。
- `datasets.html:44`、`pack.html:88` 的 `.notice` 空 div 由 JS 填 `.innerHTML`，需确认填的是 `.k`+`.b`（否则同样丢标签）。
- 补一条 `.notice .b p { margin: 0 }`，防止内嵌段落带 UA 外边距（当前 3 处的 `<p>` 会各多 32px 高）。

### 3.9 页内 tab 条

admin(26)、notify(29)、topics(135) 三处把 `.page-actions` 当 tab 用，且无选中态。

```css
/* 页内切换条：与 .page-actions 同尺寸，但用下边线表达"当前在哪一页"。
   不做填充色块 —— v4.0 一屏超过三种色块，读者就不再相信任何一种颜色的含义。 */
.tabs { display: flex; gap: 4px; border-bottom: 1px solid var(--line); margin-bottom: 24px; }
.tabs > button {
    height: 34px; padding: 0 14px; font: inherit; font-size: 13px;
    color: var(--sub); background: none; border: 0; border-bottom: 2px solid transparent;
    cursor: pointer;
}
.tabs > button:hover { color: var(--text); }
.tabs > button.on { color: var(--ink); font-weight: 600; border-bottom-color: var(--navy); }
```

---

## 4. 迁移策略 —— 同一种视觉只能有一处定义

### 4.1 进 `app.css`（全站共用，页面不得重写）

| 新类 / 改动 | 行数估计 | 替代掉的页面内联 |
|---|---|---|
| `.fgrid` + `.w2/.w4/.w6/.w12/.acts` + 2 个断点 | ~40 | `.filter-grid` `.stat-form` `.bf-grid` `.pk-grid` `.pf-grid` `.ds-form` `.tp-form` `.nt-form` `.form-grid` `.excluded`（10 套） |
| `.hint` / `.hint-tight` / `.label-note` | ~12 | `.item-hint` `.pk-hint` `.nt-hint` `.tp-hint` `.ds-hint` `.v-stats`（6 套）+ projects 内联 span |
| `.empty-line` / `.empty-tight` / `.empty.empty-page` + 收紧 `.empty` | ~14 | 13 处内联 padding + `.empty-ws` |
| `.tabs` / `.tabs > button` | ~10 | admin、notify、topics 的伪 tab |
| `.export-bar` / `.export-hint`（从 charts 提升） | ~12 | charts:146–163 |
| `.notice .b p { margin:0 }` | 1 | — |
| `.field label` 保持；删 datasets/pack/projects 的 `.req` 重写 | −3 | 3 处 |
| 控件高度 36→38、边框 `--line`→`--navy-line`、padding `0 12px`、select 箭头位置、focus alpha | 改 6 处 | — |
| `.btn-primary` 38px / `0 20px` / 13.5px / 600 | 改 1 处 | — |
| 删死样式（§1.5，107 行） | −107 | — |

**净变化（第 1 步已落地，实测）**：app.css `+297 / −146` 行（有效代码 `+205 / −112`，其余为说明规则的注释），文件 1680 → **1831 行**。
app.css 因此**增长**而不是缩小 —— 增量全部是新增的通用规则与其注释；真正的收益在这一步之后：页面内联从 ~1200 行降到 ≈ 350 行（第 2–3 步），全站 CSS 总量净降约 700 行。
原估计「+90/−110、1680→1660」只算了通用类的骨架，没算 `.fgrid` 的三个断点分支与 `.tabs`/`.empty` 三档；以实测数字为准。

### 4.2 留在页面内联（只属本页的视觉）

| 页面 | 可保留的内联类 | 理由 |
|---|---|---|
| cohort | `.item-rows/.item-row/.item-foot/.fn-row/.fn-track/.fn-keep/.fn-drop/.fn-nums/.fn-final/.cohort-table` | 纳排漏斗是独有图形 |
| baseline | `.t1-table/.t1-var/.t1-miss/.t1-notes/.t1-group/.t1-cell/.t1-cat/.t1-test/.t1-scroll` | Table 1 是独有版式 |
| charts | `.figure/.chart-wrap/.bucket-table/.layer-table/.cat-table/.excluded` | 图形与分档表 |
| dashboard | `.trend-layout/.trend-side/.side-row` | 独有 1fr+208px 布版 |
| datasets | `.layer-bar/.layer-hint` | 独有 |
| etl | `.etl-code/.err-cell/.etl-table/.etl-time/.cfg-list/.cfg-item` | 独有任务表 |
| notify | `.nt-list/.nt-item/.nt-bar/.nt-title/.nt-text/.nt-meta/.nt-ops/.nt-ch-tab/.nt-pre` | 通知书版式 |
| pack | `.pk-status/.pk-summary/.pk-list/.pk-progress/.pk-kv/.vk-row/.vk-*` | 预检结论版式 |
| projects | `.stage-sel/.prog` | 表内联选择器 |
| quality | `.dq-bar/.rule-name/.rule-def` | 独有 |
| settings | `.rt-grid/.rt-item/.ds-grid/.ds-aside/.ds-check-row/.ds-ex-*` | 独有 |
| topics | `.tp-grid/.tp-tree/.tp-node/.tp-meta-grid/.tp-desc/.tp-tag*` | 左树右详情 |
| variables | `.v-toolbar/.v-group/.v-group-head/.var-table/.var-detail` | 独有 |
| workspace | `.flow/.step/.rail/.dot/.step-body/.crit/.tpl*` | 五步流程 |
| admin | **无** | 本页不该有 style 块；用全站类 |

### 4.3 必须删除

| 目标 | 位置 |
|---|---|
| admin.html 的 6 处 `.pf-grid`（改为 `.fgrid`），本页保持无 style 块 | admin:37,77,91,122,136,172 |
| charts 的 12 处 `class="btn-xs"` → `class="btn btn-xs"` | charts:62-65,86-89,110-113 |
| 5 处 `#projLine/#ctxBar` 的负边距内联 → 新增 `.ctx-bar`（`margin:-10px 0 22px;border-top:0;padding-top:0`） | baseline:27, charts:31, datasets:26, pack:31, variables:27 |
| workspace 的 10px/8px 圆角与白卡（`.step-body`/`.tpl`/`.verdict`）→ 改 `--r:3px`、去 `background:#FFF`、改"顶线 + 衬线标题" | workspace:40-47, 70-76, 101-107 |
| workspace 的 `<style>` 从 `<head>` 移到 `</main>` 之后 | workspace:8-111 |
| `.empty-ws` → `.empty` | workspace:110 |

### 4.4 实施中补定下的四条约定（原规格没写，落地时发现必须统一）

写下这四条的原因都一样：**同一个意图原本有两个写法，而两个写法在不同页面各生效一半**。一个意图只留一个类、一个方向，改 CSS 才不需要先去数页面。

| 约定 | 定义 | 为什么必须有 |
|---|---|---|
| `.fgrid > .acts.w6` | 半行动作条：`grid-column: span 6; justify-content: flex-start` | §3.1 给 admin 的分配是「初始口令 `w6` · 动作 `w6`（左对齐）」。`.acts` 本身是 `span 12`，`w6 + 12 = 18` 会溢出到下一行，上面那行右边空 6 格。窄屏（≤980px）必须显式退回整行——`.acts.w6` 权重 (0,3,0) 高于断点里的单类选择器 |
| `.spacer` | **只保留 `margin-right: auto` 一个方向**（放行首，吃掉右侧空隙，把按钮推到行尾） | 原先 `.fgrid > .acts > .spacer` 是 `margin-right`、`.form-actions .spacer` 是 `margin-left`。两个方向并存时谁生效取决于选择器顺序，改一次 CSS 按钮就换边。datasets/pack 的「去队列检索试条件」一律：行首 + `.spacer` |
| `.field textarea.code` | 等宽字 + 12px + 1.7 行高的"给机器读的输入" | datasets 与 pack 各写过一次逐字相同的 8 行副本。底色不再单独铺 `#FCFDFE`：主区就是纸，控件靠边框划界 |
| `.legend-note:empty { display: none }` | 轴说明未填时不占位 | `#mortalityNote`/`#trendCaption` 由 JS 填，数据回来前是空的；空元素仍占 `flex-basis:100%` 一整行 + 4px 上边距，图例下方会多一条看不见的缝 |

**配套自检**：`node tools/ui-mock/span-audit.js` —— 按 12 列累加每个 `.fgrid` 容器的直接子项（`.field` 默认 3，`w*` 取数字，`acts` 默认 12，`acts w6` 取 6），报出"行末空 N 格"或"超列被挤到下一行"及其行号，退出码非 0 即不合规。
**为什么必须是脚本**：span 之和不等于 12 时浏览器不报错、布局不塌、任何 DOM 断言都不失败——页面只是"右边缺一块"或"某字段悄悄换了一行"。这条验收项（§5「最后一行不出现右半空白」）只能靠数。

---

## 5. 改造顺序与验收清单

**顺序**（按"每完成一步，15 页同时变好"排序）：

1. `app.css` 加 `.fgrid`/`.hint`/`.empty-line`/`.tabs`/`.ctx-bar`；调控件与主按钮规格；删 107 行死样式。
2. 8 个含表单页把网格类换 `.fgrid` + span（一次性替换 CSS 类名即可，HTML 结构不动）。
3. 删 6 套 `.hint` 变体、13 处内联 padding、5 处负边距内联、3 处 `.req` 重写。
4. cohort 表注 3 条下移 + 纳排空态改 `.empty-line`（这一页是用户抱怨的原点，单独一步）。
5. charts 12 个按钮补 `.btn`；charts/dashboard 图例轴说明归位。
6. admin 补 `.fgrid`；admin/notify/topics 提示条结构修正 + `.tabs`。
7. workspace 去卡片化。

**验收（逐条可在页面上数）**：

- [ ] 任一表单页，同一行所有字段的**左边界**落在同一条竖线上（用浏览器标尺量 x 坐标，误差 0）。
- [ ] 任一表单页，**最后一行不出现右半空白**（span 之和 = 12）。
- [ ] 任一 `.hint`，与被解释控件顶边距离 ≤ 6px，水平起点与控件左边缘对齐。
- [ ] 任一数据表，**第一眼看到的是数字**，口径说明在表格下方。
- [ ] 未设任何筛选条件时，"纳排归因"区块高度 ≤ 60px。
- [ ] 任一视图，`.btn-primary` 数量 ≤ 1（表内除外，表内应为 0）。
- [ ] `grep -c 'style="margin-left:auto"' app/*.html` 全站合计 = **0**（现状 5：charts×2、dashboard、datasets、pack）。datasets/pack 的跨页链接改用 `.field.acts .spacer`（`margin-right:auto`），不再靠内联 `margin-left:auto`。
- [ ] 数据为 0 时，图区不出现"空白 340px 画布"：`buckets.length === 0` 时把 `.figure` 一并隐藏，只保留 `.empty`。
- [ ] `grep -c 'border-radius: *[4-9]\|border-radius: *1[0-9]' app/*.html` = **0**。
- [ ] `grep -n 'class="btn-xs"' app/*.html` = **0**（全部带 `.btn`）。
- [ ] `grep -n 'class="notice-body"' app/*.html` = **0**。
- [ ] `grep -n 'admin.html' 中 pf-grid` = **0**。
- [ ] 不新增任何色值：`grep -Eo '#[0-9A-Fa-f]{3,6}' app.css` 的结果集与改造前一致。

---

## 6. 非样式问题（仅标注，本轮不改后端）

| 现象 | 归属 | 证据 |
|---|---|---|
| cohort 观察项下拉只给前 N 条，用户以为"库里没有这个药" | 后端 | cohort:96–100 注释自述 `MAX_ITEMS_PER_MODULE` 截断 |
| 观察项数据只装载 576 个停留、只到 2025-03-12 | 数据装载 | cohort:292–297 |
| 诊断名 2025 年才上线，2020–2023 普遍为空 | 数据装载 | cohort:57–60 |
| 主诊断覆盖率只能按年解释，页面无法给出"该病种在本院有多少人" | 后端接口缺聚合 | cohort:287–291 |
| topics.html:29 硬编码 `class="kpis k5"`，随后被 `renderKpiBand` 覆写 → 项数 ≠ 5 时首帧跳动一次 | 前端小瑕 | topics:29 与 app.js:328–335 |
