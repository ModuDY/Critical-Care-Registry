// 无生产依赖：由 PermissionHttpTest 的本机 HTTP 桥接真实 MVC/JDBC 和独立 H2。
const {spawn} = require('child_process');
const fs = require('fs');
const path = require('path');
const assert = require('assert/strict');
const base = process.argv[2];
const edge = process.env.SHOT_BROWSER || 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe';
const port = 9600 + Math.floor(Math.random() * 500);
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const proc = spawn(edge, ['--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
    '--remote-debugging-port=' + port, '--user-data-dir=' + path.resolve('.workbuddy/tmp/permission-browser-' + port), 'about:blank'],
    {stdio: 'ignore', windowsHide: true});
let ws;
(async function () {
    let targets;
    for (let i = 0; i < 60; i++) {
        try { targets = await (await fetch('http://127.0.0.1:' + port + '/json/list')).json(); break; }
        catch (error) { await sleep(150); }
    }
    assert(targets, '浏览器调试端口未启动');
    ws = new WebSocket(targets.find(target => target.type === 'page').webSocketDebuggerUrl);
    await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = reject; });
    let id = 0;
    const pending = new Map();
    const errors = [];
    ws.onmessage = event => {
        const message = JSON.parse(event.data);
        if (message.id && pending.has(message.id)) {
            const callback = pending.get(message.id);
            pending.delete(message.id);
            message.error ? callback.reject(new Error(JSON.stringify(message.error))) : callback.resolve(message.result);
        }
        if (message.method === 'Runtime.exceptionThrown') errors.push(message.params.exceptionDetails.text);
    };
    const send = (method, params = {}) => new Promise((resolve, reject) => {
        const requestId = ++id;
        pending.set(requestId, {resolve, reject});
        ws.send(JSON.stringify({id: requestId, method, params}));
    });
    const evaluate = async expression => {
        const result = await send('Runtime.evaluate', {expression, awaitPromise: true, returnByValue: true});
        if (result.exceptionDetails) throw new Error(JSON.stringify(result.exceptionDetails));
        return result.result.value;
    };
    const wait = async expression => {
        for (let i = 0; i < 100; i++) { if (await evaluate(expression)) return; await sleep(80); }
        throw new Error('等待失败：' + expression);
    };
    const login = async user => {
        const response = await fetch(base + '/api/auth/login', {method: 'POST', headers: {'Content-Type': 'application/json'},
            body: JSON.stringify({username: user, password: 'local-test-password'})});
        assert.equal(response.status, 200);
        const token = response.headers.get('set-cookie').match(/ccr_token=([^;]+)/)[1];
        await send('Network.setCookie', {name: 'ccr_token', value: token, url: base, path: '/'});
    };
    await send('Page.enable'); await send('Runtime.enable'); await send('Network.enable');
    await send('Emulation.setDeviceMetricsOverride', {width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false});
    await login('admin');
    await send('Page.navigate', {url: base + '/app/admin'});
    await wait('!!document.querySelector("[data-user-role=analyst]")');
    await evaluate('document.querySelector("[data-user-role=analyst]").value="VIEWER"; document.querySelector("[data-user-role=analyst]").dispatchEvent(new Event("change",{bubbles:true}))');
    await wait('document.querySelector("#noticeSlot").textContent.includes("已更新") && document.querySelector("[data-user-role=analyst]").value==="VIEWER"');
    await login('chief');
    await send('Page.navigate', {url: base + '/app/admin'});
    await wait('!!document.querySelector("#sideName") && document.querySelector("#sideName").textContent==="chief"');
    assert.equal(await evaluate('document.querySelector("[data-tab=users]").hidden'), true);
    assert.equal(await evaluate(`!!document.querySelector('a[href="/app/admin"]')`), true);
    await evaluate('document.querySelector("#mProject").value="P1"; document.querySelector("#mLoad").click()');
    await wait('!!document.querySelector("[data-member-role=analyst]")');
    await evaluate('document.querySelector("[data-member-role=analyst]").value="VIEWER"; document.querySelector("[data-member-role=analyst]").dispatchEvent(new Event("change",{bubbles:true}))');
    await wait('document.querySelector("#noticeSlot").textContent.includes("已更新成员权限")');
    await evaluate('document.querySelector("[data-tab=acl]").click(); document.querySelector("#aDataset").value="DS1"; document.querySelector("#aLoad").click()');
    await wait('!document.querySelector("#aAddCard").hidden');
    await evaluate('document.querySelector("#aGrantee").value="viewer"; document.querySelector("#aLevel").value="READ"; document.querySelector("#aForm").requestSubmit()');
    await wait('!!document.querySelector("[data-who=viewer]")');
    await evaluate('document.querySelector("[data-who=viewer]").click()');
    await wait('document.querySelector("#noticeSlot").textContent.includes("已撤销")');
    await login('entry');
    await send('Page.navigate', {url: base + '/app/entry?projectCode=P1'});
    await wait('!!document.querySelector("#records") && document.querySelector("#records").textContent.includes("暂无研究记录")');
    assert.equal(await evaluate(`!!document.querySelector('a[href="/app/charts"]')`), false);
    await evaluate('document.querySelector("#record").value="BROWSER-A";document.querySelector("#subject").value="SUBJECT-A";document.querySelector("[data-key]").value="research_score";document.querySelector("[data-value]").value="3";document.querySelector("#entryForm").requestSubmit()');
    await wait('document.querySelector("#notice").textContent.includes("版本 1")');
    await evaluate('document.querySelector("[data-edit]").click();document.querySelector("[data-value]").value="4";document.querySelector("#entryForm").requestSubmit()');
    await wait('document.querySelector("#notice").textContent.includes("版本 2")');
    assert.equal(await evaluate('document.documentElement.scrollWidth > innerWidth'), false);
    fs.writeFileSync('.workbuddy/tmp/permissions-entry.png', Buffer.from((await send('Page.captureScreenshot', {format: 'png'})).data, 'base64'));
    assert.deepEqual(errors, []);
    console.log('PASS：管理员改角色；PI 管成员、授撤数据集权限；录入员新增/修改；导航隔离；无脚本错误；截图已保存。');
    await send('Browser.close');
})().catch(error => { console.error(error); process.exitCode = 1; }).finally(() => { if (ws) ws.close(); proc.kill(); });
