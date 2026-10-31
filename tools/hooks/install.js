/**
 * 安装 git 钩子。
 *
 * 用法：node tools/hooks/install.js
 *
 * 【为什么要一个 Node 安装器，而不是只用 install.sh】
 * 本机 PATH 里没有 `sh`（只有 git 自带的 Git\bin\sh.exe），直接跑 `sh install.sh`
 * 会失败。而钩子本身必须是 sh 脚本（git 在 Windows 上用自带 sh 执行 .git/hooks/*），
 * 所以分工是：用 Node 完成"复制 + 设权限"这件平台相关的事，钩子内容仍是 sh。
 *
 * 失败方向：任何一步失败都以非 0 退出并明确说原因，不静默半装。
 */

const fs = require('fs');
const path = require('path');
const { execFileSync, spawnSync } = require('child_process');

const ROOT = execFileSync('git', ['rev-parse', '--show-toplevel'], { encoding: 'utf8' }).trim();
const SRC = path.join(ROOT, 'tools', 'hooks', 'pre-commit');
const DST = path.join(ROOT, '.git', 'hooks', 'pre-commit');

if (!fs.existsSync(SRC)) {
    console.error('缺少钩子源文件: ' + SRC);
    process.exit(1);
}

// 已存在则备份，避免覆盖别人本地自定的钩子
if (fs.existsSync(DST)) {
    const stamp = new Date().toISOString().replace(/[-:T.]/g, '').slice(0, 14);
    const bak = DST + '.bak.' + stamp;
    fs.copyFileSync(DST, bak);
    console.log('已有 pre-commit，已备份为 ' + path.basename(bak));
}

fs.copyFileSync(SRC, DST);
// Windows 上 chmod 对 euid 无意义，但 git 在 Unix 系宿主上依赖可执行位
try {
    fs.chmodSync(DST, 0o755);
} catch (e) {
    console.log('（chmod 跳过：' + e.message + '）');
}

console.log('已安装 ' + DST);

// ---- 自检：真的能拦住吗 ----
// 只"复制成功"不算装好。这里直接跑一次暂存扫描，确认脚本本身可执行。
console.log('\n自检：');
const probe = spawnSync(process.execPath, [path.join(ROOT, 'tools', 'scan-secrets.js'), '--staged'], {
    cwd: ROOT,
    encoding: 'utf8',
});
if (probe.error) {
    console.error('  扫描器无法运行: ' + probe.error.message);
    process.exit(1);
}
const last = (probe.stdout || '').trim().split(/\r?\n/).filter(Boolean).pop() || '(无输出)';
console.log('  scan-secrets --staged → ' + last);

// 提示 git 是否会在提交时真的调用它
const hs = spawnSync('git', ['config', 'core.hooksPath'], { cwd: ROOT, encoding: 'utf8' });
if (hs.status === 0 && hs.stdout.trim()) {
    console.log('\n  注意：core.hooksPath 被设为 "' + hs.stdout.trim() + '"，');
    console.log('  该设置会覆盖 .git/hooks，本钩子可能不会被执行，请确认。');
}

console.log('\n用法：');
console.log('  跳过单次：PRE_COMMIT_SKIP_SECRETS=1 git commit ...');
console.log('  卸载：删除 .git/hooks/pre-commit');
