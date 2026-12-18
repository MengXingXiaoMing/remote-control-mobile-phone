// ===== 全局状态 =====
let ws = null;
let wsWasRejected = false;
let isPcMode = false;          // 被控端是否为电脑
let activeMods = { ctrl: false, alt: false };

const el = (id) => document.getElementById(id);

const canvas = el('screen-canvas');
const ctx = canvas.getContext('2d');
let isPointerDown = false;
let pointerStart = { x: 0, y: 0, time: 0 };
let lastMoveTime = 0;
let lastPointerPos = null;
let frameCount = 0;
let fpsTimer = null;
let resumeToken = '';
// 画面只保留最新待解码帧，避免解码慢时旧帧覆盖新帧
let pendingFrame = null;
let decodingFrame = false;
let frameGeneration = 0;

// H.264 解码（WebCodecs）：被控端用 ffmpeg 推 H.264 时走这里
let videoDecoder = null;
let videoNeedsKey = true;
let videoFrameTs = 0;
let videoUnsupportedShown = false;
// 逐帧确认：每显示一帧就上报累计已显示帧数，被控端收到后才发下一帧
let videoAckFrames = 0;

// ===== 屏幕切换 =====
function showScreen(id) {
    ['connect-screen', 'control-screen'].forEach(s => {
        el(s).classList.toggle('active', s === id);
    });
}

// ===== 自动填充服务器地址 =====
function autoFillServerUrl() {
    const host = window.location.host;
    if (host) {
        const protocol = window.location.protocol === 'https:' ? 'wss://' : 'ws://';
        el('server-url').value = protocol + host;
    } else {
        // 桌面软件本地打开页面时没有 host，恢复上次手动填过的地址
        const saved = localStorage.getItem('lastServerUrl');
        if (saved) el('server-url').value = saved;
    }
}

// ===== 连接 =====
let currentServerUrl = '';
let currentCode = '';
let reconnectTimer = null;
let shouldReconnect = false;

el('connect-btn').addEventListener('click', () => {
    const serverUrl = el('server-url').value.trim();
    const code = el('pairing-code').value.trim();

    if (!serverUrl) {
        showStatus('请输入服务器地址', 'error');
        return;
    }
    if (!code || code.length < 4) {
        showStatus('请输入配对码', 'error');
        return;
    }

    clearTimeout(reconnectTimer);
    reconnectTimer = null;
    shouldReconnect = false;
    currentServerUrl = serverUrl;
    currentCode = code;
    // 记住这次填的地址，桌面软件下次打开自动恢复
    try { localStorage.setItem('lastServerUrl', serverUrl); } catch (e) { /* 忽略 */ }
    resumeToken = '';
    wsWasRejected = false;
    el('connect-btn').disabled = true;
    showStatus('正在连接服务器...', '');
    openConnection();
});

function openConnection() {
    let socket;
    try {
        socket = new WebSocket(currentServerUrl);
        ws = socket;
    } catch (e) {
        if (shouldReconnect && controlScreenActive()) {
            scheduleReconnect('连接失败');
        } else {
            showStatus('地址格式错误', 'error');
            el('connect-btn').disabled = false;
        }
        return;
    }

    socket.binaryType = 'arraybuffer';

    socket.onopen = () => {
        if (ws !== socket) return;
        showStatus('正在配对...', '');
        const register = { type: 'register', role: 'controller', code: currentCode };
        if (resumeToken) register.resumeToken = resumeToken;
        socket.send(JSON.stringify(register));
    };

    socket.onmessage = (event) => {
        if (ws !== socket) return;
        if (event.data instanceof ArrayBuffer) {
            handleBinaryFrame(event.data);
        } else {
            try {
                handleMessage(JSON.parse(event.data));
            } catch (e) {
                console.error('无法解析服务器消息', e);
            }
        }
    };

    socket.onerror = () => {
        if (ws !== socket || controlScreenActive()) return;
        showStatus('连接失败，请检查地址', 'error');
        el('connect-btn').disabled = false;
    };

    socket.onclose = () => {
        if (ws !== socket) return;
        ws = null;
        if (shouldReconnect && controlScreenActive() && !wsWasRejected) {
            scheduleReconnect('连接已断开');
            return;
        }
        if (controlScreenActive()) {
            backToConnect('连接已断开');
        } else {
            if (!wsWasRejected) {
                showStatus('连接已关闭', 'error');
            }
            wsWasRejected = false;
            el('connect-btn').disabled = false;
        }
    };
}

function scheduleReconnect(reason) {
    if (!shouldReconnect || !controlScreenActive()) {
        backToConnect(reason);
        return;
    }
    clearTimeout(reconnectTimer);
    releaseModifiers();
    clearLongPress();
    isPointerDown = false;
    pcTouch.longPressed = false;
    pcTouch.moved = true;
    frameGeneration++;
    pendingFrame = null;
    resetVideoDecoder();
    el('loading-overlay').textContent = `${reason}，正在重新连接...`;
    el('loading-overlay').classList.remove('hidden');
    reconnectTimer = setTimeout(() => {
        reconnectTimer = null;
        openConnection();
    }, 2000);
}

function showControlStatus(text) {
    if (controlScreenActive()) {
        el('loading-overlay').textContent = text;
        el('loading-overlay').classList.remove('hidden');
    } else {
        showStatus(text, '');
    }
}

function controlScreenActive() {
    return el('control-screen').classList.contains('active');
}

function showStatus(msg, type) {
    const s = el('connect-status');
    s.textContent = msg;
    s.className = 'status-text ' + (type || '');
}

function handleMessage(msg) {
    switch (msg.type) {
        case 'paired': {
            const info = msg.deviceInfo || {};
            if (msg.resumeToken) resumeToken = msg.resumeToken;
            shouldReconnect = true;
            wsWasRejected = false;
            isPcMode = info.platform === 'windows';
            el('device-info').textContent = isPcMode
                ? `电脑：${info.model || 'Windows'}`
                : (info.model || 'Android设备');
            applyControlMode();
            showScreen('control-screen');
            el('loading-overlay').textContent = '等待画面传输...';
            el('loading-overlay').classList.remove('hidden');
            resetVideoDecoder();
            startFpsCounter();
            break;
        }
        case 'video_config':
            // 被控端（重新）启动编码：解码器和帧序号从头开始
            resetVideoDecoder();
            break;
        case 'waiting_for_device':
            showControlStatus('等待设备上线...\n请在手机上打开被控端App，或在电脑上启动被控端');
            break;
        case 'waiting_confirmation':
            showControlStatus('正在等待对方确认...\n请让对方点击"允许"');
            break;
        case 'rejected':
            shouldReconnect = false;
            wsWasRejected = true;
            if (controlScreenActive()) backToConnect('对方拒绝了远程控制请求');
            else showStatus('对方拒绝了远程控制请求', 'error');
            break;
        case 'busy':
            shouldReconnect = false;
            wsWasRejected = true;
            if (controlScreenActive()) backToConnect('该设备已被其他控制端占用，请稍后再试');
            else showStatus('该设备已被其他控制端占用，请稍后再试', 'error');
            break;
        case 'queued':
            showControlStatus(`当前服务器繁忙，您排在第 ${msg.position} 位，请稍候...`);
            break;
        case 'disconnected':
            if (shouldReconnect && controlScreenActive()) {
                const lostSocket = ws;
                ws = null;
                if (lostSocket) {
                    lostSocket.onclose = null;
                    lostSocket.close();
                }
                scheduleReconnect('设备已断开连接');
            } else {
                backToConnect('设备已断开连接');
            }
            break;
        default:
            break;
    }
}

function applyControlMode() {
    el('phone-controls').classList.toggle('hidden', isPcMode);
    el('pc-controls').classList.toggle('hidden', !isPcMode);
    if (!isPcMode) {
        closeKeyboard();
    }
}

function backToConnect(reason) {
    shouldReconnect = false;
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
    if (fpsTimer) clearInterval(fpsTimer);
    releaseModifiers();
    clearLongPress();
    isPointerDown = false;
    closeKeyboard();
    frameGeneration++;
    pendingFrame = null;
    resetVideoDecoder();
    const oldSocket = ws;
    ws = null;
    if (oldSocket) {
        // 防止旧连接的 onclose 再覆盖本次提示
        oldSocket.onclose = null;
        oldSocket.close();
    }
    showScreen('connect-screen');
    showStatus(reason, 'error');
    el('connect-btn').disabled = false;
    el('loading-overlay').textContent = '等待画面传输...';
    el('loading-overlay').classList.remove('hidden');
    el('cursor-dot').classList.add('hidden');
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    isPcMode = false;
}

// ===== 画面渲染 =====
function drawFrame(data) {
    el('loading-overlay').classList.add('hidden');
    frameCount++;
    pendingFrame = data;
    if (decodingFrame) return;
    decodingFrame = true;
    decodeLatestFrame();
}

function decodeLatestFrame() {
    const data = pendingFrame;
    pendingFrame = null;
    if (!data) {
        decodingFrame = false;
        return;
    }

    const generation = frameGeneration;
    const blob = new Blob([data], { type: 'image/jpeg' });
    const url = URL.createObjectURL(blob);
    const img = new Image();
    let settled = false;
    const finish = (draw) => {
        if (settled) return;
        settled = true;
        if (draw && generation === frameGeneration && controlScreenActive()) {
            if (canvas.width !== img.width || canvas.height !== img.height) {
                canvas.width = img.width;
                canvas.height = img.height;
            }
            ctx.drawImage(img, 0, 0);
        }
        URL.revokeObjectURL(url);
        decodeLatestFrame();
    };
    img.onload = () => finish(true);
    img.onerror = () => finish(false);
    img.src = url;
}

// ===== H.264 解码（WebCodecs） =====

function handleBinaryFrame(data) {
    const u8 = new Uint8Array(data);
    // JPEG 以 FF D8 开头；H.264 Annex-B 以 00 00 开头
    if (u8.length > 2 && u8[0] === 0xFF && u8[1] === 0xD8) {
        drawFrame(data);
    } else if (u8.length > 3 && u8[0] === 0x00 && u8[1] === 0x00) {
        drawH264Frame(u8);
    }
}

/** 从 Annex-B 帧里取出 SPS 生成 WebCodecs 的 codec 字符串，并判断是否关键帧 */
function inspectH264(u8) {
    let codec = '';
    let isKey = false;
    let i = 0;
    while (i + 4 < u8.length) {
        if (u8[i] === 0 && u8[i + 1] === 0) {
            const sc = u8[i + 2] === 1 ? 3 : (u8[i + 2] === 0 && u8[i + 3] === 1 ? 4 : 0);
            if (!sc) { i++; continue; }
            const p = i + sc;
            if (p >= u8.length) break;
            const type = u8[p] & 0x1f;
            if (type === 7 && p + 3 < u8.length) {
                const hex = (v) => v.toString(16).padStart(2, '0');
                codec = 'avc1.' + hex(u8[p + 1]) + hex(u8[p + 2]) + hex(u8[p + 3]);
            } else if (type === 5) {
                isKey = true;
            }
            i = p + 1;
        } else {
            i++;
        }
    }
    return { codec, isKey };
}

function resetVideoDecoder() {
    if (videoDecoder) {
        try { videoDecoder.close(); } catch (e) { /* 忽略 */ }
        videoDecoder = null;
    }
    videoNeedsKey = true;
    videoFrameTs = 0;
    videoAckFrames = 0;
}

function drawH264Frame(u8) {
    if (typeof VideoDecoder === 'undefined') {
        if (!videoUnsupportedShown) {
            videoUnsupportedShown = true;
            showControlStatus('当前浏览器不支持 H.264 解码，请使用新版 Chrome / Edge');
        }
        return;
    }

    const info = inspectH264(u8);
    if (!info.codec && !videoDecoder) return;

    if (!videoDecoder) {
        if (!info.codec) return;
        let dec = null;
        try {
            dec = new VideoDecoder({
                output: (frame) => {
                    drawVideoFrame(frame);
                    frame.close();
                },
                error: (e) => {
                    console.error('H.264 解码错误', e);
                    if (videoDecoder === dec) {
                        videoDecoder = null;
                        videoNeedsKey = true;
                    }
                }
            });
            dec.configure({ codec: info.codec, optimizeForLatency: true });
            videoDecoder = dec;
            videoNeedsKey = true;
        } catch (e) {
            console.error('H.264 解码器初始化失败', e);
            try { if (dec) dec.close(); } catch (e2) { /* 忽略 */ }
            videoDecoder = null;
            return;
        }
    }

    // 解码器必须从关键帧开始，否则会花屏或报错
    if (videoNeedsKey) {
        if (!info.isKey) return;
        videoNeedsKey = false;
    }
    if (videoDecoder.decodeQueueSize > 8) return;

    try {
        videoFrameTs += 33333;
        videoDecoder.decode(new EncodedVideoChunk({
            type: info.isKey ? 'key' : 'delta',
            timestamp: videoFrameTs,
            data: u8
        }));
    } catch (e) {
        console.error('H.264 解码失败', e);
        resetVideoDecoder();
    }
}

function drawVideoFrame(frame) {
    if (canvas.width !== frame.displayWidth || canvas.height !== frame.displayHeight) {
        canvas.width = frame.displayWidth;
        canvas.height = frame.displayHeight;
    }
    ctx.drawImage(frame, 0, 0);
    frameCount++;
    el('loading-overlay').classList.add('hidden');
    videoAckFrames++;
    sendCommand({ type: 'video_ack', frames: videoAckFrames });
}

function startFpsCounter() {
    if (fpsTimer) clearInterval(fpsTimer);
    frameCount = 0;
    fpsTimer = setInterval(() => {
        el('fps-counter').textContent = `FPS: ${frameCount}`;
        frameCount = 0;
    }, 1000);
}

// ===== 坐标换算 =====
function getRelativeCoords(clientX, clientY) {
    const rect = canvas.getBoundingClientRect();
    const scaleX = canvas.width / rect.width;
    const scaleY = canvas.height / rect.height;
    return {
        x: (clientX - rect.left) * scaleX,
        y: (clientY - rect.top) * scaleY
    };
}

function sendCommand(cmd) {
    if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify(cmd));
    }
}

// 电脑模式下在画面上显示一个光标指示点
function updateCursorDot(clientX, clientY) {
    const containerRect = el('canvas-container').getBoundingClientRect();
    const dot = el('cursor-dot');
    dot.style.left = (clientX - containerRect.left) + 'px';
    dot.style.top = (clientY - containerRect.top) + 'px';
    dot.classList.remove('hidden');
}

// ===== 电脑模式：光标位置 =====
let pcCursor = { x: 0, y: 0 };

function sendMouseMove(p) {
    pcCursor = p;
    sendCommand({ type: 'mouse_move', x: p.x, y: p.y });
}

// ===== 电脑模式：触摸交互 =====
let pcTouch = {
    trackId: null,
    startX: 0, startY: 0,
    startTime: 0,
    moved: false,
    longPressed: false,
    longTimer: null,
    wheelAcc: 0,
    lastTwoFingerY: 0
};

function clearLongPress() {
    if (pcTouch.longTimer) {
        clearTimeout(pcTouch.longTimer);
        pcTouch.longTimer = null;
    }
}

function handlePcTouchStart(e) {
    e.preventDefault();

    if (e.touches.length === 1) {
        const touch = e.touches[0];
        const p = getRelativeCoords(touch.clientX, touch.clientY);
        pcTouch = {
            trackId: touch.identifier,
            startX: p.x, startY: p.y,
            startTime: Date.now(),
            moved: false,
            longPressed: false,
            longTimer: null,
            wheelAcc: pcTouch.wheelAcc,
            lastTwoFingerY: 0
        };
        updateCursorDot(touch.clientX, touch.clientY);

        // 长按 = 右键
        pcTouch.longTimer = setTimeout(() => {
            if (!pcTouch.moved) {
                pcTouch.longPressed = true;
                sendCommand({ type: 'mouse_click', x: pcTouch.startX, y: pcTouch.startY, button: 'right' });
                if (navigator.vibrate) navigator.vibrate(35);
            }
        }, 600);
    } else if (e.touches.length === 2) {
        clearLongPress();
        pcTouch.moved = true; // 双指不触发单击
        const a = e.touches[0], b = e.touches[1];
        pcTouch.lastTwoFingerY = (a.clientY + b.clientY) / 2;
    }
}

function handlePcTouchMove(e) {
    e.preventDefault();

    if (e.touches.length === 1 && !pcTouch.longPressed) {
        const touch = e.touches[0];
        const p = getRelativeCoords(touch.clientX, touch.clientY);
        const dx = p.x - pcTouch.startX;
        const dy = p.y - pcTouch.startY;
        if (Math.abs(dx) > 8 || Math.abs(dy) > 8) {
            pcTouch.moved = true;
            clearLongPress();
        }
        updateCursorDot(touch.clientX, touch.clientY);
        sendMouseMove(p);
    } else if (e.touches.length === 2) {
        const a = e.touches[0], b = e.touches[1];
        const centerY = (a.clientY + b.clientY) / 2;
        const delta = pcTouch.lastTwoFingerY - centerY;
        pcTouch.lastTwoFingerY = centerY;
        pcTouch.wheelAcc += delta;

        // 每累计约 40 像素滚动一格（120 单位）
        while (Math.abs(pcTouch.wheelAcc) >= 40) {
            const step = pcTouch.wheelAcc > 0 ? 120 : -120;
            sendCommand({ type: 'wheel', delta: step });
            pcTouch.wheelAcc -= (pcTouch.wheelAcc > 0 ? 40 : -40);
        }
    }
}

function handlePcTouchEnd(e) {
    e.preventDefault();
    clearLongPress();

    if (pcTouch.longPressed) {
        pcTouch.longPressed = false;
        return;
    }
    if (pcTouch.moved) return;

    const touch = e.changedTouches[0];
    if (!touch) return;
    const p = getRelativeCoords(touch.clientX, touch.clientY);
    const duration = Date.now() - pcTouch.startTime;

    if (duration < 600) {
        sendCommand({ type: 'mouse_click', x: p.x, y: p.y, button: 'left' });
    }
}

// ===== 手机模式：触摸交互 =====
function handlePhoneTouchStart(e) {
    e.preventDefault();
    const touch = e.touches[0];
    isPointerDown = true;
    const p = getRelativeCoords(touch.clientX, touch.clientY);
    pointerStart = { x: p.x, y: p.y, time: Date.now() };
    lastMoveTime = Date.now();
}

function handlePhoneTouchMove(e) {
    e.preventDefault();
    if (!isPointerDown) return;
    const now = Date.now();
    if (now - lastMoveTime < 50) return;
    lastMoveTime = now;

    const touch = e.touches[0];
    const p = getRelativeCoords(touch.clientX, touch.clientY);
    sendCommand({ type: 'swipe_move', x: p.x, y: p.y });
}

function handlePhoneTouchEnd(e) {
    e.preventDefault();
    if (!isPointerDown) return;
    isPointerDown = false;

    const touch = e.changedTouches[0];
    if (!touch) return;
    const p = getRelativeCoords(touch.clientX, touch.clientY);
    const dx = p.x - pointerStart.x;
    const dy = p.y - pointerStart.y;
    const dist = Math.sqrt(dx * dx + dy * dy);

    if (dist < 20) {
        sendCommand({ type: 'tap', x: p.x, y: p.y });
    } else {
        sendCommand({
            type: 'swipe',
            x1: pointerStart.x, y1: pointerStart.y,
            x2: p.x, y2: p.y, duration: Date.now() - pointerStart.time
        });
    }
}

// ===== 触摸事件统一入口 =====
canvas.addEventListener('touchstart', (e) => {
    if (isPcMode) handlePcTouchStart(e); else handlePhoneTouchStart(e);
}, { passive: false });

canvas.addEventListener('touchmove', (e) => {
    if (isPcMode) handlePcTouchMove(e); else handlePhoneTouchMove(e);
}, { passive: false });

canvas.addEventListener('touchend', (e) => {
    if (isPcMode) handlePcTouchEnd(e); else handlePhoneTouchEnd(e);
}, { passive: false });

canvas.addEventListener('touchcancel', (e) => {
    e.preventDefault();
    isPointerDown = false;
    clearLongPress();
    pcTouch.longPressed = false;
    pcTouch.moved = true;
}, { passive: false });

// ===== 鼠标事件（桌面浏览器调试用） =====
canvas.addEventListener('mousedown', (e) => {
    e.preventDefault();
    const p = getRelativeCoords(e.clientX, e.clientY);
    if (isPcMode) {
        isPointerDown = true;
        pointerStart = { x: p.x, y: p.y, time: Date.now() };
        updateCursorDot(e.clientX, e.clientY);
        if (e.button === 2) {
            sendCommand({ type: 'mouse_click', x: p.x, y: p.y, button: 'right' });
            isPointerDown = false;
        }
        return;
    }
    isPointerDown = true;
    pointerStart = { x: p.x, y: p.y, time: Date.now() };
    lastMoveTime = Date.now();
});

canvas.addEventListener('mousemove', (e) => {
    const p = getRelativeCoords(e.clientX, e.clientY);
    lastPointerPos = p;

    if (isPcMode) {
        updateCursorDot(e.clientX, e.clientY);
        if (isPointerDown) {
            sendMouseMove(p);
        } else {
            const now = Date.now();
            if (now - lastMoveTime < 60) return;
            lastMoveTime = now;
            sendMouseMove(p);
        }
        return;
    }

    if (!isPointerDown) return;
    const now = Date.now();
    if (now - lastMoveTime < 50) return;
    lastMoveTime = now;
    sendCommand({ type: 'swipe_move', x: p.x, y: p.y });
});

canvas.addEventListener('mouseup', (e) => {
    if (!isPointerDown) return;
    isPointerDown = false;
    const p = getRelativeCoords(e.clientX, e.clientY);

    if (isPcMode) {
        if (e.button === 0) {
            sendCommand({ type: 'mouse_click', x: p.x, y: p.y, button: 'left' });
        }
        return;
    }

    const dx = p.x - pointerStart.x;
    const dy = p.y - pointerStart.y;
    const dist = Math.sqrt(dx * dx + dy * dy);
    const duration = Date.now() - pointerStart.time;

    if (dist < 20) {
        sendCommand({ type: 'tap', x: p.x, y: p.y });
    } else {
        sendCommand({
            type: 'swipe',
            x1: pointerStart.x, y1: pointerStart.y,
            x2: p.x, y2: p.y, duration: duration
        });
    }
});

canvas.addEventListener('mouseleave', () => {
    if (!isPointerDown) return;
    isPointerDown = false;
    if (isPcMode) return;

    const p = lastPointerPos;
    if (!p) return;
    const dx = p.x - pointerStart.x;
    const dy = p.y - pointerStart.y;
    if (Math.sqrt(dx * dx + dy * dy) >= 20) {
        sendCommand({
            type: 'swipe',
            x1: pointerStart.x, y1: pointerStart.y,
            x2: p.x, y2: p.y, duration: Date.now() - pointerStart.time
        });
    }
});

canvas.addEventListener('contextmenu', (e) => {
    e.preventDefault();
});

canvas.addEventListener('wheel', (e) => {
    if (!isPcMode) return;
    e.preventDefault();
    const delta = e.deltaY > 0 ? -120 : 120;
    sendCommand({ type: 'wheel', delta });
}, { passive: false });

// ===== 手机模式控制按钮 =====
el('btn-back').addEventListener('click', () => sendCommand({ type: 'keyevent', action: 'back' }));
el('btn-home').addEventListener('click', () => sendCommand({ type: 'keyevent', action: 'home' }));
el('btn-recents').addEventListener('click', () => sendCommand({ type: 'keyevent', action: 'recents' }));

// ===== 电脑模式控制按钮 =====
let leftButtonHeld = false;

el('btn-left').addEventListener('click', () => {
    leftButtonHeld = !leftButtonHeld;
    el('btn-left').classList.toggle('active', leftButtonHeld);
    if (leftButtonHeld) {
        sendCommand({ type: 'mouse_down', x: pcCursor.x, y: pcCursor.y, button: 'left' });
        if (navigator.vibrate) navigator.vibrate(20);
    } else {
        sendCommand({ type: 'mouse_up', x: pcCursor.x, y: pcCursor.y, button: 'left' });
    }
});

el('btn-right').addEventListener('click', () => {
    sendCommand({ type: 'mouse_click', x: pcCursor.x, y: pcCursor.y, button: 'right' });
});

el('btn-wheel-up').addEventListener('click', () => sendCommand({ type: 'wheel', delta: 120 }));
el('btn-wheel-down').addEventListener('click', () => sendCommand({ type: 'wheel', delta: -120 }));

el('btn-esc').addEventListener('click', () => tapKey('Escape'));
el('btn-enter').addEventListener('click', () => tapKey('Enter'));

function tapKey(key) {
    sendCommand({ type: 'key', key, action: 'down' });
    sendCommand({ type: 'key', key, action: 'up' });
}

// ===== 修饰键（Ctrl / Alt） =====
function toggleMod(name, btnId, winKey) {
    activeMods[name] = !activeMods[name];
    el(btnId).classList.toggle('active', activeMods[name]);
    sendCommand({ type: 'key', key: winKey, action: activeMods[name] ? 'down' : 'up' });
}

el('btn-mod-ctrl').addEventListener('click', () => toggleMod('ctrl', 'btn-mod-ctrl', 'Control'));
el('btn-mod-alt').addEventListener('click', () => toggleMod('alt', 'btn-mod-alt', 'Alt'));

function releaseModifiers() {
    // 页面失焦也要松开，避免 Alt/Ctrl 在远端一直按住
    if (activeMods.ctrl) {
        sendCommand({ type: 'key', key: 'Control', action: 'up' });
        activeMods.ctrl = false;
        el('btn-mod-ctrl').classList.remove('active');
    }
    if (activeMods.alt) {
        sendCommand({ type: 'key', key: 'Alt', action: 'up' });
        activeMods.alt = false;
        el('btn-mod-alt').classList.remove('active');
    }
    if (leftButtonHeld) {
        sendCommand({ type: 'mouse_up', x: pcCursor.x, y: pcCursor.y, button: 'left' });
        leftButtonHeld = false;
        el('btn-left').classList.remove('active');
    }
}

// ===== 键盘输入 =====
el('btn-keyboard').addEventListener('click', () => {
    const panel = el('keyboard-panel');
    panel.classList.remove('hidden');
    el('keyboard-input').focus();
});

el('btn-keyboard-close').addEventListener('click', closeKeyboard);

function closeKeyboard() {
    el('keyboard-panel').classList.add('hidden');
    el('keyboard-input').value = '';
}

// 特殊键通过 keydown 发送，普通字符（含中文）通过 input 事件发送
el('keyboard-input').addEventListener('keydown', (e) => {
    const special = ['Enter', 'Backspace', 'Tab', 'Escape', 'ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'];
    if (special.indexOf(e.key) >= 0) {
        e.preventDefault();
        tapKey(e.key);
        return;
    }
    // 修饰键按下时，单字符走按键事件，才能组成 Ctrl+C 这类组合键
    if ((activeMods.ctrl || activeMods.alt) && e.key.length === 1) {
        e.preventDefault();
        tapKey(e.key.toUpperCase());
    }
});

el('keyboard-input').addEventListener('input', (e) => {
    const text = e.target.value;
    if (text) {
        sendCommand({ type: 'type', text });
    }
    e.target.value = '';
});

window.addEventListener('blur', releaseModifiers);
window.addEventListener('pagehide', releaseModifiers);

// ===== 全局键盘：不用先点开键盘面板，直接打字就进电脑 =====
function isTypingInForm() {
    const a = document.activeElement;
    return !!a && (a.tagName === 'INPUT' || a.tagName === 'TEXTAREA' || a.isContentEditable);
}

function isControlling() {
    return isPcMode && !!ws && ws.readyState === WebSocket.OPEN &&
        el('control-screen').classList.contains('active');
}

// 浏览器自己占用的快捷键不拦截，否则 F5 刷新、Ctrl+R 这些会用不了
const BROWSER_KEYS = ['F5', 'F11', 'F12'];
const BROWSER_CTRL = ['r', 't', 'w', 'n', 'l', 'i', 'j', 'd', 'f', 'p', 's', 'o', 'h'];

const DIRECT_KEYS = {
    Enter: 'Enter', Backspace: 'Backspace', Tab: 'Tab', Escape: 'Escape',
    ArrowLeft: 'ArrowLeft', ArrowRight: 'ArrowRight', ArrowUp: 'ArrowUp', ArrowDown: 'ArrowDown',
    Delete: 'Delete', Home: 'Home', End: 'End', PageUp: 'PageUp', PageDown: 'PageDown'
};

document.addEventListener('keydown', (e) => {
    if (!isControlling() || e.isComposing || isTypingInForm()) return;
    if (BROWSER_KEYS.indexOf(e.key) >= 0) return;
    if ((e.ctrlKey || e.metaKey) && BROWSER_CTRL.indexOf(e.key.toLowerCase()) >= 0) return;

    // 组合键：按住 Ctrl/Alt 再打字母，组成 Ctrl+C 这类快捷键
    if (e.ctrlKey || e.altKey) {
        if (e.key.length === 1) {
            e.preventDefault();
            const mod = e.ctrlKey ? 'Control' : 'Alt';
            const vk = e.key.toUpperCase().charCodeAt(0);
            sendCommand({ type: 'key', key: mod, action: 'down' });
            sendCommand({ type: 'key', vk, action: 'down' });
            sendCommand({ type: 'key', vk, action: 'up' });
            sendCommand({ type: 'key', key: mod, action: 'up' });
        }
        return;
    }

    if (DIRECT_KEYS[e.key]) {
        e.preventDefault();
        tapKey(DIRECT_KEYS[e.key]);
        return;
    }

    // 普通字符直接作为文本发过去，中文输入法上屏的整段文字走 compositionend
    if (e.key.length === 1) {
        e.preventDefault();
        sendCommand({ type: 'type', text: e.key });
    }
});

document.addEventListener('compositionend', (e) => {
    if (!isControlling() || isTypingInForm()) return;
    if (e.data) sendCommand({ type: 'type', text: e.data });
});

el('btn-disconnect').addEventListener('click', () => {
    backToConnect('已手动断开');
});

// ===== 切回标签页时立即重连 =====
// 浏览器会把后台标签页的定时器节流到 1 秒以上，甚至冻结/丢弃标签页，
// 导致 WebSocket 断开后重连定时器迟迟不触发。
// 监听 visibilitychange，用户一切回这个页面就立刻检查并重连。
function reconnectIfNeeded() {
    if (!shouldReconnect || !controlScreenActive()) return;
    // 已经连上 / 正在连，就不用再开新连接
    if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) return;
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
    el('loading-overlay').textContent = '连接已断开，正在重新连接...';
    el('loading-overlay').classList.remove('hidden');
    openConnection();
}

document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') {
        reconnectIfNeeded();
    }
});

// 从 bfcache（前进/后退缓存）恢复时也要检查
window.addEventListener('pageshow', () => {
    reconnectIfNeeded();
});

// ===== 初始化 =====
autoFillServerUrl();
showScreen('connect-screen');
applyControlMode();
