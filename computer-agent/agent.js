/**
 * 电脑被控端 —— 让平板/手机通过浏览器远程控制这台电脑
 *
 * 工作方式：
 *   1. 启动 screen-io.ps1 子进程负责截屏和键鼠注入
 *   2. 连接中继服务器并注册为被控端（role=device）
 *   3. 把屏幕帧推给中继，把控制端的按键鼠标指令转发给子进程
 */

const { spawn, spawnSync } = require('child_process');
const path = require('path');
const fs = require('fs');
const os = require('os');
const crypto = require('crypto');
const net = require('net');
const WebSocket = require('ws');
const { createH264FlvParser } = require('./h264');

const CONFIG_FILE = path.join(__dirname, 'config.json');
const DEVICE_FILE = path.join(__dirname, 'device.json');

// 控制台输出同时写入文件，方便排查问题时查看（超过 2MB 时自动清空）
// 日志改为异步批量写盘：高频输入事件（按键/点击/移动）不会因同步写文件阻塞输入转发
const LOG_FILE = path.join(__dirname, 'agent.log');
const consoleLog = console.log.bind(console);
let logBuf = '';
let logFlushTimer = null;
function flushLogFile() {
    logFlushTimer = null;
    if (!logBuf) return;
    const chunk = logBuf;
    logBuf = '';
    try {
        if (fs.existsSync(LOG_FILE) && fs.statSync(LOG_FILE).size > 2 * 1024 * 1024) {
            fs.writeFileSync(LOG_FILE, '');
        }
        fs.appendFile(LOG_FILE, chunk, () => {});
    } catch (e) {
        // 写日志失败不影响主流程
    }
}
console.log = (...args) => {
    consoleLog(...args);
    logBuf += `[${new Date().toLocaleString()}] ${args.join(' ')}\n`;
    if (!logFlushTimer) logFlushTimer = setTimeout(flushLogFile, 80);
};

const defaults = {
    server: '',
    code: '',
    maxWidth: 1280,
    quality: 50,
    fps: 15,
    // 视频编码：h264（ffmpeg 抓屏编码，省带宽）或 jpeg（旧版 PowerShell 截屏）
    encoder: 'h264',
    // H.264 码率上限（kbps），会按画质档位按比例缩放。
    // 服务器是 200Mbps 峰值带宽，链路富余，可调到 6000~10000 获得清晰画面
    bitrate: 6000,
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
// 服务端下发的会话恢复凭证，重连时用于安全替换半死连接
let resumeToken = '';

let ws = null;
let confirmed = false;
let shouldReconnect = true;
let reconnectTimer = null;
let ps = null;

// ============ H.264 视频编码状态 ============
let useH264 = false;
let ffmpegPath = '';
let h264Encoder = 'libx264';        // h264_nvenc 或 libx264
let videoProc = null;
let videoParams = null;             // { width, height, fps, kbps }
let videoUpdateTimer = null;
let videoSentBytes = 0;
let videoSentFrames = 0;
let videoLastStat = 0;
let screenInfo = null;              // { width, height } 来自 screen-io.ps1 启动日志
// 实时优先：发送缓冲积压时丢弃到下一个关键帧，不做逐帧等待确认
let videoDropping = false;
let videoUseDdagrab = true; // Windows 优先用 DXGI Desktop Duplication 抓屏（4K 也能跑满 30fps）
let videoGotFrame = false;  // 当前编码进程是否已产出过帧（用于判断 ddagrab 是否可用）
let videoAckFrames = 0;     // 控制端最近上报的已显示帧数（仅用于诊断统计）
let videoAckCount = 0;      // 统计周期内收到的确认条数
let videoDroppedFrames = 0; // 统计周期内因拥塞丢弃的帧数
// 链路自适应：持续积压时自动降低编码码率，避免码率远超实际带宽时只剩关键帧幻灯片
let videoBitrateScale = 1;  // 1 = 完全按用户设置的码率；拥塞时最低降到 VIDEO_SCALE_MIN
const VIDEO_SCALE_MIN = 0.06;
let videoCongestedSince = 0;
let videoCleanSince = 0;
let videoLastAdaptAt = 0;

// ============ 截屏 / 输入子进程 ============

function startScreenIo() {
    const script = path.join(__dirname, 'screen-io.ps1');
    const ioArgs = [
        '-NoProfile',
        '-ExecutionPolicy', 'Bypass',
        '-File', script,
        '-MaxWidth', String(config.maxWidth),
        '-Quality', String(config.quality),
        '-Fps', String(config.fps)
    ];
    // H.264 模式下截屏交给 ffmpeg，这个进程只负责键鼠注入
    if (useH264) ioArgs.push('-NoCapture');
    ps = spawn('powershell.exe', ioArgs, { windowsHide: true });

    // 截屏进程重启后，之前设置的“保持唤醒”会随旧线程失效，需要重新下发；
    // 只要被控端在运行就保持唤醒，避免控制端短暂重连期间电脑睡过去导致设备掉线。
    sendToScreen({ c: 'awake', on: true });

    // 输入进程重启后，之前按住没抬起的键（游戏 WASD 等）要补发抬起，避免卡键
    if (heldKeys.size) {
        heldKeys.forEach((vk) => sendToScreen({ c: 'key', vk, a: 'up' }));
        heldKeys.clear();
    }

    ps.stdin.on('error', (err) => {
        // 截屏进程异常退出时管道可能已断，忽略写入错误，等 exit 事件自动重启
        console.log('[截屏] 输入管道异常:', err.message);
    });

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
        // 解析物理分辨率，H.264 编码按同样宽高比输出
        const pm = text.match(/physical\s+(\d+)x(\d+)\s+->\s+frame\s+(\d+)x(\d+)/);
        if (pm) {
            screenInfo = { width: parseInt(pm[1], 10), height: parseInt(pm[2], 10) };
            if (useH264 && confirmed) scheduleVideoUpdate(100);
        }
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
    // 已经连着或正在连时不要再建新连接，否则会互相顶替、反复断线
    if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) return;

    // 服务器用的是自签名证书，这里不做证书链校验（与手机被控端等同级别信任）
    const socket = new WebSocket(config.server, {
        rejectUnauthorized: false,
        handshakeTimeout: 10000
    });
    ws = socket;

    socket.on('open', () => {
        if (ws !== socket) {
            // 已被新连接替换，旧连接直接丢弃
            try { socket.terminate(); } catch (e) { /* 忽略 */ }
            return;
        }
        console.log('[服务器] 已连接，正在注册...');
        const register = {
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
        };
        if (resumeToken) register.resumeToken = resumeToken;
        socket.send(JSON.stringify(register));
    });

    socket.on('message', (data, isBinary) => {
        if (ws !== socket || isBinary) return;
        let msg;
        try {
            msg = JSON.parse(data.toString());
        } catch (e) {
            return;
        }
        handleServerMessage(msg);
    });

    socket.on('close', (code) => {
        // 旧连接的迟到回调不能清掉新连接的状态，也不能再触发一次重连
        if (ws !== socket) return;
        ws = null;
        const wasConfirmed = confirmed;
        confirmed = false;
        linkPending = false;
        stopVideo();
        // 网络中断时也要松开按键和鼠标，否则远端的 Ctrl/左键可能一直卡住
        if (wasConfirmed) releaseAllInputs();
        if (wasConfirmed) {
            console.log(`[服务器] 连接已断开（码 ${code}），3 秒后重连...`);
        }
        scheduleReconnect();
    });

    socket.on('error', (err) => {
        if (ws !== socket) return;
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
            if (msg.resumeToken) resumeToken = String(msg.resumeToken);
            const assigned = String(msg.code || '');
            if (assigned && assigned !== pairingCode) {
                pairingCode = assigned;
                console.log(`[服务器] 配对码已被占用，服务器重新分配：${pairingCode}`);
            }
            printPairingBanner();
            // 被控端在线期间一直保持唤醒，控制端短暂掉线也不会让电脑睡过去
            sendToScreen({ c: 'awake', on: true });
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
            // 永久链接申请：先释放按住中的输入，再冻结操作，避免左键/Ctrl 卡住
            releaseAllInputs();
            // 弹窗让机主确认，期间不接受任何操作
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
            // 等控制端紧接着下发的画质设置到达后再启动编码（150ms 去抖）
            if (useH264) scheduleVideoUpdate(150);
            break;
        case 'queued':
            console.log(`[状态] 服务器繁忙，当前排队第 ${msg.position} 位`);
            break;
        case 'video_ack':
            if (useH264) onVideoAck(msg);
            break;
        case 'controller_disconnected':
            confirmed = false;
            releaseAllInputs();
            stopVideo();
            console.log('[状态] 控制端已断开，等待新的连接...');
            // 不要在这里关掉保持唤醒：控制端可能只是短暂重连，
            // 电脑一旦进入睡眠，被控端连接就会彻底掉线。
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

// 当前处于按下状态的虚拟键（用于断线/松开时补发 key up，防止卡键）
const heldKeys = new Set();

/** 释放所有可能处于按下状态的鼠标键和按键 */
function releaseAllInputs() {
    ['l', 'r', 'm'].forEach((b) => sendToScreen({ c: 'up', b }));
    const modifiers = [0x11, 0x10, 0x12, 0x5B, 0x5C];
    modifiers.forEach((vk) => {
        sendToScreen({ c: 'key', vk, a: 'up' });
    });
    // 游戏模式下按住的 WASD 等其他键也要抬起，否则断开后人物会一直走
    heldKeys.forEach((vk) => {
        if (!modifiers.includes(vk)) sendToScreen({ c: 'key', vk, a: 'up' });
    });
    heldKeys.clear();
}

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
    if (msg.type === 'mouse_move' || msg.type === 'mouse_move_rel' || msg.type === 'swipe_move') {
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
        case 'mouse_move_rel': {
            // 游戏模式：相对位移（顺时针/逆时针转视角、拖动等），用 SendInput 相对移动注入
            const dx = typeof msg.dx === 'number' ? Math.round(msg.dx) : 0;
            const dy = typeof msg.dy === 'number' ? Math.round(msg.dy) : 0;
            if (dx !== 0 || dy !== 0) sendToScreen({ c: 'rmv', dx, dy });
            break;
        }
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
            if (vk) {
                const up = msg.action === 'up';
                if (up) heldKeys.delete(vk); else heldKeys.add(vk);
                sendToScreen({ c: 'key', vk, a: up ? 'up' : 'down' });
            }
            break;
        }
        case 'type':
            if (msg.text) sendToScreen({ c: 'text', t: String(msg.text) });
            break;
        case 'settings':
            // 控制端下发的画质设置（分辨率/质量/帧率/码率上限）
            console.log(`[画质] 控制端设置为 ${msg.maxWidth}px q=${msg.quality} fps=${msg.fps} bitrate=${msg.bitrate || config.bitrate}kbps`);
            const prevWidth = config.maxWidth;
            const prevQuality = config.quality;
            const prevBitrate = config.bitrate;
            if (typeof msg.maxWidth === 'number' && msg.maxWidth > 0) config.maxWidth = msg.maxWidth;
            if (typeof msg.quality === 'number' && msg.quality > 0) config.quality = msg.quality;
            if (typeof msg.fps === 'number' && msg.fps > 0) config.fps = msg.fps;
            if (typeof msg.bitrate === 'number' && msg.bitrate > 0) config.bitrate = msg.bitrate;
            // 用户主动改了分辨率/画质/码率时，重新以用户设置为上限开始自适应
            if (config.maxWidth !== prevWidth || config.quality !== prevQuality || config.bitrate !== prevBitrate) {
                videoBitrateScale = 1;
                videoCongestedSince = 0;
                videoCleanSince = 0;
            }
            if (useH264) {
                // H.264 模式：分辨率/帧率直接生效，quality 映射为码率；不需要 JPEG 的自动降档
                // cfg 仍要发给 screen-io，让键鼠坐标按新画面尺寸换算
                sendToScreen({ c: 'cfg', maxWidth: config.maxWidth, quality: config.quality, fps: config.fps });
                if (confirmed) scheduleVideoUpdate(300);
            } else {
                curWidth = config.maxWidth;
                curQuality = config.quality;
                goodStreak = 0;
                dropStreak = 0;
                sendToScreen({ c: 'cfg', maxWidth: config.maxWidth, quality: config.quality, fps: config.fps });
            }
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

// ============ H.264 视频编码（ffmpeg） ============

function resolveFfmpeg() {
    const candidates = [
        config.ffmpeg,
        process.env.FFMPEG_PATH,
        path.join(process.env.LOCALAPPDATA || '', 'Microsoft', 'WinGet', 'Links', 'ffmpeg.exe'),
        'C:\\ffmpeg\\bin\\ffmpeg.exe',
        'ffmpeg'
    ].filter(Boolean);
    for (const c of candidates) {
        if (c === 'ffmpeg' || fs.existsSync(c)) {
            try {
                const r = spawnSync(c, ['-hide_banner', '-version'], { timeout: 5000, windowsHide: true });
                if (r.status === 0) return c;
            } catch (e) { /* 尝试下一个 */ }
        }
    }
    return '';
}

function detectH264Encoder(ffmpeg) {
    try {
        const r = spawnSync(ffmpeg, [
            '-hide_banner', '-loglevel', 'error',
            '-f', 'lavfi', '-i', 'color=black:s=320x240:r=1', '-frames:v', '1',
            '-c:v', 'h264_nvenc', '-f', 'null', '-'
        ], { timeout: 5000, windowsHide: true });
        if (r.status === 0) return 'h264_nvenc';
    } catch (e) { /* 忽略 */ }
    return 'libx264';
}

/** 根据控制端设置和物理分辨率算出 H.264 编码参数 */
function calcVideoParams() {
    const sw = (screenInfo && screenInfo.width) || 1920;
    const sh = (screenInfo && screenInfo.height) || 1080;
    let w = Math.min(Math.max(256, Math.round(config.maxWidth || 1280)), sw);
    w -= w % 2;
    let h = Math.round(sh * w / sw);
    h -= h % 2;
    const fps = Math.max(1, Math.min(60, Math.round(config.fps || 15)));
    const q = Math.max(40, Math.min(82, config.quality || 55));
    // 画质档位映射到码率比例：q40 -> 50%，q82 -> 92% 的码率上限
    const factor = 0.5 + (q - 40) / 100;
    const kbps = Math.max(150, Math.round((config.bitrate || 6000) * factor * videoBitrateScale));
    return { width: w, height: h, fps, kbps };
}

function buildVideoArgs(p) {
    // 短 GOP（约 1.5 秒）：拥塞丢帧后最多等一个 GOP 就能从关键帧恢复
    const gop = Math.max(Math.round(p.fps * 1.5), 3);
    const useDda = process.platform === 'win32' && videoUseDdagrab;
    const args = ['-hide_banner', '-loglevel', 'error', '-nostdin'];
    if (useDda) {
        // DXGI Desktop Duplication（GPU 抓屏）：4K 桌面也能跑满 30fps，延迟比 GDI 低；
        // gdigrab 抓 4K 只有约 13fps，高帧率设置会被它卡住
        args.push('-f', 'lavfi', '-i', `ddagrab=0:framerate=${p.fps}`);
        args.push('-vf', `hwdownload,format=bgra,scale=${p.width}:${p.height}:flags=fast_bilinear,format=yuv420p`);
    } else {
        args.push('-f', 'gdigrab', '-framerate', String(p.fps), '-i', 'desktop');
        args.push('-vf', `scale=${p.width}:${p.height}:flags=fast_bilinear`);
    }
    args.push('-c:v', h264Encoder);
    if (h264Encoder === 'h264_nvenc') {
        args.push(
            '-preset', 'p1', '-tune', 'll', '-profile:v', 'high',
            '-rc', 'cbr', '-b:v', p.kbps + 'k', '-maxrate', p.kbps + 'k', '-minrate', p.kbps + 'k',
            '-bufsize', p.kbps + 'k', '-bf', '0', '-forced-idr', '1'
        );
    } else {
        args.push(
            '-preset', 'ultrafast', '-tune', 'zerolatency', '-profile:v', 'high',
            '-b:v', p.kbps + 'k', '-maxrate', p.kbps + 'k', '-bufsize', p.kbps + 'k',
            '-keyint_min', String(gop), '-sc_threshold', '0',
            '-x264-params', 'repeat-headers=1'
        );
    }
    args.push(
        '-g', String(gop), '-pix_fmt', 'yuv420p',
        // FLV 封装每个 tag 就是一帧，编码完立刻输出，比按起始码切帧少一帧延迟
        '-flvflags', 'no_duration_filesize', '-flush_packets', '1',
        '-f', 'flv', 'pipe:1'
    );
    return args;
}

// 实时优先：不等待控制端逐帧确认（每帧多等一个 RTT 只会把延迟拉高）。
// 发送缓冲超过阈值说明链路已经在排队：丢弃后续帧直到下一个关键帧再恢复，
// 宁可等下一个关键帧，也不让旧画面堆在缓冲区里导致延迟越来越高。
// 阈值按当前码率动态取（约 0.5 秒数据量），高码率/高帧率时不会被关键帧突发误触发
function videoBufferLimits() {
    const kbps = (videoParams && videoParams.kbps) || 6000;
    const bytesPerSec = kbps * 1000 / 8;
    return {
        max: Math.max(96 * 1024, Math.round(bytesPerSec * 0.5)),
        recover: Math.max(32 * 1024, Math.round(bytesPerSec * 0.15))
    };
}

function sendVideoAU(au, isKey) {
    if (!confirmed || !ws || ws.readyState !== WebSocket.OPEN) return;
    const backlog = ws.bufferedAmount;
    const limits = videoBufferLimits();
    if (backlog > limits.max) videoDropping = true;

    if (videoDropping) {
        // 缓冲还没降下来，或者不是关键帧，就继续丢，保证发出去的是最新画面
        if (!isKey || backlog > limits.recover) {
            videoDroppedFrames++;
            return;
        }
        videoDropping = false;
    }

    ws.send(au);
    videoSentBytes += au.length;
    videoSentFrames++;
    const now = Date.now();
    if (now - videoLastStat >= 10000) {
        const secs = (now - videoLastStat) / 1000;
        const mbps = (videoSentBytes * 8 / 1e6 / secs).toFixed(2);
        console.log(`[视频] 实际发送 ${mbps} Mbps（${videoSentFrames} 帧，丢 ${videoDroppedFrames} 帧，控制端显示 ${videoAckCount} 帧），缓冲 ${Math.round(ws.bufferedAmount / 1024)}KB`);
        videoLastStat = now;
        videoSentBytes = 0;
        videoSentFrames = 0;
        videoDroppedFrames = 0;
        videoAckCount = 0;
    }
}

function onVideoAck(msg) {
    // 仅做诊断统计，不阻塞发送（实时优先）
    const frames = Number(msg.frames);
    if (!Number.isFinite(frames) || frames < 0) return;
    if (frames > videoAckFrames) videoAckFrames = frames;
    videoAckCount++;
}

function sendVideoConfig(p) {
    if (!confirmed || !ws || ws.readyState !== WebSocket.OPEN) return;
    ws.send(JSON.stringify({
        type: 'video_config',
        codec: 'h264',
        width: p.width,
        height: p.height,
        fps: p.fps,
        kbps: p.kbps
    }));
}

function stopVideo() {
    if (videoUpdateTimer) {
        clearTimeout(videoUpdateTimer);
        videoUpdateTimer = null;
    }
    if (videoProc) {
        const proc = videoProc;
        videoProc = null;
        videoParams = null;
        try { proc.kill(); } catch (e) { /* 忽略 */ }
    }
    videoDropping = false;
}

function startVideo(p) {
    if (videoProc) return;
    const startedAt = Date.now();
    const useDda = process.platform === 'win32' && videoUseDdagrab;
    try {
        const proc = spawn(ffmpegPath, buildVideoArgs(p), { windowsHide: true });
        videoProc = proc;
        videoParams = p;
        videoSentBytes = 0;
        videoSentFrames = 0;
        videoDroppedFrames = 0;
        videoLastStat = Date.now();
        videoDropping = false;
        videoGotFrame = false;
        videoAckFrames = 0;
        videoAckCount = 0;
        videoCongestedSince = 0;
        videoCleanSince = 0;
        const parser = createH264FlvParser((au, info) => { videoGotFrame = true; sendVideoAU(au, info.isKey); });
        proc.stdout.on('data', (chunk) => {
            if (videoProc !== proc) return; // 忽略被替换/停掉的旧编码进程的残留数据
            parser.push(chunk);
        });
        proc.stderr.on('data', (chunk) => {
            if (videoProc !== proc) return;
            const t = chunk.toString().trim();
            if (t) console.log('[视频]', t);
        });
        proc.on('error', (err) => {
            if (videoProc !== proc) return;
            console.log('[视频] 启动 ffmpeg 失败:', err.message);
            videoProc = null;
            videoParams = null;
        });
        proc.on('exit', (code) => {
            if (videoProc !== proc) return;
            videoProc = null;
            videoParams = null;
            console.log(`[视频] ffmpeg 退出（码 ${code}）`);
            if (useH264 && confirmed) {
                if (useDda && !videoGotFrame) {
                    // ddagrab 不可用（老系统/显卡驱动不支持 DXGI 抓屏）时回退到 gdigrab
                    videoUseDdagrab = false;
                    console.log('[视频] ddagrab 抓屏不可用，回退 gdigrab');
                } else if (h264Encoder === 'h264_nvenc' && Date.now() - startedAt < 3000) {
                    // NVENC 一启动就失败时回退到软件编码
                    h264Encoder = 'libx264';
                    console.log('[视频] NVENC 启动失败，切换为 libx264');
                }
                setTimeout(() => { if (useH264 && confirmed) scheduleVideoUpdate(200); }, 1500);
            }
        });
        console.log(`[视频] H.264 编码启动：${p.width}x${p.height} fps=${p.fps} ${p.kbps}kbps（${h264Encoder}，${useDda ? 'ddagrab' : 'gdigrab'}）`);
        sendVideoConfig(p);
        if (useDda) {
            // ddagrab 卡住不出帧的兜底：4 秒没出帧就杀掉重试（退出回调会切回 gdigrab）
            setTimeout(() => {
                if (videoProc === proc && !videoGotFrame) {
                    console.log('[视频] ddagrab 4 秒未出帧，切换 gdigrab 重试');
                    try { proc.kill(); } catch (e) { /* 忽略 */ }
                }
            }, 4000);
        }
    } catch (e) {
        console.log('[视频] 启动异常:', e.message);
    }
}

function applyVideo() {
    if (!useH264 || !confirmed) return;
    const p = calcVideoParams();
    if (videoProc && videoParams &&
        videoParams.width === p.width && videoParams.height === p.height &&
        videoParams.fps === p.fps && videoParams.kbps === p.kbps) {
        return;
    }
    if (videoProc) stopVideo();
    startVideo(p);
}

function scheduleVideoUpdate(delay = 250) {
    if (!useH264 || !confirmed) return;
    // 反复收到设置时以后一次为准（拖动帧率滑块不会反复重启 ffmpeg）
    if (videoUpdateTimer) clearTimeout(videoUpdateTimer);
    videoUpdateTimer = setTimeout(() => {
        videoUpdateTimer = null;
        applyVideo();
    }, delay);
}

// 链路自适应：发送缓冲持续积压（丢帧状态）说明实际带宽养不起当前码率，
// 逐步降低编码码率让画面保持连续；链路持续干净 15 秒以上再慢慢升回用户设定
setInterval(() => {
    if (!useH264 || !confirmed || !videoProc || !videoParams) return;
    if (!ws || ws.readyState !== WebSocket.OPEN) return;
    const now = Date.now();
    const limits = videoBufferLimits();
    const backlog = ws.bufferedAmount;
    if (videoDropping && backlog > limits.recover) {
        videoCleanSince = 0;
        if (!videoCongestedSince) videoCongestedSince = now;
        if (now - videoCongestedSince >= 2000 && now - videoLastAdaptAt >= 5000
            && videoBitrateScale > VIDEO_SCALE_MIN + 0.001) {
            videoBitrateScale = Math.max(VIDEO_SCALE_MIN, videoBitrateScale * 0.45);
            videoLastAdaptAt = now;
            videoCongestedSince = now;
            console.log(`[画质] 链路拥塞（缓冲 ${Math.round(backlog / 1024)}KB），自动降低码率（当前为用户设定的 ${Math.round(videoBitrateScale * 100)}%）`);
            scheduleVideoUpdate(30);
        }
    } else if (!videoDropping && backlog <= limits.recover) {
        videoCongestedSince = 0;
        if (!videoCleanSince) videoCleanSince = now;
        if (videoBitrateScale < 1 && now - videoLastAdaptAt >= 25000 && now - videoCleanSince >= 15000) {
            videoBitrateScale = Math.min(1, videoBitrateScale * 1.3);
            videoLastAdaptAt = now;
            videoCleanSince = now;
            console.log(`[画质] 链路恢复，自动提高码率（当前为用户设定的 ${Math.round(videoBitrateScale * 100)}%）`);
            scheduleVideoUpdate(30);
        }
    }
}, 500);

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
    if (useH264) return; // H.264 模式由编码器码率控制，不再做 JPEG 的降档自适应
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

// 长连接进程不能因为一次小异常就整个退出，否则控制端会看到设备掉线
process.on('uncaughtException', (err) => {
    console.error('[异常] 未捕获错误:', err && err.stack ? err.stack : err);
});

process.on('SIGINT', () => {
    console.log('\n正在退出...');
    shouldReconnect = false;
    stopVideo();
    if (ps) { try { ps.kill(); } catch (e) { /* 忽略 */ } }
    if (ws) { try { ws.close(); } catch (e) { /* 忽略 */ } }
    process.exit(0);
});

// 单实例锁：管理面板重复点击或被控端残留时，避免同时跑多个被控端抢占同一设备会话
const instanceLock = net.createServer();
instanceLock.once('error', (err) => {
    if (err && err.code === 'EADDRINUSE') {
        console.log('[启动] 检测到已有被控端在运行，本次启动自动退出');
        process.exit(0);
    }
});
instanceLock.listen(47321, '127.0.0.1');

console.log('正在启动电脑被控端...');
ffmpegPath = resolveFfmpeg();
if ((config.encoder || 'h264') !== 'jpeg' && ffmpegPath) {
    useH264 = true;
    h264Encoder = detectH264Encoder(ffmpegPath);
    console.log(`[视频] 使用 H.264 编码（${h264Encoder}），ffmpeg: ${ffmpegPath}`);
} else {
    console.log('[视频] 使用旧版 JPEG 截屏编码');
}
startScreenIo();
connect();
