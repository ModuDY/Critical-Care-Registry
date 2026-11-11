/**
 * 静态资源版本号检查：拦住「改了文件却没升 ?v=」造成的现场新旧样式混杂。
 *
 * 用法：
 *   node tools/check-static-version.js            # 检查
 *   node tools/check-static-version.js --update   # 确信要升版本号后，刷新指纹基线
 *
 * 【为什么要单独做一项检查】
 * 页面里写的是 /css/app.css?v=4.8 这种手写版本号，浏览器据此长期缓存。
 * 改完 CSS 不升号 → 服务端已经是新文件，客户端永远不会重新取，
 * 现场看到的是半新半旧的界面，而且清缓存也不一定管用（受控浏览器里连
 * Ctrl+Shift+R 都不生效）。2026-11-10 那次就在这上面空耗了一轮：
 * curl 取回的 HTML 明明是新的，界面却一直是旧的。
 *
 * 【判据为什么是"指纹变了但版本号没变"】
 * 只比对 HTML 里写的号是否一致，抓不到最常见的失误：改了 css 但一个号都没动。
 * 所以这里记一份内容指纹基线（tools/static-version.lock.json）：
 *   - 指纹变了、号没变  → 阻断，提示把该资源在各页的 ?v= 一起升上去
 *   - 各页号不一致      → 阻断，这是「只升了一部分页面」的直接现场成因
 *   - 引用处没有 ?v=    → 阻断，等于放弃缓存控制
 * 指纹基线用 --update 显式刷新，不做自动写入——自动写就等于没有这道门。
 */

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const ROOT = path.resolve(__dirname, '..');
const STATIC = path.join(ROOT, 'src', 'main', 'resources', 'static');
const LOCK = path.join(__dirname, 'static-version.lock.json');

const UPDATE = process.argv.includes('--update');

/** 递归收集 HTML 文件。 */
function htmlFiles(dir, out = []) {
    for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
        const p = path.join(dir, e.name);
        if (e.isDirectory()) htmlFiles(p, out);
        else if (e.name.endsWith('.html')) out.push(p);
    }
    return out;
}

/** 从 HTML 里提取 静态资源引用 → [{ asset, version, file, line }] */
function references() {
    const refs = [];
    const RE = /(?:href|src)\s*=\s*"(?:[^"]*?)(\/[^"?#]+\.(?:css|js))(?:\?v=([0-9A-Za-z._-]+))?[^"]*"/g;
    for (const file of htmlFiles(STATIC)) {
        const text = fs.readFileSync(file, 'utf8');
        const lines = text.split(/\r?\n/);
        lines.forEach((ln, i) => {
            if (/^\s*(\/\/|\*|\/\*)/.test(ln)) return; // 注释掉的引用不算
            RE.lastIndex = 0;
            let m;
            while ((m = RE.exec(ln)) !== null) {
                refs.push({
                    asset: m[1],
                    version: m[2] || null,
                    file: path.relative(ROOT, file).replace(/\\/g, '/'),
                    line: i + 1,
                });
            }
        });
    }
    return refs;
}

function sha12(fp) {
    return crypto.createHash('sha256').update(fs.readFileSync(fp)).digest('hex').slice(0, 12);
}

const problems = [];
const notes = [];

const refs = references();
if (refs.length === 0) {
    console.log('静态资源版本号检查：未发现任何 .css/.js 引用，检查失效，按阻断处理。');
    process.exit(1);
}

// 按资源归组
const byAsset = new Map();
for (const r of refs) {
    if (!byAsset.has(r.asset)) byAsset.set(r.asset, []);
    byAsset.get(r.asset).push(r);
}

const prevLock = fs.existsSync(LOCK) ? JSON.parse(fs.readFileSync(LOCK, 'utf8')) : { assets: {} };
const nextLock = { assets: {} };

for (const [asset, list] of [...byAsset.entries()].sort()) {
    // 1) 引用处必须带版本号
    const noVer = list.filter((r) => !r.version);
    if (noVer.length > 0) {
        const uniq = [...new Set(noVer.map((r) => r.file + ':' + r.line))];
        problems.push(
            asset + ' 有 ' + noVer.length + ' 处引用没带 ?v=（等于放弃缓存控制）：\n      ' +
            uniq.slice(0, 6).join('\n      ') + (uniq.length > 6 ? '\n      … 另 ' + (uniq.length - 6) + ' 处' : '')
        );
    }

    // 2) 各页版本号必须一致
    const versions = [...new Set(list.filter((r) => r.version).map((r) => r.version))];
    if (versions.length > 1) {
        const detail = versions.map((v) => {
            const files = [...new Set(list.filter((r) => r.version === v).map((r) => path.basename(r.file)))];
            return '      v=' + v + ' → ' + files.length + ' 页：' + files.join(', ');
        }).join('\n');
        problems.push(
            asset + ' 在同一次提交里出现了 ' + versions.length + ' 个版本号，' +
            '只升了一部分页面正是「现场新旧混杂」的成因：\n' + detail
        );
    }

    const version = versions.length === 1 ? versions[0] : (versions.sort().pop() || null);

    // 3) 指纹与版本号必须同步变化
    const fp = path.join(STATIC, asset.replace(/^\//, '').replace(/\//g, path.sep));
    let hash = null;
    if (!fs.existsSync(fp)) {
        problems.push(asset + ' 被页面引用，但文件不存在：' + path.relative(ROOT, fp));
    } else {
        hash = sha12(fp);
        const prev = prevLock.assets[asset];
        if (prev && prev.hash !== hash && prev.version === version) {
            problems.push(
                asset + ' 的内容已经变了（指纹 ' + prev.hash + ' → ' + hash + '），' +
                '但页面里的 ?v= 仍是 ' + version + '。\n' +
                '      浏览器会继续用缓存里的旧文件，现场看到的是旧样式/旧脚本。\n' +
                '      修法：把引用该资源的 ' + list.length + ' 处 ?v= 一起升到下一版本号，' +
                '然后跑 node tools/check-static-version.js --update 刷新基线。'
            );
        }
        if (prev && prev.version !== version) {
            notes.push(asset + ' 版本号 ' + prev.version + ' → ' + version + '（指纹 ' + prev.hash + ' → ' + hash + '）');
        }
        nextLock.assets[asset] = { version, hash };
    }
}

if (UPDATE) {
    if (problems.length > 0) {
        console.log('静态资源版本号检查：存在未解决的问题，拒绝刷新基线。\n');
        problems.forEach((p) => console.log('  - ' + p));
        process.exit(1);
    }
    fs.writeFileSync(LOCK, JSON.stringify(nextLock, null, 2) + '\n', 'utf8');
    console.log('静态资源版本号基线已刷新：' + path.relative(ROOT, LOCK));
    for (const [k, v] of Object.entries(nextLock.assets)) {
        console.log('  ' + k + '  v=' + v.version + '  ' + v.hash);
    }
    process.exit(0);
}

if (problems.length > 0) {
    console.log('静态资源版本号检查：' + problems.length + ' 项阻断\n');
    problems.forEach((p) => console.log('  - ' + p));
    console.log('\n结果：阻断（' + problems.length + ' 项）');
    process.exit(1);
}

const summary = [...byAsset.entries()]
    .map(([a, l]) => a + ' v=' + (l.find((r) => r.version) || {}).version + '（' + l.length + ' 处）')
    .join('；');
if (notes.length > 0) notes.forEach((n) => console.log('  变动：' + n));
console.log('静态资源版本号检查：通过（' + byAsset.size + ' 个资源、' + refs.length + ' 处引用）');
console.log('  ' + summary);
