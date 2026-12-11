// 页面状态机的回归脚本（票 01）。前端没有测试框架，这里直接从 index.html 抽取真函数跑，
// 避免"测一份复制品、实现改坏了脚本却还绿"。用法：node scripts/test-demo-phase.mjs
import { readFileSync } from 'node:fs';

const path = new URL('../claw4j-app/src/main/resources/static/demo/index.html', import.meta.url);
const html = readFileSync(path, 'utf8');

/** 抽一个顶层函数：从 `function name(` 到它配对的右花括号。 */
function extract(name) {
    const start = html.indexOf('function ' + name + '(');
    if (start < 0) throw new Error('index.html 里没有函数 ' + name);
    const open = html.indexOf('{', start);
    let depth = 0;
    for (let i = open; i < html.length; i++) {
        if (html[i] === '{') depth++;
        else if (html[i] === '}' && --depth === 0) return html.slice(start, i + 1);
    }
    throw new Error('函数 ' + name + ' 没有闭合');
}

// 这些是页面里真跑的纯逻辑函数。
const sources = ['stalled', 'seconds'].map(extract).join('\n');

// 最小沙箱：只给这些函数需要的全局。$ 返回可写 textContent 的桩，setStatus 不在断言路径上。
const $ = () => ({ textContent: '', className: '' });
const sandbox = { $ };
const state = {};
const STALL_MS = 60000;
const factory = new Function('state', 'STALL_MS', '$',
    sources + '\nreturn { stalled, seconds };');
const { stalled } = factory(state, STALL_MS, $);

let failed = 0;
function check(name, cond) {
    console.log((cond ? 'ok  ' : 'FAIL') + '  ' + name);
    if (!cond) failed++;
}

const old = Date.now() - 180000; // 3 分钟前

// 1. 等人文案：即使事件时间很旧，也不算停滞（现有免疫判据）。
state.running = true;
state.lastEventAt = old;
state.phaseBase = '等你批';
check('等人文案免疫停滞', stalled() === false);

// 2. 本地动作把文案切成"继续跑"后，若时间仍是旧的，会报假停滞——这是要修的 bug。
//    实现正确时：本地动作会把 lastEventAt 推进到现在。这里模拟那一步。
state.phaseBase = '继续跑';
check('修复前：文案变了、时间没推进 → 报假停滞（bug 现场）', stalled() === true);
state.lastEventAt = Date.now();
check('修复后：本地动作推进时间 → 不再报停滞', stalled() === false);

// 3. 真停滞：文案是"正在做"、时间确实很旧，仍必须报。防止把 stalled 改成恒 false。
state.phaseBase = '正在做';
state.lastEventAt = old;
check('真·长时间无事件仍报停滞', stalled() === true);

// 4. 四处本地动作都要记这笔账（静态检查：函数体内出现 noteLocalAction 调用）。
const actions = ['clearWaitingStatus', 'questionExpired', 'approvalsExpired', 'decide'];
for (const fn of actions) {
    const body = extract(fn);
    check(fn + ' 调用了 noteLocalAction', body.includes('noteLocalAction()'));
}

if (failed > 0) {
    console.log('\n' + failed + ' 条未通过');
    process.exit(1);
}
console.log('\n全部通过');
