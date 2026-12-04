/**
 * 电脑被控端 —— 让平板/手机通过浏览器远程控制这台电脑
 *
 * 工作方式：
 *   1. 启动 screen-io.ps1 子进程负责截屏和键鼠注入
 *   2. 连接中继服务器并注册为被控端（role=device）
 *   3. 把屏幕帧推给中继，把控制端的按键鼠标指令转发给子进程
 */

const { spawn } = require('child_process');
const path = require('path');
const fs = require('fs');
const os = require('os');
const crypto = require('crypto');
const WebSocket = require('ws');

const CONFIG_FILE = path.join(__dirname, 'config.json');
const DEVICE_FILE = path.join(__dirname, 'device.json');

// 控制台输出同时写入文件，方便排查问题时查看（超过 2MB 时自动清空）
const LOG_FILE = path.join(__dirname, 'agent.log');
const consoleLog = console.log.bind(console);
console.log = (...args) => {
    consoleLog(...args);
    try {
        if (fs.existsSync(LOG_FILE) && fs.statSync(LOG_FILE).size > 2 * 1024 * 1024) {
            fs.writeFileSync(LOG_FILE, '');
        }
        fs.appendFileSync(LOG_FILE, `[${new Date().toLocaleString()}] ${args.join(' ')}\n`);
    } catch (e) {
        // 写日志失败不影响主流程
    }
};

const defaults = {
    server: '',
    code: '',
    maxWidth: 1280,
    quality: 50,
    fps: 15,
    // 永久链接是否免确认（默认信任已绑定过的控制端）
    autoAccept: true
};

let config = Object.assign({}, defaults);
try {
    if (fs.existsSync(CONFIG_FILE)) {
        config = Object.assign(config, JSON.parse(fs.readFileSync(CONFIG_FILE, 'utf8')));
    }
} catch (e) {
    console.error('读取 config.json 失败:', e.message);
}

// 没有单独配置服务器地址时，复用项目根目录 config.txt 里的 SERVER_IP
if (!config.server) {
    const rootConfig = path.join(__dirname, '..', 'config.txt');
    try {
        if (fs.existsSync(rootConfig)) {
            const text = fs.readFileSync(rootConfig, 'utf8');
            // 逐行读取并跳过注释行，避免把示例里的 SERVER_IP=xx 当成真实配置
            for (const line of text.split(/\r?\n/)) {
                const trimmed = line.trim();
                if (!trimmed || trimmed.startsWith('#')) continue;
                const m = trimmed.match(/^SERVER_IP\s*=\s*(.+)$/);
                if (m && m[1].trim()) {
                    config.server = `wss://${m[1].trim()}:3000`;
                    console.log(`已从 config.txt 读取服务器地址：${m[1].trim()}`);
                    break;
                }
            }
        }
    } catch (e) {
        // 读不到就走下面的报错提示
    }
}

if (!config.server || config.server.indexOf('你的服务器IP') >= 0) {
    console.error('');
    console.error('未找到中继服务器地址，请任选一种方式配置：');
    console.error('  1) 在项目根目录 config.txt 里写：SERVER_IP=你的服务器IP');
    console.error('  2) 或在 computer-agent\\config.json 里写："server": "wss://你的服务器IP:3000"');
    console.error('');
    process.exit(1);
}

// 配对码：配置里固定就沿用，否则每次启动随机生成
let pairingCode = String(config.code || '').trim();
if (!pairingCode) {
    pairingCode = String(Math.floor(100000 + Math.random() * 900000));
}

// 设备唯一标识：写入 device.json，永久链接靠它找到这台电脑
function loadDeviceId() {
    try {
        if (fs.existsSync(DEVICE_FILE)) {
            const data = JSON.parse(fs.readFileSync(DEVICE_FILE, 'utf8'));
            if (data && data.deviceId) return String(data.deviceId);
        }
    } catch (e) {
        // 文件损坏就重新生成
    }
    const id = 'pc-' + crypto.randomBytes(8).toString('hex');
    try {
        fs.writeFileSync(DEVICE_FILE, JSON.stringify({ deviceId: id }, null, 2));
    } catch (e) {
        // 写不进去也不影响本次运行
    }
    return id;
}

const deviceId = loadDeviceId();

// 永久链接申请期间暂停键鼠转发，等本机确认
let linkPending = false;

let ws = null;
let confirmed = false;
let shouldReconnect = true;
let reconnectTimer = null;
let ps = null;

// ============ 截屏 / 输入子进程 ============

function startScreenIo() {
    const script = path.join(__dirname, 'screen-io.ps1');
    ps = spawn('powershell.exe', [
        '-NoProfile',
        '-ExecutionPolicy', 'Bypass',
        '-File', script,
        '-MaxWidth', String(config.maxWidth),
        '-Quality', String(config.quality),
        '-Fps', String(config.fps)
    ], { windowsHide: true });

    let stdoutBuf = '';
    ps.stdout.on('data', (chunk) => {
        stdoutBuf += chunk.toString('ascii');
        let idx;
        while ((idx = stdoutBuf.indexOf('\n')) >= 0) {
            const line = stdoutBuf.slice(0, idx).trim();
            stdoutBuf = stdoutBuf.slice(idx + 1);
            if (line.startsWith('F') && line.length > 1) {
                sendFrame(Buffer.from(line.slice(1), 'base64'));
            }
        }
        // 防止异常情况下缓冲区无限增长
        if (stdoutBuf.length > 8 * 1024 * 1024) {
            stdoutBuf = '';
        }
    });

    ps.stderr.on('data', (chunk) => {
        const text = chunk.toString().trim();
        if (!text) return;
        console.log('[截屏]', text);
        // 锁屏状态变化要告诉控制端，否则对方只会看到画面停住不动
        if (text.indexOf('SCREEN_LOCKED') >= 0) notifyScreenState(true);
        if (text.indexOf('SCREEN_UNLOCKED') >= 0) notifyScreenState(false);
    });

    ps.on('exit', (code) => {
        console.log(`[截屏] 子进程退出（码 ${code}）`);
        ps = null;
        if (shouldReconnect) {
            console.log('[截屏] 3 秒后重启截屏进程...');
            setTimeout(startScreenIo, 3000);
        }
    });

    ps.on('error', (err) => {
        console.error('[截屏] 启动失败:', err.message);
    });
}

function sendToScreen(cmd) {
    if (ps && ps.stdin.writable) {
        ps.stdin.write(JSON.stringify(cmd) + '\n');
    }
}

/** 把电脑锁屏/解锁状态通知给控制端 */
function notifyScreenState(locked) {
    if (!confirmed || !ws || ws.readyState !== WebSocket.OPEN) return;
    ws.send(JSON.stringify({ type: locked ? 'screen_locked' : 'screen_unlocked' }));
}

// ============ 连接中继服务器 ============

function connect() {
    // 服务器用的是自签名证书，这里不做证书链校验（与手机被控端等同级别信任）
    ws = new WebSocket(config.server, {
        rejectUnauthorized: false,
        handshakeTimeout: 10000
    });

    ws.on('open', () => {
        console.log('[服务器] 已连接，正在注册...');
        ws.send(JSON.stringify({
            type: 'register',
            role: 'device',
            code: pairingCode,
            deviceId,
            autoAccept: config.autoAccept !== false,
            deviceInfo: {
                platform: 'windows',
                model: os.hostname(),
                os: `Windows ${os.release()}`
            }
        }));
    });

    ws.on('message', (data, isBinary) => {
        if (isBinary) return;
        let msg;
        try {
            msg = JSON.parse(data.toString());
        } catch (e) {
            return;
        }
        handleServerMessage(msg);
    });

    ws.on('close', (code) => {
        const wasConfirmed = confirmed;
        confirmed = false;
        // 连接断了也要恢复系统的息屏策略
        if (wasConfirmed) sendToScreen({ c: 'awake', on: false });
        if (wasConfirmed) {
            console.log(`[服务器] 连接已断开（码 ${code}），3 秒后重连...`);
        }
        scheduleReconnect();
    });

    ws.on('error', (err) => {
        console.log('[服务器] 连接错误:', err.message);
    });
}

function scheduleReconnect() {
    if (!shouldReconnect) return;
    if (reconnectTimer) return;
    reconnectTimer = setTimeout(() => {
        reconnectTimer = null;
        if (shouldReconnect) connect();
    }, 3000);
}

function handleServerMessage(msg) {
    switch (msg.type) {
        case 'registered': {
            const assigned = String(msg.code || '');
            if (assigned && assigned !== pairingCode) {
                pairingCode = assigned;
                console.log(`[服务器] 配对码已被占用，服务器重新分配：${pairingCode}`);
            }
            printPairingBanner();
            break;
        }
        case 'controller_request':
            console.log('');
            console.log('>>> 有控制端请求连接，正在等待本机确认...');
            console.log('>>> 本版本自动接受（如需手动确认请告知）');
            // 自动确认：电脑被控端无人值守，直接放行
            confirmConnection();
            break;
        case 'link_request':
            // 永久链接申请：弹窗让机主确认，期间不接受任何操作
            linkPending = true;
            console.log('');
            console.log('>>> 控制端申请建立永久链接，等待本机确认...');
            askConfirm(
                '永久链接申请',
                '控制端请求与本机建立永久链接。\n\n同意后，对方以后可以直接连入这台电脑，不再需要配对码。\n\n是否同意？',
                (agree) => {
                    linkPending = false;
                    sendLinkAnswer(agree);
                    console.log(agree ? '[永久链接] 已同意' : '[永久链接] 已拒绝');
                }
            );
            break;
        case 'link_created':
            console.log('[永久链接] 已建立，控制端以后可以免配对码直接连入');
            break;
        case 'link_rejected':
            linkPending = false;
            console.log('[永久链接] 对方未同意本次申请');
            break;
        case 'link_timeout':
            linkPending = false;
            console.log('[永久链接] 申请已超时失效');
            break;
        case 'link_failed':
            linkPending = false;
            console.log(`[永久链接] 申请失败：${msg.message || '未知原因'}`);
            break;
        case 'link_revoked':
            console.log('[永久链接] 这台设备与控制端的绑定已解除');
            break;
        case 'paired':
            confirmed = true;
            console.log('[状态] 控制端已接入，开始传输画面');
            // 有人控制期间不让电脑息屏
            sendToScreen({ c: 'awake', on: true });
            break;
        case 'queued':
            console.log(`[状态] 服务器繁忙，当前排队第 ${msg.position} 位`);
            break;
        case 'controller_disconnected':
            confirmed = false;
            console.log('[状态] 控制端已断开，等待新的连接...');
            sendToScreen({ c: 'awake', on: false });
            break;
        default:
            forwardToScreen(msg);
            break;
    }
}

function confirmConnection() {
    if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ type: 'confirm_connection' }));
    }
}

function sendLinkAnswer(accept) {
    if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({
            type: 'link_answer',
            accept: !!accept,
            autoAccept: config.autoAccept !== false
        }));
    }
}

/**
 * 弹出 Windows 原生确认框（异步，不阻塞事件循环）
 * 用 -EncodedCommand 传脚本，避免中文在命令行里乱码
 */
function askConfirm(title, text, callback) {
    const quote = (s) => `'${String(s).replace(/'/g, "''")}'`;
    const script = [
        'Add-Type -AssemblyName System.Windows.Forms',
        `$r = [System.Windows.Forms.MessageBox]::Show(${quote(text)}, ${quote(title)}, 'YesNo', 'Question')`,
        'Write-Output $r'
    ].join('; ');
    const encoded = Buffer.from(script, 'utf16le').toString('base64');

    let done = false;
    const finish = (result) => {
        if (done) return;
        done = true;
        callback(result);
    };

    try {
        const child = spawn('powershell.exe',
            ['-NoProfile', '-STA', '-EncodedCommand', encoded],
            { windowsHide: true });

        let out = '';
        child.stdout.on('data', (chunk) => { out += chunk.toString(); });
        child.on('error', () => finish(false));
        child.on('close', () => finish(/^Yes/i.test(out.trim())));

        // 60 秒没人点，等同拒绝，和服务端的超时保持一致
        setTimeout(() => {
            if (done) return;
            try { child.kill(); } catch (e) { /* 忽略 */ }
            finish(false);
        }, 60000);
    } catch (e) {
        finish(false);
    }
}

// ============ 控制指令转发 ============

const BUTTON_MAP = { left: 'l', right: 'r', middle: 'm', l: 'l', r: 'r', m: 'm' };

let moveCount = 0;

const VK_MAP = {
    Enter: 0x0D, Tab: 0x09, Escape: 0x1B, Esc: 0x1B,
    Backspace: 0x08, Delete: 0x2E, Space: 0x20,
    ArrowLeft: 0x25, ArrowUp: 0x26, ArrowRight: 0x27, ArrowDown: 0x28,
    Home: 0x24, End: 0x23, PageUp: 0x21, PageDown: 0x22,
    Control: 0x11, ControlLeft: 0x11, ControlRight: 0x11,
    Shift: 0x10, ShiftLeft: 0x10, ShiftRight: 0x10,
    Alt: 0x12, AltLeft: 0x12, AltRight: 0x12,
    Meta: 0x5B, MetaLeft: 0x5B, MetaRight: 0x5C,
    CapsLock: 0x14, F1: 0x70, F2: 0x71, F3: 0x72, F4: 0x73, F5: 0x74,
    F6: 0x75, F7: 0x76, F8: 0x77, F9: 0x78, F10: 0x79, F11: 0x7A, F12: 0x7B
};

function forwardToScreen(msg) {
    // 永久链接申请期间冻结操作
    if (linkPending) return;

    const x = typeof msg.x === 'number' ? msg.x : null;
    const y = typeof msg.y === 'number' ? msg.y : null;
    const button = BUTTON_MAP[msg.button] || 'l';

    // 移动类指令量很大，只统计不逐条打印
    if (msg.type === 'mouse_move' || msg.type === 'swipe_move') {
        moveCount++;
    } else {
        console.log(`[指令] ${msg.type}${x !== null ? ` (${Math.round(x)},${Math.round(y)})` : ''}` +
            (moveCount ? ` [期间移动 ${moveCount} 次]` : ''));
        moveCount = 0;
    }

    switch (msg.type) {
        // 电脑端专有指令
        case 'mouse_move':
            if (x !== null) sendToScreen({ c: 'mv', x, y });
            break;
        case 'mouse_down':
            sendToScreen({ c: 'down', x, y, b: button });
            break;
        case 'mouse_up':
            sendToScreen({ c: 'up', x, y, b: button });
            break;
        case 'mouse_click':
            sendToScreen({ c: 'click', x, y, b: button });
            break;
        case 'wheel':
            sendToScreen({ c: 'wheel', d: msg.delta || 0 });
            break;
        case 'key': {
            const vk = VK_MAP[msg.key] || (typeof msg.vk === 'number' ? msg.vk : 0);
            if (vk) sendToScreen({ c: 'key', vk, a: msg.action === 'up' ? 'up' : 'down' });
            break;
        }
        case 'type':
            if (msg.text) sendToScreen({ c: 'text', t: String(msg.text) });
            break;
        case 'settings':
            // 控制端下发的画质设置（分辨率/质量/帧率），作为自适应上限
            console.log(`[画质] 控制端设置为 ${msg.maxWidth}px q=${msg.quality} fps=${msg.fps}`);
            if (typeof msg.maxWidth === 'number' && msg.maxWidth > 0) config.maxWidth = msg.maxWidth;
            if (typeof msg.quality === 'number' && msg.quality > 0) config.quality = msg.quality;
            if (typeof msg.fps === 'number' && msg.fps > 0) config.fps = msg.fps;
            curWidth = config.maxWidth;
            curQuality = config.quality;
            goodStreak = 0;
            dropStreak = 0;
            sendToScreen({ c: 'cfg', maxWidth: config.maxWidth, quality: config.quality, fps: config.fps });
            break;

        // 手机版控制页面发来的指令，映射成鼠标操作
        case 'tap':
            if (x !== null) sendToScreen({ c: 'click', x, y, b: 'l' });
            break;
        case 'swipe_move':
            if (x !== null) sendToScreen({ c: 'mv', x, y });
            break;
        case 'swipe':
            // 拖动：先按下起点，移到终点，再抬起
            if (x !== null && typeof msg.x2 === 'number') {
                sendToScreen({ c: 'down', x: msg.x1, y: msg.y1, b: 'l' });
                sendToScreen({ c: 'mv', x: msg.x2, y: msg.y2 });
                sendToScreen({ c: 'up', x: msg.x2, y: msg.y2, b: 'l' });
            }
            break;
        case 'keyevent':
            handleKeyEvent(msg.action);
            break;
        default:
            break;
    }
}

// 手机版按键映射到 Windows 快捷键
function handleKeyEvent(action) {
    switch (action) {
        case 'back':
            sendToScreen({ c: 'key', vk: 0x0D, a: 'down' });
            sendToScreen({ c: 'key', vk: 0x0D, a: 'up' });
            break;
        case 'home':
            sendToScreen({ c: 'key', vk: 0x5B, a: 'down' });
            sendToScreen({ c: 'key', vk: 0x44, a: 'down' });
            sendToScreen({ c: 'key', vk: 0x44, a: 'up' });
            sendToScreen({ c: 'key', vk: 0x5B, a: 'up' });
            break;
        case 'recents':
            // Alt+Tab 切换窗口
            sendToScreen({ c: 'key', vk: 0x12, a: 'down' });
            sendToScreen({ c: 'key', vk: 0x09, a: 'down' });
            sendToScreen({ c: 'key', vk: 0x09, a: 'up' });
            sendToScreen({ c: 'key', vk: 0x12, a: 'up' });
            break;
        default:
            break;
    }
}

// ============ 画面推送 ============

// 网络拥塞时直接丢帧，避免延迟越积越大
const MAX_BUFFERED = 128 * 1024;

// 控制端选择的画质就是上限，实际发送会根据网络自动降档，恢复后再回到上限
let curWidth = config.maxWidth;
let curQuality = config.quality;
const MIN_WIDTH = 1024;
const MIN_QUALITY = 40;

let dropStreak = 0;
let goodStreak = 0;

function sendFrame(jpeg) {
    if (!confirmed || !ws || ws.readyState !== WebSocket.OPEN) return;
    if (ws.bufferedAmount > MAX_BUFFERED) {
        // 发不出去就别再往里塞，否则延迟会一直累积
        dropStreak++;
        if (dropStreak === 1) console.log(`[画质] 上行拥塞，积压 ${(ws.bufferedAmount / 1024).toFixed(0)}KB，开始丢帧`);
        return;
    }
    dropStreak = 0;
    ws.send(jpeg);
}

/** 按当前带宽自适应调整分辨率/画质，dir=-1 降档，dir=+1 升档 */
function adjustQuality(dir) {
    let w = curWidth;
    let q = curQuality;

    if (dir < 0) {
        if (q > MIN_QUALITY) {
            q = Math.max(MIN_QUALITY, q - 10);
        } else if (w > MIN_WIDTH) {
            w = Math.max(MIN_WIDTH, Math.round(w * 0.8));
        } else {
            return;
        }
    } else {
        // 先恢复分辨率，再恢复画质
        if (w < config.maxWidth) {
            w = Math.min(config.maxWidth, Math.round(w * 1.25));
            q = config.quality;
        } else if (q < config.quality) {
            q = Math.min(config.quality, q + 10);
        } else {
            return;
        }
    }

    if (w === curWidth && q === curQuality) return;
    curWidth = w;
    curQuality = q;
    console.log(`[画质] 自动${dir < 0 ? '降档' : '升档'}：${w}px q=${q}`);
    sendToScreen({ c: 'cfg', maxWidth: w, quality: q, fps: config.fps });
}

// 每秒检查一次积压情况：积压说明带宽不够，长期空闲就慢慢升回去
setInterval(() => {
    if (!confirmed || !ws || ws.readyState !== WebSocket.OPEN) return;
    const backlog = ws.bufferedAmount;
    if (backlog > MAX_BUFFERED / 2 || dropStreak > 3) {
        goodStreak = 0;
        adjustQuality(-1);
    } else if (backlog < 16 * 1024) {
        goodStreak++;
        if (goodStreak >= 4) {
            goodStreak = 0;
            adjustQuality(1);
        }
    }
    dropStreak = 0;
}, 1000);

// ============ 启动 ============

function printPairingBanner() {
    console.log('');
    console.log('========================================');
    console.log('  电脑已被控端已就绪');
    console.log('========================================');
    console.log(`  配对码:  ${pairingCode}`);
    console.log(`  主机名:  ${os.hostname()}`);
    console.log('');
    console.log('  在平板/手机浏览器打开控制页面，');
    console.log('  输入上面的配对码即可控制这台电脑。');
    console.log('========================================');
    console.log('');
}

process.on('SIGINT', () => {
    console.log('\n正在退出...');
    shouldReconnect = false;
    if (ps) { try { ps.kill(); } catch (e) { /* 忽略 */ } }
    if (ws) { try { ws.close(); } catch (e) { /* 忽略 */ } }
    process.exit(0);
});

console.log('正在启动电脑被控端...');
startScreenIo();
connect();
