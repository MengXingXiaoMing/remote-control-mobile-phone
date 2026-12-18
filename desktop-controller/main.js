/**
 * 远程控制 - 桌面管理面板
 *
 * 为什么不用浏览器：浏览器会把后台标签页节流甚至冻结，
 * WebSocket 会被强制断开；桌面程序没有这个限制。
 * backgroundThrottling: false 让窗口最小化/切走后定时器和连接照常工作。
 *
 * 加载的是完整管理面板（admin/admin.html）：
 * 远程控制 + 启动被控端 + 部署服务器 + 日志，和网页版一模一样。
 * 面板本地服务（admin-server.js，端口 8899）由本程序自动拉起，
 * 窗口关闭时一并退出，不留后台进程。
 */

const { app, BrowserWindow, dialog } = require('electron');
const { spawn } = require('child_process');
const http = require('http');
const path = require('path');

// 中继服务器用的是自签名证书，只对这个桌面程序放行证书校验
app.commandLine.appendSwitch('ignore-certificate-errors');

// 单实例：重复双击时聚焦已有窗口，不再起第二个
const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
    app.quit();
}

const PANEL_PORT = 8899;
const ADMIN_DIR = path.join(__dirname, '..', 'admin');
let panelProc = null;
let mainWindow = null;

/** 探测本地面板服务是否已经在跑（手动开过 bat 的情况直接复用） */
function panelReachable() {
    return new Promise((resolve) => {
        const req = http.get({ host: '127.0.0.1', port: PANEL_PORT, path: '/', timeout: 1500 }, (res) => {
            res.resume();
            resolve(true);
        });
        req.on('error', () => resolve(false));
        req.on('timeout', () => { req.destroy(); resolve(false); });
    });
}

/** 没有在跑就自动启动 admin-server.js（复用 electron 自带的 Node，不依赖 PATH） */
async function ensurePanel() {
    if (await panelReachable()) return true;

    panelProc = spawn(process.execPath, ['admin-server.js'], {
        cwd: ADMIN_DIR,
        env: Object.assign({}, process.env, { ELECTRON_RUN_AS_NODE: '1' }),
        windowsHide: true,
        stdio: ['ignore', 'pipe', 'pipe']
    });
    panelProc.stdout.on('data', (d) => console.log('[面板]', d.toString().trim()));
    panelProc.stderr.on('data', (d) => console.error('[面板]', d.toString().trim()));
    panelProc.on('exit', (code) => {
        console.log(`[面板] 本地服务退出（码 ${code}）`);
        panelProc = null;
    });

    // 最多等 20 秒，每 500ms 探测一次
    for (let i = 0; i < 40; i++) {
        if (await panelReachable()) return true;
        if (!panelProc) return false; // 服务启动失败退出
        await new Promise(r => setTimeout(r, 500));
    }
    return false;
}

function createWindow() {
    const win = new BrowserWindow({
        width: 1020,
        height: 900,
        title: '远程控制 · 管理面板',
        autoHideMenuBar: true,
        backgroundColor: '#f0f2f5',
        webPreferences: {
            // 关键设置：切走/最小化时不停掉定时器和 WebSocket
            backgroundThrottling: false
        }
    });

    win.loadURL(`http://127.0.0.1:${PANEL_PORT}`);
    mainWindow = win;
}

// 第二次双击时，把已有窗口调到前台
app.on('second-instance', () => {
    if (mainWindow) {
        if (mainWindow.isMinimized()) mainWindow.restore();
        mainWindow.focus();
    }
});

app.whenReady().then(async () => {
    const ok = await ensurePanel();
    if (!ok) {
        dialog.showErrorBox('管理面板启动失败',
            '本地服务（admin-server.js，端口 8899）未能启动。\n' +
            '可能原因：依赖未安装（admin\\node_modules 缺失）或端口被占用。');
    }
    createWindow();
    // macOS 惯例：点 Dock 重新创建窗口；Windows 下关闭窗口即退出
    app.on('activate', () => {
        if (BrowserWindow.getAllWindows().length === 0) createWindow();
    });
});

app.on('before-quit', () => {
    // 由本程序拉起的本地服务要一并退出，不留后台进程
    if (panelProc) {
        try { panelProc.kill(); } catch (e) { /* 忽略 */ }
        panelProc = null;
    }
});

app.on('window-all-closed', () => {
    app.quit();
});
