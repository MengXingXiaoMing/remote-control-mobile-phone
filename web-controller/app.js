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
let currentBlobUrl = null;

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
    }
}

// ===== 连接 =====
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

    el('connect-btn').disabled = true;
    showStatus('正在连接服务器...', '');

    try {
        ws = new WebSocket(serverUrl);
    } catch (e) {
        showStatus('地址格式错误', 'error');
        el('connect-btn').disabled = false;
        return;
    }

    ws.binaryType = 'arraybuffer';

    ws.onopen = () => {
        showStatus('正在配对...', '');
        ws.send(JSON.stringify({ type: 'register', role: 'controller', code }));
    };

    ws.onmessage = (event) => {
        if (event.data instanceof ArrayBuffer) {
            drawFrame(event.data);
        } else {
            handleMessage(JSON.parse(event.data));
        }
    };

    ws.onerror = () => {
        showStatus('连接失败，请检查地址', 'error');
        el('connect-btn').disabled = false;
    };

    ws.onclose = () => {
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
});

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
            isPcMode = info.platform === 'windows';
            el('device-info').textContent = isPcMode
                ? `电脑：${info.model || 'Windows'}`
                : (info.model || 'Android设备');
            applyControlMode();
            showScreen('control-screen');
            startFpsCounter();
            break;
        }
        case 'waiting_for_device':
            showStatus('等待设备上线...\n请在手机上打开被控端App，或在电脑上启动被控端', '');
            break;
        case 'waiting_confirmation':
            showStatus('正在等待对方确认...\n请让对方点击"允许"', '');
            break;
        case 'rejected':
            wsWasRejected = true;
            showStatus('对方拒绝了远程控制请求', 'error');
            break;
        case 'busy':
            wsWasRejected = true;
            showStatus('该设备已被其他控制端占用，请稍后再试', 'error');
            break;
        case 'queued':
            showStatus(`当前服务器繁忙，您排在第 ${msg.position} 位，请稍候...`, '');
            break;
        case 'disconnected':
            backToConnect('设备已断开连接');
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
    if (fpsTimer) clearInterval(fpsTimer);
    releaseModifiers();
    closeKeyboard();
    if (ws) { ws.close(); ws = null; }
    showScreen('connect-screen');
    showStatus(reason, 'error');
    el('connect-btn').disabled = false;
    el('loading-overlay').classList.remove('hidden');
    el('cursor-dot').classList.add('hidden');
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    isPcMode = false;
}

// ===== 画面渲染 =====
function drawFrame(data) {
    el('loading-overlay').classList.add('hidden');

    if (currentBlobUrl) {
        URL.revokeObjectURL(currentBlobUrl);
    }

    const blob = new Blob([data], { type: 'image/jpeg' });
    currentBlobUrl = URL.createObjectURL(blob);
    const img = new Image();
    img.onload = () => {
        if (canvas.width !== img.width || canvas.height !== img.height) {
            canvas.width = img.width;
            canvas.height = img.height;
        }
        ctx.drawImage(img, 0, 0);
        URL.revokeObjectURL(currentBlobUrl);
        currentBlobUrl = null;
    };
    img.src = currentBlobUrl;

    frameCount++;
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

// ===== 初始化 =====
autoFillServerUrl();
showScreen('connect-screen');
applyControlMode();
