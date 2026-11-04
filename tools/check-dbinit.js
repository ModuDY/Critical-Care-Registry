/**
 * 门禁：DbInit 的幂等能力（编译 + 行为测试）。
 *
 * 【为什么需要这道门禁】
 * 「能不能重复执行」是 install.sh 全部简化逻辑的前提：
 * 因为建表幂等，探测失败才不必停手、现场重跑才安全、提示文案才敢删。
 * 一旦有人把幂等改回「不做任何已存在就跳过」，表面上脚本照样能跑，
 * 但现场中断一次就再也装不上（重跑必撞「对象已存在」，只能 DROP 库），
 * 而静态检查（命名/行尾/版本/涉密）一条都发现不了这种情况。
 * 所以这里直接编译并跑行为测试，把约定钉在门禁上。
 *
 * 检查分两层：
 *   1) 能编译：目标 Java 8（现场宿主机常常只有 Java 8，class 主版本必须 ≤52）
 *   2) 行为对：对象已存在 → 不执行 CREATE；不存在 → 执行；非创建语句 → 原样执行
 *
 * 退出码：0 = 通过；1 = 阻断。
 */

const { spawnSync } = require('child_process');
const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');
const SRC = path.join(ROOT, 'tools', 'db-init', 'DbInit.java');
const OUT = path.join(ROOT, 'target', 'dbinit-gate');

function run(cmd, args) {
    return spawnSync(cmd, args, { cwd: ROOT, encoding: 'utf8', maxBuffer: 16 * 1024 * 1024 });
}

function findJavac() {
    // 先看 JAVA_HOME，再退到 PATH
    if (process.env.JAVA_HOME) {
        const p = path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'javac.exe' : 'javac');
        if (fs.existsSync(p)) return p;
    }
    const r = run('javac', ['-version']);
    return r.status === 0 ? 'javac' : null;
}

function main() {
    if (!fs.existsSync(SRC)) {
        console.error('缺少 tools/db-init/DbInit.java —— 现场无客户端时的唯一自动通道');
        process.exit(1);
    }

    const javac = findJavac();
    if (!javac) {
        console.error('找不到 javac，无法验证 DbInit（需要 JDK，不只是 JRE）');
        process.exit(1);
    }

    fs.rmSync(OUT, { recursive: true, force: true });
    fs.mkdirSync(OUT, { recursive: true });

    // 1) 编译：必须能按 Java 8 目标编出来
    const testSrcs = ['DbInitParseTest.java', 'DbInitIdempotentTest.java',
                      'DbSeedIdempotentTest.java', 'DbUniqTolerantTest.java']
        .map(f => path.join(ROOT, 'tools', 'db-init', f))
        .filter(f => fs.existsSync(f));

    let r = run(javac, ['--release', '8', '-encoding', 'UTF-8', '-d', OUT, SRC]);
    if (r.status !== 0) {
        // --release 8 在 JDK 8 上不支持，退回 -source/-target
        r = run(javac, ['-encoding', 'UTF-8', '-source', '8', '-target', '8', '-d', OUT, SRC]);
    }
    if (r.status !== 0) {
        console.error('DbInit.java 编译失败（必须保持 Java 8 兼容）：');
        console.error((r.stdout + r.stderr).split('\n').filter(Boolean).slice(0, 20).join('\n'));
        process.exit(1);
    }
    console.log('编译通过（目标 Java 8）');

    // 1b) 内部类必须一起产出：漏进包就是运行期 NoClassDefFoundError。
    //     现场踩过一次：包里只有 DbInit.class，探测和建表都正常跑起来，
    //     中途调用 Failure 才崩 —— 那一轮已经建好了若干表，日志里全是「已存在，跳过」，
    //     看起来离成功很近，实际崩在错误处理路径上，极难定位。
    //     javac 必然产出内部类，所以判据是「主 class 带出的内部类个数 > 0」，
    //     以后新增内部类自动覆盖，不用改这里。
    const produced = fs.readdirSync(OUT).filter(f => /^DbInit[$.]/ .test(f) && f.endsWith('.class'));
    const inner = produced.filter(f => f.startsWith('DbInit$'));
    if (inner.length === 0) {
        console.error('DbInit 编译后没有产出任何内部类（DbInit$*.class）—— 打包会漏掉它们');
        process.exit(1);
    }
    console.log(`编译产物齐全：${produced.length} 个 class（含内部类 ${inner.join(', ')}）`);

    // 2) 行为测试
    if (testSrcs.length === 0) {
        console.error('缺少行为测试（DbInitParseTest / DbInitIdempotentTest）');
        process.exit(1);
    }
    r = run(javac, ['-encoding', 'UTF-8', '-d', OUT, '-cp', OUT].concat(testSrcs));
    if (r.status !== 0) {
        console.error('测试代码编译失败：');
        console.error((r.stdout + r.stderr).split('\n').filter(Boolean).slice(0, 15).join('\n'));
        process.exit(1);
    }

    let failed = 0;
    // DbSeedIdempotentTest 需要仓库根路径（它要读 deploy/sql/*/013_sys_user.sql）
    for (const [cls, extraArgs] of [
        ['DbInitParseTest', []],
        ['DbInitIdempotentTest', []],
        ['DbSeedIdempotentTest', [ROOT]],
        ['DbUniqTolerantTest', []],
    ]) {
        // -Dfile.encoding=UTF-8：否则 LANG=C 下中文断言与输出会乱码，产生假结果
        const t = run('java', ['-Dfile.encoding=UTF-8', '-cp', OUT, cls].concat(extraArgs));
        const out = (t.stdout || '') + (t.stderr || '');
        const verdict = out.trim().split(/\r?\n/).filter(l => /通过|失败/.test(l)).pop() || '';
        if (t.status !== 0) {
            failed++;
            console.log('  [阻断] ' + cls + ' 未通过');
            // 只打失败行：通过行太多，掩住问题
            out.split(/\r?\n/).filter(l => l.includes('[NG]') || l.includes('Exception')).forEach(l => console.log('    ' + l.trim()));
        } else {
            console.log('  [通过] ' + cls + '  ' + verdict.trim());
        }
    }

    if (failed > 0) {
        console.log('结果：DbInit 幂等能力验证未通过（建表不可重跑，install.sh 的全部简化都会失效）');
        process.exit(1);
    }
    console.log('结果：DbInit 幂等能力通过（建表/索引/加列 对象存在即跳过，可重复执行）');
}

main();
