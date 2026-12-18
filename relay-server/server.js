const express = require('express');
const { WebSocketServer, WebSocket } = require('ws');
const http = require('http');
const https = require('https');
const path = require('path');
const fs = require('fs');
const crypto = require('crypto');

const app = express();

const PORT = process.env.PORT || 3000;

// 读取服务器配置（部署页面可修改排队上限等）
const CONFIG_FILE = path.join(__dirname, 'server-config.json');
let serverConfig = {};
try {
    if (fs.existsSync(CONFIG_FILE)) {
        serverConfig = JSON.parse(fs.readFileSync(CONFIG_FILE, 'utf8'));
    }
} catch (e) {
    console.error('读取 server-config.json 失败:', e.message);
}

// 同时活跃的屏幕传输会话上限，超出进入排队
const MAX_CONCURRENT = parseInt(serverConfig.maxConcurrent || process.env.MAX_CONCURRENT || '100', 10);

// 读取 TLS 证书（存在则启用 HTTPS/WSS 加密）
const certDir = path.join(__dirname, 'certs');
const certPath = path.join(certDir, 'server.crt');
const keyPath = path.join(certDir, 'server.key');
let server;
let protocolLabel = 'ws';
if (fs.existsSync(certPath) && fs.existsSync(keyPath)) {
    server = https.createServer({
        cert: fs.readFileSync(certPath),
        key: fs.readFileSync(keyPath)
    }, app);
    protocolLabel = 'wss';
} else {
    server = http.createServer(app);
}
// 单帧 JPEG 不会超过这个量级，限制异常大包耗尽内存
const wss = new WebSocketServer({ server, maxPayload: 16 * 1024 * 1024 });

// 静态托管 Web 控制端
const webControllerDir = fs.existsSync(path.join(__dirname, 'web-controller'))
    ? path.join(__dirname, 'web-controller')
    : path.join(__dirname, '..', 'web-controller');
app.use(express.static(webControllerDir));
app.use(express.json());

app.get('/health', (req, res) => {
    res.json({
        status: 'ok',
        sessions: sessions.size,
        active: activeSessions,
        maxConcurrent: MAX_CONCURRENT,
        waiting: waitingQueue.length
    });
});

// ============================================================
// 会话管理 + 排队
// ============================================================
const sessions = new Map(); // code -> { device, controller, deviceInfo, confirmed, active, queued, linkPending }
const wsToCode = new Map();  // ws -> code
let activeSessions = 0;
const waitingQueue = [];     // 排队中的 code 列表

// ============================================================
// 永久链接：设备与控制端一次性确认后长期绑定，之后免配对码直连
// ============================================================
const BINDINGS_FILE = path.join(__dirname, 'bindings.json');
const LINK_PENDING_TIMEOUT = 60000; // 申请期间双方冻结，60 秒没人处理自动失效
const pendingLinks = new Map();     // deviceId -> { ws, binding }

// 绑定记录：{ token, deviceId, controllerId, deviceName, controllerName, autoAccept, createdAt }
let bindings = [];

function loadBindings() {
    try {
        if (fs.existsSync(BINDINGS_FILE)) {
            const data = JSON.parse(fs.readFileSync(BINDINGS_FILE, 'utf8'));
            if (Array.isArray(data)) bindings = data.filter(b => b && b.token && b.deviceId);
        }
    } catch (e) {
        console.error('读取 bindings.json 失败:', e.message);
    }
}

function saveBindings() {
    try {
        fs.writeFileSync(BINDINGS_FILE, JSON.stringify(bindings, null, 2));
    } catch (e) {
        console.error('写入 bindings.json 失败:', e.message);
    }
}

loadBindings();

function randomToken() {
    return crypto.randomBytes(24).toString('hex');
}

function createSession(code) {
    return {
        code, device: null, controller: null,
        deviceInfo: null, deviceId: '', controllerId: '', controllerName: '',
        confirmed: false, active: false, queued: false,
        linkPending: false, linkTimer: null,
        // 只有真正配对过的控制端才算已授权；掉线后凭 resumeToken 恢复
        controllerApproved: false,
        deviceResumeToken: randomToken(),
        controllerResumeToken: randomToken()
    };
}

function sendJson(ws, obj) {
    if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify(obj));
    }
}

function findOnlineSessionByDeviceId(deviceId) {
    if (!deviceId) return null;
    for (const s of sessions.values()) {
        if (s.deviceId === deviceId && s.device && s.device.readyState === WebSocket.OPEN) {
            return s;
        }
    }
    return null;
}

/** 设备端改「信任设备免确认」时，同步到它所有的绑定 */
function syncAutoAccept(deviceId, autoAccept) {
    if (!deviceId) return;
    let changed = false;
    bindings.forEach(b => {
        if (b.deviceId === deviceId && b.autoAccept !== autoAccept) {
            b.autoAccept = autoAccept;
            changed = true;
        }
    });
    if (changed) saveBindings();
}

function syncDeviceName(deviceId, deviceName) {
    if (!deviceId || !deviceName) return;
    let changed = false;
    bindings.forEach(b => {
        if (b.deviceId === deviceId && b.deviceName !== deviceName) {
            b.deviceName = deviceName;
            changed = true;
        }
    });
    if (changed) saveBindings();
}

/** 把控制端挂到设备会话上；永久链接 token 或会话恢复凭证决定能否免确认 */
function attachLinkController(session, controllerWs, binding, resumeToken = '') {
    if (!controllerWs || controllerWs.readyState !== WebSocket.OPEN) return false;
    if (!session.device || session.device.readyState !== WebSocket.OPEN) return false;

    // 一机一控（同一永久链接的控制端重连时替换旧连接）
    if (session.controller && session.controller !== controllerWs) {
        const sameLinkedClient = session.controller.readyState === WebSocket.OPEN
            && session.controllerId && session.controllerId === binding.controllerId;
        if (session.controller.readyState === WebSocket.OPEN && !sameLinkedClient) {
            sendJson(controllerWs, { type: 'busy' });
            try { controllerWs.close(4002, 'busy'); } catch (e) { /* 忽略 */ }
            console.log(`[${session.code}] 永久链接被阻拦：设备已被其他控制端占用`);
            return false;
        }
        try { session.controller.close(4001, 'replaced'); } catch (e) { /* 忽略 */ }
        session.controller = null;
        session.confirmed = false;
        session.controllerApproved = false;
        releaseSessionSlot(session);
        if (sameLinkedClient) console.log(`[${session.code}] 同一控制端重连，已替换旧连接`);
    }

    session.controller = controllerWs;
    session.controllerId = binding.controllerId;
    session.controllerName = binding.controllerName || '';
    session.confirmed = false;
    // 即使绑定设置了每次确认，本次会话内的合法重连也不用反复确认
    const canResume = !!resumeToken && resumeToken === session.controllerResumeToken;
    session.controllerApproved = canResume;
    wsToCode.set(controllerWs, session.code);

    if (binding.autoAccept !== false || canResume) {
        pairSession(session);
    } else {
        sendJson(controllerWs, { type: 'waiting_confirmation' });
        sendJson(session.device, { type: 'controller_request' });
    }
    return true;
}

/** 真正建立连接（含排队处理） */
function pairSession(session) {
    if (!session.device || session.device.readyState !== WebSocket.OPEN
        || !session.controller || session.controller.readyState !== WebSocket.OPEN) {
        return;
    }
    // 重复 confirm_connection 不能重复占用并发名额
    if (session.active) return;

    // 到这里说明设备已确认，或控制端带了合法永久链接/恢复凭证
    session.controllerApproved = true;

    if (activeSessions >= MAX_CONCURRENT) {
        session.confirmed = false;
        if (!session.queued) {
            session.queued = true;
            waitingQueue.push(session.code);
        }
        const position = waitingQueue.indexOf(session.code) + 1;
        sendJson(session.controller, { type: 'queued', position });
        sendJson(session.device, { type: 'queued', position });
        console.log(`[${session.code}] 会话已排队（第 ${position} 位）`);
        return;
    }

    session.confirmed = true;
    session.active = true;
    activeSessions++;
    sendJson(session.controller, {
        type: 'paired',
        deviceInfo: session.deviceInfo || {},
        linked: !!session.controllerId,
        resumeToken: session.controllerResumeToken
    });
    sendJson(session.device, { type: 'paired', controllerName: session.controllerName || '' });
    console.log(`[${session.code}] 已连接（活跃 ${activeSessions}/${MAX_CONCURRENT}）`);
}

/** 控制端发起永久链接申请：双方冻结，等设备确认 */
function handleLinkRequest(ws, session, msg) {
    if (ws !== session.controller || !session.confirmed) return;
    if (!session.device || session.device.readyState !== WebSocket.OPEN) {
        sendJson(ws, { type: 'link_failed', message: '设备已离线，无法申请永久链接' });
        return;
    }
    if (!session.controllerId) {
        sendJson(ws, { type: 'link_failed', message: '控制端缺少设备标识，请更新 App' });
        return;
    }
    if (session.linkPending) return;

    session.linkPending = true;
    session.controllerName = String(msg.controllerName || session.controllerName || '').trim();
    sendJson(session.device, {
        type: 'link_request',
        controllerId: session.controllerId,
        controllerName: session.controllerName || '控制端'
    });
    sendJson(session.controller, { type: 'link_waiting' });

    clearTimeout(session.linkTimer);
    session.linkTimer = setTimeout(() => {
        if (!session.linkPending) return;
        session.linkPending = false;
        sendJson(session.device, { type: 'link_timeout' });
        sendJson(session.controller, { type: 'link_timeout' });
        console.log(`[${session.code}] 永久链接申请超时，已自动失效`);
    }, LINK_PENDING_TIMEOUT);

    console.log(`[${session.code}] 控制端申请永久链接，等待设备确认`);
}

/** 设备确认/拒绝永久链接申请 */
function handleLinkAnswer(ws, session, msg) {
    if (ws !== session.device || !session.linkPending) return;
    session.linkPending = false;
    clearTimeout(session.linkTimer);

    if (!msg.accept) {
        sendJson(session.controller, { type: 'link_rejected', message: '对方拒绝建立永久链接' });
        console.log(`[${session.code}] 设备拒绝永久链接`);
        return;
    }

    if (!session.deviceId || !session.controllerId) {
        sendJson(session.controller, { type: 'link_failed', message: '缺少设备标识，无法建立永久链接' });
        return;
    }

    const autoAccept = msg.autoAccept !== false;
    const token = randomToken();
    const existing = bindings.find(b => b.deviceId === session.deviceId
        && b.controllerId === session.controllerId);
    if (existing) {
        existing.token = token;
        existing.autoAccept = autoAccept;
        existing.controllerName = session.controllerName || existing.controllerName;
        existing.deviceName = (session.deviceInfo && session.deviceInfo.model) || existing.deviceName;
        existing.createdAt = Date.now();
    } else {
        bindings.push({
            token,
            deviceId: session.deviceId,
            controllerId: session.controllerId,
            deviceName: (session.deviceInfo && session.deviceInfo.model) || '',
            controllerName: session.controllerName || '',
            autoAccept,
            createdAt: Date.now()
        });
    }
    saveBindings();

    const deviceName = (session.deviceInfo && session.deviceInfo.model) || '';
    sendJson(session.controller, { type: 'link_created', deviceId: session.deviceId, token, deviceName, autoAccept });
    sendJson(session.device, { type: 'link_created', controllerId: session.controllerId, controllerName: session.controllerName || '' });
    console.log(`[${session.code}] 永久链接已建立（设备 ${session.deviceId} ↔ 控制端 ${session.controllerId}）`);
}

/** 解除永久链接：控制端或设备任意一方都可以发起 */
function handleLinkRevoke(ws, session, msg) {
    const fromController = ws === session.controller;
    const fromDevice = ws === session.device;
    // 未配对成功的控制端不能借 link_revoke 删除别人的绑定
    if ((fromController && !session.confirmed) || (!fromController && !fromDevice)) return;

    const controllerId = fromController
        ? session.controllerId
        : String(msg.controllerId || '').trim();
    if (!session.deviceId || !controllerId) return;

    const before = bindings.length;
    bindings = bindings.filter(b => !(b.deviceId === session.deviceId && b.controllerId === controllerId));
    if (bindings.length !== before) {
        saveBindings();
        console.log(`[${session.code}] 永久链接已解除（控制端 ${controllerId}）`);
    }

    sendJson(session.device, { type: 'link_revoked', controllerId });
    sendJson(session.controller, { type: 'link_revoked', controllerId });
}

function randomCode() {
    return String(Math.floor(100000 + Math.random() * 900000));
}

function generateUniqueCode() {
    let code;
    do {
        code = randomCode();
    } while (sessions.has(code));
    return code;
}

function updateQueuePositions() {
    waitingQueue.forEach((c, i) => {
        const s = sessions.get(c);
        if (!s) return;
        if (s.controller && s.controller.readyState === WebSocket.OPEN) {
            s.controller.send(JSON.stringify({ type: 'queued', position: i + 1 }));
        }
        if (s.device && s.device.readyState === WebSocket.OPEN) {
            s.device.send(JSON.stringify({ type: 'queued', position: i + 1 }));
        }
    });
}

function promoteNext() {
    while (waitingQueue.length > 0 && activeSessions < MAX_CONCURRENT) {
        const code = waitingQueue.shift();
        const s = sessions.get(code);
        if (!s) continue;
        if (!s.device || s.device.readyState !== WebSocket.OPEN
            || !s.controller || s.controller.readyState !== WebSocket.OPEN) {
            continue; // 会话已失效
        }
        s.queued = false;
        s.active = true;
        s.confirmed = true;
        s.controllerApproved = true;
        activeSessions++;
        s.controller.send(JSON.stringify({
            type: 'paired',
            deviceInfo: s.deviceInfo || {},
            linked: !!s.controllerId,
            resumeToken: s.controllerResumeToken
        }));
        s.device.send(JSON.stringify({ type: 'paired', controllerName: s.controllerName || '' }));
        console.log(`[${code}] 排队轮到，已连接（活跃 ${activeSessions}/${MAX_CONCURRENT}）`);
    }
    if (waitingQueue.length > 0) updateQueuePositions();
}

function releaseSessionSlot(session) {
    if (session.active) {
        session.active = false;
        session.confirmed = false;
        activeSessions = Math.max(0, activeSessions - 1);
        promoteNext();
    }
}

function removeWebSocket(ws) {
    // 还在等待设备上线的永久链接，连接断了就丢掉
    for (const [deviceId, pending] of pendingLinks) {
        if (pending.ws === ws) {
            pendingLinks.delete(deviceId);
        }
    }

    const code = wsToCode.get(ws);
    if (code) {
        const session = sessions.get(code);
        if (session) {
            // 只有当前会话成员的断开才取消申请；被替换的旧 socket 不能影响新会话
            if (session.linkPending && (session.device === ws || session.controller === ws)) {
                session.linkPending = false;
                clearTimeout(session.linkTimer);
                const other = session.device === ws ? session.controller : session.device;
                sendJson(other, { type: 'link_timeout' });
            }
            if (session.device === ws) {
                session.device = null;
                session.confirmed = false;
                releaseSessionSlot(session);
                console.log(`[${code}] 设备连接断开`);
                // 设备多半只是网络抖动后 3 秒内重连，先给个缓冲期，
                // 别让控制端看到一闪而过的“被控设备已断开”。
                clearTimeout(session.deviceLostTimer);
                session.deviceLostTimer = setTimeout(() => {
                    session.deviceLostTimer = null;
                    if (session.device) return;
                    if (session.controller && session.controller.readyState === WebSocket.OPEN) {
                        session.controller.send(JSON.stringify({ type: 'disconnected' }));
                    }
                }, 2500);
            }
            if (session.controller === ws) {
                console.log(`[${code}] 控制端连接断开`);
                if (session.device && session.device.readyState === WebSocket.OPEN) {
                    session.device.send(JSON.stringify({ type: 'controller_disconnected' }));
                }
                session.controller = null;
                session.confirmed = false;
                session.controllerApproved = false;
                releaseSessionSlot(session);
            }
            // 清理排队中已失效的会话
            const qIdx = waitingQueue.indexOf(code);
            if (qIdx >= 0 && (!session.device || !session.controller)) {
                waitingQueue.splice(qIdx, 1);
                session.queued = false;
            }
            if (!session.device && !session.controller) {
                sessions.delete(code);
            }
        }
        wsToCode.delete(ws);
    }
    if (waitingQueue.length > 0) updateQueuePositions();
}

/** 判断一段二进制帧是否为包含 IDR 关键帧（NAL type 5）的 H.264 Annex-B 数据 */
function isH264KeyFrame(buf) {
    if (!buf || buf.length < 6 || buf[0] !== 0 || buf[1] !== 0) return false;
    for (let i = 0; i + 4 < buf.length; i++) {
        if (buf[i] === 0 && buf[i + 1] === 0) {
            const sc = buf[i + 2] === 1 ? 3 : (buf[i + 2] === 0 && buf[i + 3] === 1 ? 4 : 0);
            if (!sc) continue;
            if (i + sc < buf.length && (buf[i + sc] & 0x1f) === 5) return true;
            i += sc - 1;
        }
    }
    return false;
}

wss.on('connection', (ws, req) => {
    ws.isAlive = true;

    ws.on('pong', () => { ws.isAlive = true; });

    ws.on('message', (data, isBinary) => {
        if (isBinary) {
            const code = wsToCode.get(ws);
            if (code) {
                const session = sessions.get(code);
                if (session && ws === session.device && session.confirmed && !session.linkPending
                    && session.controller && session.controller.readyState === WebSocket.OPEN) {
                    const controller = session.controller;
                    // 控制端长时间不消费（Wi-Fi 卡死/App 冻结）：断开它释放服务器内存，
                    // 否则 ws 会把这路视频无限堆在服务器内存里把整台机器拖垮
                    if (controller.bufferedAmount > 16 * 1024 * 1024) {
                        console.log(`[${code}] 控制端接收严重滞后，断开连接以释放缓冲`);
                        try { controller.terminate(); } catch (e) { /* 忽略 */ }
                        return;
                    }
                    // 服务器到控制端的出口排队时丢帧到最后的关键帧，避免延迟堆在服务器内存里。
                    // 高水位后要等缓冲排空到低水位才放行关键帧：4K 关键帧本身可达 1MB+，
                    // 队列还堵着就连发关键帧的话会把积压越滚越大
                    if (data.length > 4 && data[0] === 0 && data[1] === 0) {
                        const HIGH = 256 * 1024;
                        const LOW = 64 * 1024;
                        if (controller.bufferedAmount > HIGH) controller.dropVideoUntilKey = true;
                        if (controller.dropVideoUntilKey) {
                            if (controller.bufferedAmount > LOW || !isH264KeyFrame(data)) return;
                            controller.dropVideoUntilKey = false;
                        }
                    }
                    controller.send(data, { binary: true });
                }
            }
            return;
        }

        let msg;
        try {
            msg = JSON.parse(data.toString());
        } catch (e) {
            console.error('JSON 解析错误:', e.message);
            return;
        }

        // 应用层心跳：控制端定期 ping，用来判断连接是否已经被中间设备悄悄断开
        if (msg.type === 'ping') {
            sendJson(ws, { type: 'pong' });
            return;
        }

        if (msg.type === 'register') {
            // 一个 WebSocket 同时只能属于一个会话，避免重复 register 留下悬挂引用
            removeWebSocket(ws);

            if (msg.role === 'device') {
                let code = String(msg.code || '');
                const regDeviceId = String(msg.deviceId || '').trim();
                const resumeToken = String(msg.resumeToken || '').trim();
                const existing = sessions.get(code);
                const canResumeDevice = !!existing && !!resumeToken && !!regDeviceId
                    && resumeToken === existing.deviceResumeToken
                    && regDeviceId === existing.deviceId;

                if (code && existing && existing.device && existing.device !== ws) {
                    // 同一台设备持恢复凭证重连才顶替旧连接，不能只凭可伪造的 deviceId
                    if (existing.device.readyState === WebSocket.OPEN && !canResumeDevice) {
                        code = generateUniqueCode();
                    } else {
                        try { existing.device.close(4001, 'replaced'); } catch (e) { /* 忽略 */ }
                        existing.device = null;
                        existing.confirmed = false;
                        releaseSessionSlot(existing);
                        if (canResumeDevice) console.log(`[设备] ${code} 同一设备重连，已替换旧连接`);
                    }
                } else if (!code) {
                    code = generateUniqueCode();
                }

                if (!sessions.has(code)) sessions.set(code, createSession(code));
                const session = sessions.get(code);
                // 设备在缓冲期内回来了，取消“已断开”通知
                clearTimeout(session.deviceLostTimer);
                session.deviceLostTimer = null;
                const resumedDevice = !!resumeToken && !!regDeviceId
                    && resumeToken === session.deviceResumeToken
                    && regDeviceId === session.deviceId;
                session.code = code;
                session.device = ws;
                session.deviceInfo = msg.deviceInfo || {};
                session.confirmed = false;
                // 控制端身份保留：设备只是网络抖动重连时，靠它判断能不能免确认恢复
                if (!session.controller) {
                    session.controllerId = '';
                    session.controllerName = '';
                }
                wsToCode.set(ws, code);

                // 永久链接需要稳定的设备 ID，旧版本客户端没有就跳过
                const deviceId = String(msg.deviceId || session.deviceId || '').trim();
                if (deviceId) {
                    session.deviceId = deviceId;
                    session.deviceInfo.deviceId = deviceId;
                    if (msg.autoAccept !== undefined) syncAutoAccept(deviceId, msg.autoAccept !== false);
                    syncDeviceName(deviceId, session.deviceInfo.model || '');
                }

                ws.send(JSON.stringify({
                    type: 'registered', role: 'device', code,
                    resumeToken: session.deviceResumeToken
                }));

                // 有控制端拿着永久链接在等这台设备上线，直接接上
                if (session.deviceId && pendingLinks.has(session.deviceId)) {
                    const pending = pendingLinks.get(session.deviceId);
                    pendingLinks.delete(session.deviceId);
                    if (attachLinkController(session, pending.ws, pending.binding, pending.resumeToken)) {
                        console.log(`[设备] 配对码 ${code} 已注册，永久链接控制端已接入`);
                        return;
                    }
                }

                if (session.controller && session.controller.readyState === WebSocket.OPEN) {
                    // 设备与控制端都持有本次会话的恢复凭证，才允许免确认恢复
                    if (resumedDevice && session.controllerApproved) {
                        pairSession(session);
                    } else {
                        sendJson(session.controller, { type: 'waiting_confirmation' });
                        ws.send(JSON.stringify({ type: 'controller_request' }));
                    }
                }

                console.log(`[设备] 配对码 ${code} 已注册: ${JSON.stringify(session.deviceInfo || {})}`);

            } else if (msg.role === 'controller') {
                // ---- 永久链接：带 token 直接找设备，不用输配对码 ----
                const linkToken = String(msg.linkToken || '').trim();
                if (linkToken) {
                    const resumeToken = String(msg.resumeToken || '').trim();
                    const binding = bindings.find(b => b.token === linkToken);
                    const wantDeviceId = String(msg.deviceId || '').trim();
                    if (!binding || (wantDeviceId && binding.deviceId !== wantDeviceId)) {
                        sendJson(ws, {
                            type: 'link_invalid',
                            message: '永久链接已失效，请用配对码重新连接'
                        });
                        try { ws.close(4003, 'link_invalid'); } catch (e) { /* 忽略 */ }
                        console.log('[永久链接] token 校验失败');
                        return;
                    }
                    // 只解除绑定、不建立控制会话；设备离线时也能让旧 token 立即失效
                    if (msg.revoke === true) {
                        bindings = bindings.filter(b => b.token !== linkToken);
                        saveBindings();
                        const online = findOnlineSessionByDeviceId(binding.deviceId);
                        if (online) {
                            sendJson(online.device, { type: 'link_revoked', controllerId: binding.controllerId });
                            if (online.controllerId === binding.controllerId) {
                                sendJson(online.controller, { type: 'link_revoked', controllerId: binding.controllerId });
                            }
                        }
                        sendJson(ws, { type: 'link_revoked', controllerId: binding.controllerId });
                        try { ws.close(1000, 'revoked'); } catch (e) { /* 忽略 */ }
                        console.log(`[永久链接] 控制端 ${binding.controllerId} 已远程解除设备 ${binding.deviceId}`);
                        return;
                    }

                    const target = findOnlineSessionByDeviceId(binding.deviceId);
                    if (!target) {
                        // 设备还没上线，先挂起；同一控制端重连时替换旧等待项
                        const pending = pendingLinks.get(binding.deviceId);
                        if (pending && pending.ws !== ws && pending.ws.readyState === WebSocket.OPEN) {
                            if (pending.binding.controllerId !== binding.controllerId) {
                                sendJson(ws, { type: 'busy' });
                                try { ws.close(4002, 'busy'); } catch (e) { /* 忽略 */ }
                                return;
                            }
                            try { pending.ws.close(4001, 'replaced'); } catch (e) { /* 忽略 */ }
                        }
                        pendingLinks.set(binding.deviceId, { ws, binding, resumeToken });
                        sendJson(ws, { type: 'waiting_for_device', linked: true });
                        console.log(`[永久链接] 设备 ${binding.deviceId} 不在线，等待上线`);
                        return;
                    }
                    attachLinkController(target, ws, binding, resumeToken);
                    console.log(`[永久链接] 控制端通过链接接入设备 ${binding.deviceId}`);
                    return;
                }

                const code = String(msg.code || '');
                if (!sessions.has(code)) sessions.set(code, createSession(code));
                const session = sessions.get(code);
                session.code = code;
                const resumeToken = String(msg.resumeToken || '').trim();
                // 恢复凭证由服务端在 paired 时下发，不能靠客户端自报的 controllerId 伪造
                const canResume = !!resumeToken && resumeToken === session.controllerResumeToken;

                // 一机一控。合法恢复可以替换半死连接，其他人仍然阻拦。
                if (session.controller && session.controller !== ws) {
                    if (session.controller.readyState === WebSocket.OPEN && !canResume) {
                        ws.send(JSON.stringify({ type: 'busy' }));
                        try { ws.close(4002, 'busy'); } catch (e) { /* 忽略 */ }
                        console.log(`[控制器] 被阻拦（${code} 已被占用）`);
                        return;
                    }
                    try { session.controller.close(4001, 'replaced'); } catch (e) { /* 忽略 */ }
                    session.controller = null;
                    session.confirmed = false;
                    session.controllerApproved = false;
                    releaseSessionSlot(session);
                    if (canResume) console.log(`[控制器] ${code} 合法恢复，已替换旧连接`);
                }
                session.controller = ws;
                wsToCode.set(ws, code);
                session.confirmed = false;
                session.controllerApproved = canResume;
                session.controllerId = String(msg.controllerId || '').trim();
                session.controllerName = String(msg.controllerName || '').trim();
                if (!canResume) {
                    // 新控制端接管等待中的会话后，旧控制端的恢复凭证立即失效
                    session.controllerResumeToken = randomToken();
                }

                if (session.device && session.device.readyState === WebSocket.OPEN) {
                    if (canResume) {
                        pairSession(session);
                    } else {
                        ws.send(JSON.stringify({ type: 'waiting_confirmation' }));
                        session.device.send(JSON.stringify({ type: 'controller_request' }));
                    }
                } else {
                    ws.send(JSON.stringify({ type: 'waiting_for_device' }));
                }

                console.log(`[控制器] 连接配对码 ${code}`);
            }
            return;
        }

        const code = wsToCode.get(ws);
        if (!code) return;
        const session = sessions.get(code);
        if (!session) return;

        // ============ 永久链接相关指令 ============
        if (msg.type === 'link_request') {
            handleLinkRequest(ws, session, msg);
            return;
        }
        if (msg.type === 'link_answer') {
            handleLinkAnswer(ws, session, msg);
            return;
        }
        if (msg.type === 'link_revoke') {
            handleLinkRevoke(ws, session, msg);
            return;
        }
        if (msg.type === 'set_auto_accept') {
            if (ws === session.device) {
                syncAutoAccept(session.deviceId, msg.autoAccept !== false);
                sendJson(ws, { type: 'auto_accept_saved', autoAccept: msg.autoAccept !== false });
            }
            return;
        }

        // 永久链接申请期间双方都不能操作，所有指令一律丢弃
        if (session.linkPending) return;

        if (ws === session.device) {
            if (msg.type === 'confirm_connection') {
                pairSession(session);
                return;
            }
            if (msg.type === 'reject_connection') {
                const rejectedController = session.controller;
                session.controller = null;
                session.confirmed = false;
                session.controllerApproved = false;
                if (rejectedController && rejectedController.readyState === WebSocket.OPEN) {
                    rejectedController.send(JSON.stringify({ type: 'rejected' }));
                    try { rejectedController.close(); } catch (e) { /* 忽略 */ }
                }
                releaseSessionSlot(session);
                const qIdx = waitingQueue.indexOf(code);
                if (qIdx >= 0) {
                    waitingQueue.splice(qIdx, 1);
                    session.queued = false;
                    updateQueuePositions();
                }
                console.log(`[${code}] 设备已拒绝连接`);
                return;
            }

            if (session.confirmed
                && session.controller && session.controller.readyState === WebSocket.OPEN) {
                session.controller.send(data.toString());
            }
            return;
        }

        if (ws === session.controller && session.confirmed
            && session.device && session.device.readyState === WebSocket.OPEN) {
            session.device.send(data.toString());
        }
    });

    ws.on('close', () => { removeWebSocket(ws); });
    ws.on('error', () => { removeWebSocket(ws); });
});

// 心跳检测
const heartbeat = setInterval(() => {
    wss.clients.forEach((ws) => {
        if (!ws.isAlive) {
            // 允许漏掉一次 pong（手机/电脑短暂卡顿），连续两次没响应才判定死连接
            ws.missedPings = (ws.missedPings || 0) + 1;
            if (ws.missedPings >= 2) {
                ws.terminate();
                removeWebSocket(ws);
                return;
            }
        } else {
            ws.missedPings = 0;
        }
        ws.isAlive = false;
        ws.ping();
    });
}, 30000);

wss.on('close', () => {
    clearInterval(heartbeat);
});

server.listen(PORT, '0.0.0.0', () => {
    console.log('');
    console.log('========================================');
    console.log('  远程控制中继服务器已启动');
    console.log('========================================');
    console.log(`  协议:        ${protocolLabel.toUpperCase()}（${protocolLabel === 'wss' ? '已加密' : '明文，未配置证书'}）`);
    console.log(`  Web 控制端:  http${protocolLabel === 'wss' ? 's' : ''}://localhost:${PORT}`);
    console.log(`  WebSocket:   ${protocolLabel}://localhost:${PORT}`);
    console.log(`  健康检查:    http${protocolLabel === 'wss' ? 's' : ''}://localhost:${PORT}/health`);
    console.log('----------------------------------------');
    console.log(`  并发上限:    ${MAX_CONCURRENT} 路（超出排队）`);
    console.log('  安全: 一机一控 + 被控端需确认');
    console.log('========================================');
    console.log('');
});
