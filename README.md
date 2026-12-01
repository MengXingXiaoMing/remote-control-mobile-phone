# 远程控制（手机 / 电脑双向）

通过互联网远程控制 Android 手机/平板，也能反过来用平板/手机控制电脑的完整系统，专为帮助家中长辈远程操作设备而设计。控制端和部署端合并为一个网页管理面板，打开即用。

## 系统架构

```
┌───────────────────────────────────────────────────────────────┐
│                 中继服务器 (relay-server)                      │
│             Node.js + WebSocket + Express (端口 3000)          │
│                                                                │
│  ┌──────────────┐             ┌───────────────────┐           │
│  │ Android 被控端│ ←──WSS──→  │                   │           │
│  │  (手机/平板)   │  二进制帧/  │   控制端           │           │
│  └──────────────┘  JSON 指令  │  （浏览器控制页）    │           │
│  ┌──────────────┐             │                   │           │
│  │ Windows 被控端│ ←──WSS──→  │                   │           │
│  │  (电脑)       │             └───────────────────┘           │
│  └──────────────┘                                              │
└───────────────────────────────────────────────────────────────┘
```

- **Android 被控端 / 控制端**：同一个 App。被控时采集屏幕（JPEG）并注入触摸；控制时全屏显示对方画面并发送操作指令。
- **Windows 被控端**：捕获电脑屏幕，接收鼠标/键盘指令并注入到系统。
- **网页控制端（浏览器）**：显示远程画面并操作；会根据被控设备类型自动切换手机/电脑操作界面。
- **中继服务器**：负责配对（6 位配对码）和画面/指令转发，支持排队。

## 目录结构

```
├── admin/               管理面板（控制 + 部署一个页面）
│   ├── admin-server.js  本地服务（端口 8899），含 WebSocket 代理和 SSH 部署接口
│   └── admin.html       管理面板页面
├── relay-server/        中继服务器（部署到云服务器，端口 3000）
│   ├── server.js        配对与转发逻辑
│   └── certs/           证书目录（仓库内仅有 server.crt.example 模板，真实证书需自行生成）
├── android-app/         Android App（双向：既能被控，也能控制别人）
│   ├── app/             应用主体
│   └── server_cert.crt.example  证书模板（放在这里不参与资源编译）
├── computer-agent/      Windows 电脑被控端
│   ├── agent.js         主程序（连接中继、转发画面与指令）
│   ├── screen-io.ps1    截屏与键鼠注入（由 agent.js 自动调用）
│   ├── config.json.example  可选配置模板（分辨率/帧率，服务器地址默认读 config.txt）
│   └── 启动电脑被控端.bat    一键启动
├── 启动管理面板.bat    一键启动管理面板（推荐，双击即用，自动装依赖并打开浏览器）
├── open_controller.ps1  一键启动管理面板（PowerShell 版，等效）
├── config.txt           服务器公网 IP 配置（已 git 忽略，模板见 config.txt.example）
└── config.txt.example   配置模板
```

## 快速开始

### 环境要求

- 一台有公网 IP 的云服务器（阿里云/腾讯云均可），开放 **3000** 端口
- 云服务器已安装 Node.js 和 pm2
- 电脑已安装 [Node.js](https://nodejs.org)（运行管理面板；要用平板控制电脑的话也靠它运行电脑被控端）
- [Android Studio](https://developer.android.com/studio)（构建 App，可选）

### 第一步：配置服务器地址

复制 `config.txt.example` 为 `config.txt`，把里面的 IP 改成你的云服务器公网 IP：

```
SERVER_IP=你的公网IP
```

### 第二步：生成 SSL 证书

中继服务器使用自签名证书实现 WSS 加密。首次部署前，在**本地**生成一对证书（`server.crt` / `server.key`），放到 `relay-server/certs/` 目录下——部署时管理面板会自动上传到服务器，无需手动登录服务器。

在 Git Bash（或 Linux/Mac 终端）里执行：

```bash
mkdir -p relay-server/certs
openssl req -x509 -newkey rsa:2048 -nodes \
  -keyout relay-server/certs/server.key \
  -out relay-server/certs/server.crt \
  -days 3650 \
  -subj "/CN=remote-control" \
  -addext "subjectAltName=IP:你的公网IP,DNS:localhost"
```

生成后，把 `server.crt` 的内容同步到安卓端：复制 `android-app/server_cert.crt.example` 到 `android-app/app/src/main/res/raw/server_cert.crt`，并用你生成的证书内容替换。

> 说明：仓库内只提供不含 IP 的 `server.crt.example` / `server_cert.crt.example` 占位模板，仅作格式参考。若证书缺失，服务器会退化为明文 HTTP，此时需把 App 和配置里的 `wss://` 改为 `ws://`。

### 第三步：部署中继服务器

**方式 A：用管理面板部署（推荐）**

1. 双击 `启动管理面板.bat`（或运行 `open_controller.ps1`），自动打开 `http://localhost:8899`
2. 页面下方「服务器配置（部署）」填写：IP、端口（22）、用户名（root）、root 密码、排队上限
3. 点击「部署到服务器」，等待 1-3 分钟

**方式 B：手动部署**

```bash
cd relay-server
npm install
pm2 start server.js --name relay
pm2 save
```

### 第四步：构建并安装 Android App

1. 用 Android Studio 打开 `android-app/` 文件夹，等待 Gradle 同步
2. 把默认服务器地址改成你的服务器：可直接在 App 首页的「服务器地址」输入框里填写，或修改 `app/src/main/java/com/remotecontrol/MainActivity.kt` 里的 `DEFAULT_SERVER_URL`（默认值 `wss://你的服务器IP:3000`）
3. Build → Build APK(s)
4. 生成的 APK（`app/build/outputs/apk/debug/app-debug.apk`）安装到被控手机/平板

### 第五步：启动电脑被控端（可选，用于平板控制电脑）

只想控制手机的话可以跳过这一步。

1. 双击 `computer-agent\启动电脑被控端.bat`
   - 首次运行会自动安装依赖（需要电脑已装 Node.js）
   - 服务器地址默认读取根目录 `config.txt` 里的 `SERVER_IP`，不用重复配置
2. 窗口会显示 **6 位配对码** 和电脑主机名
3. 在平板/手机浏览器打开控制页面，输入配对码即可控制这台电脑

> 如需调整画质或帧率，把 `computer-agent\config.json.example` 复制为 `config.json` 再改 `maxWidth` / `quality` / `fps`。分辨率越高越清晰、越吃带宽，卡顿时调小。

## 使用说明

### 被控端（长辈的手机上）

1. 打开「远程控制」App，点「开启无障碍服务」，在系统设置中打开「远程控制」
2. 确认服务器地址正确（默认已填，一般无需修改）
3. 点「开始远程控制」，授予屏幕录制权限
4. 屏幕会显示一个 **6 位配对码**（例如 393574），把码告诉控制端

### 用 App 控制（平板/手机，推荐）

App 一个应用两种用法：既能被别人控制，也能主动去控制别人。

1. 打开 App，在首页「服务器地址」填好你的服务器
2. 点 **控制其他设备**
3. 输入对方的 6 位配对码，点「连接」
4. 连接成功后全屏显示对方画面，底部是操作工具栏

**操作方式**

| 操作 | 效果 |
|------|------|
| 轻点画面 | 单击左键（连手机时等于点击该位置） |
| 按住画面拖动 | 拖拽窗口、框选文字，松手自动结束 |
| 长按 0.6 秒 | 右键单击（连电脑时） |
| 双指上下滑 | 滚轮滚动（连电脑时） |

点击和拖拽是**自动判断**的：手指按下后快速松开就是单击，按住拖动就是拖拽，不需要切换任何模式。外接鼠标同样如此 —— 按住左键拖动即拖拽，松开即结束。

**界面**：平时画面上只有一个悬浮球，保持干净。点悬浮球展开工具栏，点画面任意位置收起。工具栏里依次是右键、上滚、下滚、键盘、Esc、Enter、Ctrl、Alt、设置、断开。

**画面设置**：工具栏里点齿轮，清晰度可选 流畅 / 标清 / 高清 / 超清 / **原画**（等于电脑原生分辨率，4K 屏就是 3840）；帧率用滑块在 **1~30** 之间随意调。网速慢时把帧率调低、清晰度调高，画面会更清楚。设置保存在本机，并会立即下发给被控电脑，不用重启。

**省带宽**：电脑端只发送**真正变化**的画面 —— 静止时不重复传输（每 3 秒补发一帧保证连通）。实测静止 5 秒只发 1 帧（约 67KB），而普通方式要发 75 帧、约 5MB。

**键盘输入**：工具栏点「键盘」后直接打字，内容会实时发送到电脑；中文输入法正常可用，拼音组合阶段不会误发，上屏的汉字才会发过去。

**外接鼠标键盘**：平板或手机接上蓝牙/USB 鼠标键盘后可直接使用 —— 鼠标按住左键拖动即拖拽，滚轮、右键都直接控制电脑；键盘可以直接打字，Ctrl+C、Alt+Tab 这类组合键也支持，回车、方向键、F1~F12 都能用。

**电脑锁屏了？** 被控端在有人控制期间会阻止系统自动息屏。如果电脑已经被锁屏，画面会停在最后一帧并提示「电脑已锁屏」—— 锁屏界面属于 Windows 安全桌面，任何远程软件都无法操作，需要到电脑前解锁。

工具栏会根据对方设备自动切换：连电脑时显示鼠标、滚轮、键盘、Ctrl/Alt；连手机时显示返回、主页、任务。

### 网页控制端：控制手机

1. 双击 `启动管理面板.bat` 打开管理面板
2. 页面顶部「远程控制」：填服务器地址（自动读取 `config.txt`）和 6 位配对码
3. 点「连接设备」
4. 对方手机弹出「允许」对话框，点「允许」
5. 即可看到远程画面，鼠标点击/拖拽操作；底栏有「返回 / 主页 / 任务 / 断开」按钮

### 网页控制端：控制电脑

用平板、手机或电脑的浏览器都能控制电脑，连接后会自动切换成电脑操作界面。

1. 电脑上双击 `computer-agent\启动电脑被控端.bat`，记下窗口里显示的 6 位配对码
2. 平板/手机浏览器打开控制页面（`https://服务器IP:3000`，或管理面板顶部），填配对码连接
3. 连接成功后底栏变为电脑控制按钮

**触摸操作（平板/手机）**

| 操作 | 效果 |
|------|------|
| 轻点画面 | 在点击位置单击左键 |
| 单指滑动 | 移动鼠标指针 |
| 长按画面（约 0.6 秒） | 右键单击 |
| 双指上下滑 | 滚轮上下滚动 |
| 点「左键」后再滑动 | 按住左键拖拽（拖窗口、框选文字） |

**底栏按钮**

| 按钮 | 用途 |
|------|------|
| 左键 | 切换「按住左键」状态，配合滑动做拖拽，再点一次松开 |
| 右键 | 在鼠标当前位置右键单击 |
| 上滚 / 下滚 | 滚动一格 |
| 键盘 | 打开输入框并弹出软键盘，输入内容直接发送到电脑（支持中文） |
| Esc / Enter | 发送对应按键 |
| Ctrl / Alt | 切换修饰键，配合键盘输入可发 Ctrl+C、Ctrl+V 等组合键 |

用电脑浏览器控制时，鼠标移动、单击、右键、滚轮都是直接生效的。

### 页面结构

| 区块 | 用途 |
|------|------|
| 顶部 · 远程控制 | 填服务器地址 + 配对码，连接手机或电脑并操作 |
| 中部 · 服务器配置 | SSH 部署服务器、修改排队上限、查询日志 |
| 底部 · 输出 | 显示部署/日志结果 |

## 技术原理

### 屏幕捕获
`MediaProjection` API 捕获屏幕，`ImageReader` + `VirtualDisplay` 逐帧取图，压缩为 JPEG 后经 WebSocket 发送。

### 触摸注入
`AccessibilityService.dispatchGesture()` 模拟点击/滑动，`performGlobalAction()` 模拟系统按键，无需 Root。

### 通信与证书
- 被控端/控制端 → 服务器：WebSocket（WSS 加密）
- 中继服务器使用**自签名证书**，浏览器无法直接信任，因此管理面板内置了本地 WebSocket 代理：浏览器连 `ws://localhost:8899/ws`，由本机 Node 信任自签名证书后转发到 `wss://服务器IP:3000`，从而规避浏览器证书报错。

### 电脑端实现
- **截屏**：`screen-io.ps1` 用 GDI `StretchBlt` 一步完成「抓取整屏 + 缩放」，比 `CopyFromScreen` + `DrawImage` 快约 1.5 倍；先调用 `SetProcessDPIAware()` 保证高 DPI 屏幕下坐标与画面一致
- **键鼠注入**：`SetCursorPos` + `mouse_event` 控制鼠标，`keybd_event` 发按键，`SendInput`（UNICODE 模式）发文本，因此中文也能直接输入
- **进程协作**：`agent.js` 通过 stdin/stdout 与 `screen-io.ps1` 通信 —— stdout 输出 base64 帧，stdin 接收 JSON 指令，无需安装任何第三方依赖

### SSL 证书

为避免把真实服务器 IP 和证书提交到公开仓库，仓库内**不包含真实证书**，仅提供不含 IP 的占位模板（`relay-server/certs/server.crt.example`、`android-app/server_cert.crt.example`）。证书生成步骤见上文「快速开始 → 第二步：生成 SSL 证书」。

## 性能参数

| 参数 | 默认值 | 位置 |
|------|--------|------|
| 手机帧率 | 10 FPS | `ScreenCaptureService.kt` 的 `TARGET_FPS` |
| 手机 JPEG 质量 | 50 | `ScreenCaptureService.kt` 的 `JPEG_QUALITY` |
| 手机最大分辨率 | 1280px | `ScreenCaptureService.kt` 的 `MAX_DIMENSION` |
| 电脑帧率 | 15 FPS | `computer-agent/config.json` 的 `fps` |
| 电脑 JPEG 质量 | 50 | `computer-agent/config.json` 的 `quality` |
| 电脑最大宽度 | 1280px | `computer-agent/config.json` 的 `maxWidth` |
| 并发上限 | 100 路 | 管理面板部署时设置，或 `server-config.json` |

## 安全说明

- `server.key`（私钥）、`config.txt`（含真实 IP）、`computer-agent/config.json` 以及含真实 IP 的 `server.crt`/`server_cert.crt` 均已加入 `.gitignore`，仓库内只保留不含真实 IP 的 `.example` 模板，可安全公开
- 配对码一次性生成，断开后需重新连接
- 手机被控端每次连接需在手机上手动点「允许」
- **电脑被控端为自动接受**（无人值守场景不便手动确认），因此电脑端的 6 位配对码等同于密码，用完请关闭被控端窗口
- 一机一控：同一设备同时只允许一个控制端接入

## 限制说明

- 手机被控端仅支持 Android 8.0+（`dispatchGesture` 需 API 24+，`minSdk` 26）
- 手机被控端不支持 iOS
- 部分系统级界面（锁屏、权限弹窗）可能无法注入触摸
- Android 10+ 每次开始屏幕捕获需用户确认
- 电脑被控端仅支持 **Windows**（依赖 Win32 API + PowerShell）
- 电脑上以管理员权限运行的窗口（UAC 提权窗口、任务管理器等），普通权限的被控端无法向其注入操作，这是 Windows 安全机制限制
