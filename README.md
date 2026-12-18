# 远程控制（Remote Control）

一套自托管的跨设备远程控制方案：手机 / 平板 / 电脑之间互相远程控制，支持 **Android 被控端**、**Windows 电脑被控端**、**Android 控制端 App**、**网页控制端** 以及 **桌面管理面板（含一键部署）**。

- 低延迟 H.264 画面（电脑端 NVENC / x264 自动选择）
- 游戏模式：相对鼠标 + 按下即左键 + 虚拟按键 + 外接鼠标捕获
- 侧边栏式控制端 UI（默认收起为右下角小按钮，不遮挡画面）
- 自带中继服务器，6 位配对码连接，支持「永久链接」免配对码直连
- 管理面板集成远程控制、被控端启停、SSH 一键部署、日志查看

> 仓库内不包含任何真实服务器 IP、密码、私钥或证书；所有配置均用 `.example` 模板与占位符表示。

---

## 目录

1. [功能特性](#功能特性)
2. [系统架构](#系统架构)
3. [目录结构](#目录结构)
4. [环境要求](#环境要求)
5. [快速开始](#快速开始)
6. [使用说明](#使用说明)
7. [电脑被控端（computer-agent）](#电脑被控端computer-agent)
8. [Android App 实现细节](#android-app-实现细节)
9. [中继服务器](#中继服务器)
10. [通信协议概要](#通信协议概要)
11. [性能参数与调优](#性能参数与调优)
12. [构建与开发](#构建与开发)
13. [安全说明与脱敏规范](#安全说明与脱敏规范)
14. [常见问题排查](#常见问题排查)
15. [已知限制](#已知限制)

---

## 功能特性

- **Android 双向 App**：同一个 App 既能被别人控制（被控端），也能主动控制电脑或手机（控制端）。
- **电脑被控端**：Windows 下使用 DXGI `ddagrab` 抓屏 + `h264_nvenc`（失败回退 `gdigrab` + `libx264`），输出 H.264，不再逐帧等确认，拥塞时丢帧到关键帧恢复。
- **自动码率保护**：链路拥塞持续 2 秒自动降低码率（每次降到 45%，最低 6%），链路连续干净 15 秒后逐步回升；用户主动调整画质/码率时重置回设定值。
- **控制端 V3 侧边栏 UI**：石墨深灰 + 亮蓝配色；右侧竖排图标栏 + 300dp 滑出面板；默认收起为右下角 46dp 小按钮；整套 UI 以 1280dp 为基准随屏幕分辨率等比缩放。
- **游戏模式**：相对鼠标位移、按下即左键、拖动视角、双指滚轮、三区块虚拟键盘（实时按住/松开）、外接鼠标自动捕获。
- **预制快捷指令**：复制、粘贴、剪切、撤销、全选、保存、查找、刷新、切窗口、显示桌面、任务管理器、关闭窗口等 12 个组合键一键发送。
- **永久链接**：建立后生成 token，之后免配对码直连；支持「信任已链接设备」开关（默认开启）。
- **网页控制端 & 桌面控制端**：Electron 桌面端封装管理面板与网页控制端，切后台/最小化不断线。
- **中继服务器**：Node.js + `ws` + `express`，WSS 自签名证书；配对、排队、永久链接、出口背压保护；`/health` 健康检查。

---

## 系统架构

```
┌──────────────────────────────────────────────────────────────────────┐
│                    中继服务器 relay-server (端口 3000)                │
│                 Node.js + WebSocket(WSS) + Express                   │
│                                                                      │
│   ┌───────────────┐         WSS          ┌──────────────────────┐    │
│   │ Android 被控端 │ ←──────────────────→ │                      │    │
│   │ MediaProjection│    画面 / 触控指令    │                      │    │
│   └───────────────┘                      │      中继配对/转发     │    │
│   ┌───────────────┐                      │  （6 位配对码 / token）│    │
│   │ Windows 被控端 │ ←──────────────────→ │                      │    │
│   │ ffmpeg H.264   │  H.264 FLV / 键鼠指令 │                      │    │
│   └───────────────┘                      └──────────┬───────────┘    │
└─────────────────────────────────────────────────────┼────────────────┘
                                                      │ WSS
        ┌────────────────────────┬────────────────────┼──────────────────────┐
        │                        │                    │                      │
┌───────▼────────┐      ┌────────▼─────────┐   ┌──────▼─────────┐   ┌────────▼────────┐
│ Android 控制端 │      │ 网页控制端        │   │ 桌面控制端      │   │ 管理面板         │
│ App (V3 侧边栏) │      │ web-controller   │   │ Electron 封装   │   │ admin-server    │
│ MediaCodec 解码│      │ WebCodecs 解码   │   │ (同网页控制端)  │   │ 本地 8899 端口   │
└────────────────┘      └──────────────────┘   └────────────────┘   └─────────────────┘
```

### 数据流说明

1. **被控端**连接中继并注册角色 `device`，上报 6 位配对码与设备信息。
2. **控制端**用配对码（或永久链接 token）注册角色 `controller`；配对成功后中继双向转发 JSON 指令与二进制视频帧。
3. 控制端下发 `settings`（`maxWidth` / `quality` / `fps` / `bitrate`）后，电脑被控端按参数启动/重启 ffmpeg 编码；Android 被控端按参数调整屏幕采集。
4. 视频帧由中继按 WebSocket 连接缓冲情况转发；控制端显示时回报状态，用于状态条与排障。

---

## 目录结构

```
.
├── README.md                    本文档
├── APK构建安装说明.md            平板/手机安装 App 与首次配置说明
├── 首次部署服务器说明.md         阿里云服务器首次部署步骤
├── config.txt.example           服务器 IP 配置模板（复制为 config.txt 使用）
├── 启动管理面板.bat / 启动控制端.bat   启动桌面管理面板（Electron）
├── open_controller.ps1          传统方式启动管理面板本地服务（端口 8899）
│
├── admin/                       管理面板（控制 + 部署 + 日志）
│   ├── admin-server.js          本地 Node 服务（8899）：WS 代理、SSH 部署、启停电脑被控端
│   ├── admin.html               管理面板页面
│   └── package.json             ssh2、ws
│
├── relay-server/                中继服务器（部署到云服务器）
│   ├── server.js                配对、转发、永久链接、背压保护
│   ├── certs/                   证书目录（仅提交 .example 模板；真实证书本地生成）
│   ├── bindings.json            永久链接绑定数据（运行时生成，已忽略）
│   └── package.json             express、ws
│
├── computer-agent/              Windows 电脑被控端
│   ├── agent.js                 主程序：连接中继、ffmpeg 编码管线、自适应码率、键鼠指令转发
│   ├── h264.js                  FLV H.264 解析：按 FLV tag 拆帧为 Annex-B，关键帧补 SPS/PPS
│   ├── screen-io.ps1            抓屏/缩放/键鼠注入（由 agent.js 调用，纯 ASCII）
│   ├── config.json.example      可选配置模板（分辨率 / 质量 / 帧率 / 编码器 / 码率）
│   ├── package.json             ws
│   └── 启动电脑被控端.bat         一键启动
│
├── android-app/                 Android App（Kotlin，双向）
│   ├── app/src/main/java/com/remotecontrol/
│   │   ├── MainActivity.kt              首页：控制其他设备 / 开启被控端 / 信任已链接设备
│   │   ├── ControllerActivity.kt        控制端：画面、手势、游戏模式、侧边栏、设置、永久链接
│   │   ├── ControllerWebSocket.kt       控制端 WebSocket 重连与协议
│   │   ├── H264Decoder.kt               MediaCodec H.264 解码 + TextureView 渲染
│   │   ├── ScreenCaptureService.kt      被控端：MediaProjection 采集 + JPEG 发送
│   │   ├── RemoteAccessibilityService.kt 被控端：触摸/按键注入
│   │   ├── ControllerKeepAliveService.kt 控制端前台保活
│   │   ├── WebSocketManager.kt          被控端 WebSocket 管理
│   │   └── RemoteInputEditText.kt       输入法组词上屏支持
│   ├── app/src/main/res/        布局、图标、主题（V3 石墨深灰 + 亮蓝）
│   ├── server_cert.crt.example  证书模板（真实证书放 res/raw/server_cert.crt，已忽略）
│   └── app/build.gradle         AGP 8.1.2 / compileSdk 34 / minSdk 26 / Kotlin 1.9.10
│
├── web-controller/              网页控制端（浏览器访问中继 HTTPS 页面）
│   ├── index.html / app.js / style.css
│
├── desktop-controller/          Electron 桌面控制端（封装管理面板 + 网页控制端）
│   ├── main.js                  启动本地 admin-server 并打开窗口
│   └── package.json             electron ^33
│
└── ui-mockup/                   UI 设计预览稿
    ├── index.html               V1 预览（历史）
    ├── v2.html                  V2 预览（历史）
    └── v3.html                  V3 侧边栏版预览（当前 App 对应设计）
```

---

## 环境要求

| 组件 | 要求 |
|------|------|
| 云服务器 | 一台有公网 IP 的 Linux 服务器（阿里云轻量 / ECS、腾讯云等均可），开放 TCP 3000 端口，安装 Node.js 与 pm2 |
| 本地电脑 | Windows 10/11；安装 [Node.js](https://nodejs.org)（建议 18+） |
| 电脑被控端 | Windows；Node.js；系统需有可用的 `ffmpeg`（使用 NVENC 需要 NVIDIA 显卡驱动；无 NVENC 自动回退 libx264） |
| Android 构建 | Android Studio 或命令行 Gradle 8.2 + **JDK 17** + Android SDK 34 |
| 平板/手机 | Android 8.0+（minSdk 26） |

---

## 快速开始

### 第一步：配置服务器地址

复制 `config.txt.example` 为 `config.txt`，填入你的服务器公网 IP（该文件已在 `.gitignore` 中，不会被提交）：

```ini
SERVER_IP=你的服务器公网IP
```

例如：

```ini
SERVER_IP=47.123.45.67
```

`config.txt` 会被管理面板、电脑被控端读取；App 首页也可以手动填写 `wss://你的服务器IP:3000`。

### 第二步：生成本地自签名证书

中继使用自签名证书实现 WSS 加密。首次部署前在**本地**生成一对证书，放入 `relay-server/certs/`：

```bash
mkdir -p relay-server/certs
openssl req -x509 -newkey rsa:2048 -nodes \
  -keyout relay-server/certs/server.key \
  -out relay-server/certs/server.crt \
  -days 3650 \
  -subj "/CN=remote-control" \
  -addext "subjectAltName=IP:你的服务器公网IP,DNS:localhost"
```

把生成的 `relay-server/certs/server.crt` 复制到：

```
android-app/app/src/main/res/raw/server_cert.crt
```

> 仓库只包含不含真实 IP 的 `.example` 模板（`relay-server/certs/server.crt.example`、`android-app/server_cert.crt.example`）。
> 若证书缺失，服务器将退化为明文 HTTP，此时 App 与配置需把 `wss://` 改为 `ws://`。管理面板部署时会自动上传 `relay-server/certs/`。

### 第三步：部署中继服务器

**方式 A：管理面板一键部署（推荐）**

1. 双击 `启动管理面板.bat`（或运行 `open_controller.ps1` / `启动控制端.bat`），打开 `http://localhost:8899`
2. 在「服务器配置（部署）」填写：服务器 IP、SSH 端口（22）、用户名（root）、root 密码、并发上限（默认 100）
3. 点击「部署到服务器」，等待上传并重启完成（约 1 分钟）
4. 在浏览器访问 `https://你的服务器IP:3000/health` 验证返回 `{"status":"ok",...}`

部署会自动上传 `relay-server`、安装依赖、用 pm2 启动/重启 `relay` 进程并保存进程列表。

**方式 B：手动部署**

```bash
cd relay-server
npm install
pm2 start server.js --name relay
pm2 save
```

### 第四步：构建并安装 Android App

**Android Studio**

1. 用 Android Studio 打开 `android-app/` 文件夹，等待 Gradle 同步
2. 确认 Gradle JDK 为 **JDK 17**（AGP 8.1.2 要求）
3. Build → Build Bundle(s) / APK(s) → Build APK(s)
4. 把 `android-app/app/build/outputs/apk/debug/app-debug.apk` 安装到平板/手机

**命令行（已配置好 JDK 17 与 Gradle 8.2 时最快）**

```bash
cd android-app
gradle assembleDebug
```

更多细节（覆盖安装保留无障碍权限、首次开启无障碍/录屏权限等）见 [APK构建安装说明.md](APK构建安装说明.md)。

### 第五步：启动电脑被控端（可选）

1. 确认根目录 `config.txt` 已填 `SERVER_IP`
2. 双击 `computer-agent\启动电脑被控端.bat`
   - 首次运行自动 `npm install`
   - 以隐藏窗口启动 `node agent.js`
3. 日志 `computer-agent\agent.log` 会显示 6 位配对码与主机名

> 电脑被控端为**自动接受**连接，配对码等同密码，用完请关闭被控端。详见 [电脑被控端](#电脑被控端computer-agent)。

### 第六步：打开桌面管理面板

- `启动管理面板.bat` 或 `启动控制端.bat`：启动 Electron 桌面端（自动拉起本地 `admin-server`，打开管理面板 + 网页控制端，最小化/切后台不断线）
- `open_controller.ps1`：以最小化 Node 进程启动本地 `admin-server` 并用默认浏览器打开 `http://localhost:8899`

---

## 使用说明

### App 首页

- **控制其他设备**：填写服务器地址（如 `wss://你的服务器IP:3000`）→ 点「控制其他设备」进入连接页。
- **让别人远程控制这台设备**：先点「开启无障碍服务」授权，再点「开始远程控制」授权屏幕录制；开启后显示 6 位配对码。
- **信任已链接设备**：默认开启；已建立永久链接的设备再次连接时无需在被控端确认。

### 连接页

- **我的设备**：永久链接过的设备列表，点击「直连」即可连接；长按可解绑。
- **配对码**：输入对方 6 位配对码，点「连接」。
- 连接成功后自动进入控制页；断线会自动重连并保留会话。

### 控制页（V3 侧边栏版）

控制页采用「全屏画面 + 可展开右侧边栏」布局：

- **默认收起**：右下角仅显示一个 46dp 的圆角小按钮（滑块图标），不遮挡画面。
- 点小按钮 → 最右侧展开 54dp 竖排图标栏 + 300dp 面板。
- 再点当前图标、或点画面空白区域 → 收起回右下角小按钮。
- 顶部居中状态条：设备名 · 分辨率 · 实时 FPS · 码率（点击可收起/展开）。
- **分辨率自适应**：整套 UI 以 1280dp 长边为基准按屏幕分辨率等比缩放，面板宽、字体、间距、按键一起缩放。

**右侧图标栏（从上到下）**

| 图标 | 功能 |
|------|------|
| 操作 | 打开操作面板（默认展开的面板） |
| 键盘 | 打开打字键盘面板 |
| 快捷 | 打开快捷指令面板 |
| 显示 | 打开显示/外设面板（画质、帧率、码率、灵敏度、鼠标/系统按键） |
| 断开（底部红色） | 结束远程会话 |

**操作面板**

- 顶部琥珀色提示行：`连接安全 · 自动码率保护已开启`
- 大瓦片横排行（可横向滑动）：
  - 退出远程：结束会话
  - 键盘输入：打开键盘面板
  - 快捷指令：打开快捷指令面板
  - 游戏模式：点按直接切换游戏模式（开启时蓝色高亮，并自动收起侧边栏显示虚拟按键）
  - 显示设置：打开显示/外设面板
- 启用虚拟按键：游戏模式下是否显示底部虚拟键盘（默认开，保存于 `pc_virtual_keys`）
- 屏幕触控 / 鼠标指针 分段控件：与「游戏模式」联动（屏幕触控 = 普通模式；鼠标指针 = 游戏模式）
- 游戏模式开关（带说明）+ 鼠标灵敏度滑块（0.5x ~ 3.0x，步进 0.1x）
- 列表行：
  - 显示 → 显示/外设面板
  - 安全 → 申请永久链接
  - 外设 → 显示/外设面板（含鼠标/系统按键）
  - 更多 → 关于弹窗
- 系统快捷操作 → 快捷指令面板

**显示 / 外设面板**

- 当前参数摘要
- 清晰度：`流畅 1280` / `标清 1600` / `高清 1920` / `超清 2560` / `原画 3840`（默认高清 1920）
- 帧率：1 ~ 60 滑块（默认 30）
- 码率上限：`均衡 3M` / `清晰 6M` / `极清 10M` / `原画级 15M`（默认 6M）
- 外设：
  - 鼠标灵敏度（与操作面板同步）
  - 鼠标与系统按键：右键、上滚、下滚、Esc、Enter、Ctrl、Alt；连接 Android 设备时自动切换为 返回、主页、多任务
- 修改后立即下发给被控端，被控端自动重启编码（约 0.5 秒），不需要重连。

**键盘面板**

- 输入框直接打字（支持中文输入法，组合阶段不误发，上屏才发送）
- 发送 / 清空 / 收起 按钮
- 快捷按键：Esc、Tab、回车、退格、↑ ↓ ← →

**快捷指令面板**

- 2 列 × 6 行共 12 个预制组合键，点一下发送到电脑：
  复制 Ctrl+C、粘贴 Ctrl+V、剪切 Ctrl+X、撤销 Ctrl+Z、全选 Ctrl+A、保存 Ctrl+S、查找 Ctrl+F、刷新 F5、切窗口 Alt+Tab、显示桌面 Win+D、任务管理器 Ctrl+Shift+Esc、关闭窗口 Alt+F4。

### 触摸手势与键鼠

**电脑模式（鼠标键盘）**

| 操作 | 效果 |
|------|------|
| 轻点画面 | 左键单击 |
| 按住并拖动 | 拖拽（拖窗口、框选文字），松手结束 |
| 长按约 0.6 秒 | 右键单击 |
| 双指上下滑 | 滚轮滚动 |
| 外接鼠标 | 左键按住拖动即拖拽，右键、滚轮、移动均直接生效 |
| 外接键盘 | 直接打字、方向键、回车、Tab、F1~F12、Ctrl+C / Alt+Tab 等组合键 |

**手机模式**：轻点、滑动、长按分别对应点击/滑动/长按；底栏/外设中提供 返回、主页、多任务 系统导航键。

### 游戏模式

在「操作」面板打开「游戏模式」，或点「鼠标指针」分段，或点大瓦片「游戏模式」即可进入：

- **相对鼠标**：拖动是相对视角/鼠标位移，不再对应屏幕绝对坐标
- **按下即左键**：手指按下立即按下左键（零延迟），松手释放
- **双指**：滚轮，自动撤销左键
- **右键**：通过虚拟按键「右键」或外接鼠标右键
- **三区块虚拟键盘**：`移动`（W A S D）、`动作`（Shift / 空格 / Ctrl / Q E R F）、`鼠标 / 数字键`（左键 / 右键 / 1 2 3 4 / Esc / Tab）
  - 按住生效、松开释放；按下的键变蓝
  - 可在「操作」面板关闭「启用虚拟按键」隐藏整组键盘
- **外接鼠标捕获**：进入游戏模式时自动捕获外接鼠标（相对位移读取，指针不会撞到屏幕边缘）；按 Esc 或打开侧边栏面板释放
- 虚拟键盘避让右下角小按钮；打开侧边栏时虚拟键盘自动隐藏并释放鼠标捕获

### 打字与输入法

- 控制端输入框与隐藏输入框都支持中文输入法组词，只有上屏文本会发送到被控端
- 无需先打开键盘面板，外接物理键盘也可以直接打字（自动落到常驻隐藏输入框）
- 电脑端文本注入使用 `SendInput`（UNICODE），中文也可直接输入

### 永久链接

1. 先用配对码连接成功
2. 打开侧边栏「操作」→ 点列表行「安全」
3. 被控端弹出「永久链接申请」，点同意（电脑端弹 Windows 确认框）
4. 回到连接页，「我的设备」中会多出该设备卡片，以后点击直接连、免配对码

说明：

- 申请到确认期间双方暂停操作（服务端丢弃指令），60 秒未处理自动取消
- 解除：长按设备卡片解绑
- 被控手机首页「信任已链接设备」开关（默认开）：已链接控制端再次连接免确认；关闭则每次都要同意

### 网页控制端 & 管理面板

- **管理面板（http://localhost:8899）**
  - 顶部「远程控制」：服务器地址 + 配对码连接设备（内置本地 WebSocket 代理，自动信任自签名证书）
  - 「被控端」：启动/停止电脑被控端，显示状态与日志
  - 「服务器配置（部署）」：SSH 上传 `relay-server`、安装依赖、pm2 重启、修改并发上限、查看服务器日志
  - 「输出」：部署/日志结果
- **网页控制端（https://服务器IP:3000）**：手机/电脑浏览器直接控制被控设备，自动识别电脑/手机模式
  - 触摸：轻点单击、单指移动、长按右键、双指滚轮、左键拖拽
  - 底栏：左键、右键、上滚、下滚、键盘、Esc / Enter、Ctrl / Alt；电脑模式鼠标直接控制
- **桌面控制端（Electron）**：`启动控制端.bat`，切后台/最小化不断线

---

## 电脑被控端（computer-agent）

### 编码管线

1. `agent.js` 连接中继并注册设备；收到控制端 `settings`（`maxWidth` / `quality` / `fps` / `bitrate`）后计算编码参数
2. 启动 `ffmpeg`：
   - 抓屏优先 DXGI `ddagrab`；若启动失败或 4 秒内无帧，自动回退 `gdigrab`
   - 编码优先 `h264_nvenc`（NVIDIA 硬件编码）；报错/不可用时回退 `libx264`
   - 输出格式 `-f flv`，stdout 管道交给 `h264.js` 的 `createH264FlvParser` 逐 tag 解析为 Annex-B 帧
   - 关键帧自动前置 SPS/PPS，WebSocket 发送为二进制帧；GOP 约 1.5 秒
3. 不逐帧 ACK 等待：实时直发；拥塞导致 `ws.bufferedAmount` 超限时丢帧直到下一个关键帧恢复
4. **自适应码率保护**：
   - 发送缓冲持续超过阈值达 2 秒 → 降低码率比例（每次 ×0.45，最低 6%）
   - 发送缓冲连续干净 15 秒 → 逐步回升至用户设定
   - 用户主动修改画质/码率 → 重置比例为 100%
5. **单实例锁**：监听本机 `127.0.0.1:47321`，重复启动会自动退出并写日志提示

### 画质换算（与 Android 控制端一致）

```
qualityLevel:
  maxWidth <= 1280 → 55
  maxWidth <= 1600 → 62
  maxWidth <= 1920 → 70
  maxWidth <= 2560 → 76
  否则（如 3840 原画）→ 82

factor = 0.5 + (qualityLevel - 40) / 100        // 例如 q=82 → 0.92
目标码率 kbps = round(bitrateKbps × factor)      // 如 6000 × 0.92 = 5520
```

### 配置项

根目录 `config.txt`：`SERVER_IP=你的服务器公网IP`

`computer-agent/config.json`（可选，模板见 `config.json.example`）：

| 字段 | 默认 | 说明 |
|------|------|------|
| `server` | 空 | 留空则读取根目录 `config.txt` 拼接 `wss://SERVER_IP:3000`；也可直接写完整 `wss://` 地址 |
| `code` | 空 | 固定 6 位配对码；留空则每次随机生成（想保持平板免重填可固定） |
| `maxWidth` | 1280 | 推流最大宽度（控制端 `settings` 可覆盖） |
| `quality` | 50 | 质量档位（控制端 `settings` 覆盖） |
| `fps` | 15 | 帧率上限（控制端可设 1~60） |
| `encoder` | `h264` | 编码模式 |
| `bitrate` | 6000 | 默认码率上限 kbps |

> 修改 `config.json` 后重启电脑被控端生效。日志位于 `computer-agent/agent.log`（已忽略提交）。

---

## Android App 实现细节

### 两个角色

- **被控端**
  - 屏幕采集：`MediaProjection` + `ImageReader` + `VirtualDisplay`，JPEG 帧发送（`ScreenCaptureService.kt`）
  - 操作注入：`AccessibilityService.dispatchGesture()` / `performGlobalAction()`，无需 Root（`RemoteAccessibilityService.kt`）
  - 首页展示配对码与状态；支持后台保活（首次开启会请求忽略电池优化，请点允许）
- **控制端**
  - WebSocket 自动重连（`ControllerWebSocket.kt`），支持配对码、恢复会话、永久链接 token
  - 电脑 H.264 画面：`MediaCodec` 硬件解码 → `TextureView` GPU 渲染（`H264Decoder.kt`）
  - 兼容被控图片帧（`ImageView`）
  - 游戏模式、侧边栏、快捷指令、键盘面板、双灵敏度滑块同步、虚拟按键偏好
  - 前台保活服务 `ControllerKeepAliveService`

### 主要偏好键

| 键 | 说明 |
|----|------|
| `pc_quality_width` | 清晰度宽度（1280 / 1600 / 1920 / 2560 / 3840） |
| `pc_quality_fps` | 帧率（1~60，默认 30；旧版 ≤10 会一次性迁移为 30） |
| `pc_bitrate` | 码率上限（3000 / 6000 / 10000 / 15000） |
| `pc_game_mode` | 游戏模式开关 |
| `pc_virtual_keys` | 游戏模式虚拟按键显示开关（默认 true） |
| `game_mouse_sens` | 游戏鼠标灵敏度（0.5~3.0） |
| `link_devices` | 永久链接设备列表 |
| `gesture_tip_dismissed` | 手势提示是否已关闭 |

### UI 规范（V3）

- 配色：石墨底 `#18181B` / 卡片 `#2A2A2F` / 侧栏卡片 `#38383E` / 主色蓝 `#3B7DFF` / 危险红 `#F05A54` / 琥珀提示 `#E8A23D`
- 线性图标 1.8px 描边；圆角 9~16dp；扁平卡片
- 控制页结构：全屏画面 + 右下角折叠小按钮（`rail_handle`）+ 展开时的 54dp 图标栏（`rail`）+ 300dp 侧边面板（`operation_panel` / `display_panel` / `keyboard_panel` / `shortcuts_panel`）
- 两个 Activity 都在 `attachBaseContext` 中按屏幕长边 1280dp 基准缩放 density
- 改 UI 时请同步先更新 `ui-mockup/v3.html` 预览稿，并同时核对首页 + 连接页 + 控制页 + 各侧边面板 + 游戏模式

---

## 中继服务器

`relay-server/server.js`：

- 监听 `0.0.0.0:3000`（HTTPS/WSS 自签名证书；证书缺失时退化为 HTTP/WS）
- 同时提供网页控制端静态页面与 WebSocket 入口
- **健康检查**：`GET /health` 返回 `{"status":"ok","sessions":N,"active":N,"maxConcurrent":100,"waiting":N}`
- **配对**：设备注册 6 位随机配对码；控制端用配对码或永久链接 token 连接；一机一控（新控制端会替换旧控制端会话）
- **排队**：活跃连接数达到 `maxConcurrent` 时进入等待（默认 100，可通过部署面板修改 `server-config.json`）
- **永久链接**：持久化到 `bindings.json`（运行时生成、已忽略）
- **出口背压保护**：
  - 服务器 → 控制端发送缓冲超过高水位（256KB）时丢弃视频帧直到关键帧
  - 必须等缓冲排空到低水位（<64KB）才重新放行关键帧，避免 4K 大关键帧把队列越滚越大
  - 控制端接收严重滞后（>16MB）直接断开释放内存，防止拖垮 2G 服务器
- **重启注意**：修改 `server.js` 后需在管理面板重新部署（或 SSH 后 `pm2 restart relay`）；重启期间已连接会话断开，客户端会自动重连

---

## 通信协议概要

传输：WebSocket（WSS）。JSON 文本消息用于控制和信令，二进制消息用于视频帧。

**注册阶段**

- 被控端：`register`（`role: "device"`、配对码、设备名、deviceId、平台信息）
- 控制端：`register`（`role: "controller"`、配对码 / `linkToken`、controllerId、名称）
- 服务端返回：配对结果（`paired` / `waiting_confirmation` / `waiting_for_device`）、`resumeToken` 等

**连接确认（首次配对 / 需要确认时）**

1. 控制端请求连接 → 被控端收到确认请求（电脑被控端自动确认；手机需用户点允许）
2. 被控端确认 → 双方收到已配对通知；新的控制端接入会通知旧控制端被替换

**会话中指令（JSON）**

- `settings`：`maxWidth`、`quality`、`fps`、`bitrate`（控制端下发画质参数）
- `video_config`：被控端回报编码参数（宽高、帧率、实际码率）
- 鼠标：移动（绝对/相对）、左键/右键按下与抬起、点击、滚轮
- 键盘：按键按下/抬起（VK 码）、组合键、文本输入（含中文）
- 手机导航：返回 / 主页 / 多任务
- 控制端状态回报（用于状态条、FPS 显示）
- 心跳：`ping` / `pong`
- 永久链接：申请、同意、取消、解绑；`controller_disconnected` 等事件通知

**视频帧（二进制）**

- 电脑端：H.264 Annex-B 帧（FLV tag 解析后发出，关键帧带 SPS/PPS）
- Android 被控端：JPEG 帧（兼容路径）

> 具体字段以 `relay-server/server.js`、`computer-agent/agent.js`、`android-app` 源码为准。

---

## 性能参数与调优

| 参数 | 默认值 | 位置 |
|------|--------|------|
| Android 被控端采集帧率 | 10 FPS | `ScreenCaptureService.kt` 的 `TARGET_FPS` |
| Android 被控端 JPEG 质量 | 50 | `ScreenCaptureService.kt` 的 `JPEG_QUALITY` |
| Android 被控端最大分辨率 | 1280px | `ScreenCaptureService.kt` 的 `MAX_DIMENSION` |
| 电脑被控端默认帧率 | 15 FPS（控制端可设 1~60，默认 30） | `config.json` / App 设置 |
| 电脑被控端默认码率 | 6000 kbps（档位 3000/6000/10000/15000） | `config.json` / App 设置 |
| 电脑被控端默认最大宽度 | 1280px（控制端档位至 3840） | `config.json` / App 设置 |
| 编码 GOP | 约 1.5 秒 | `agent.js` ffmpeg 参数 |
| 自适应降码率 | 拥塞 2 秒 → ×0.45，最低 6%；干净 15 秒回升 | `agent.js` |
| 中继出口高/低水位 | 256KB 丢弃 / 64KB 恢复关键帧 | `relay-server/server.js` |
| 中继出口断开阈值 | 16MB | `relay-server/server.js` |
| 并发上限 | 100 路 | 部署时设置 / `server-config.json` |

### 带宽建议

| 控制端清晰度 | 推荐码率 | 适用网络 |
|--------------|----------|----------|
| 流畅 1280 / 标清 1600 | 3 Mbps（均衡） | 手机热点 / 弱网 |
| 高清 1920 | 6 Mbps（清晰，默认） | 家庭宽带 / 5G，1080p 推荐 |
| 超清 2560 / 原画 3840 | 10~15 Mbps（极清 / 原画级） | 高速稳定宽带，4K 需 ~14Mbps 以上 |

- 4K@30fps 原画对上行和 Wi-Fi 稳定性要求高；若线路抖动，自动降码率会先保流畅，链路恢复后自动回升。
- 想要最稳的日常档位：**高清 1920 + 30fps + 清晰 6M**。
- 游戏模式对延迟敏感，建议 30fps 起步、需要更高跟随再升 60fps。

---

## 构建与开发

### Android

- AGP 8.1.2、Gradle 8.2、Kotlin 1.9.10、JDK 17
- `compileSdk 34` / `minSdk 26` / `targetSdk 34`
- 依赖：androidx core-ktx 1.12、appcompat 1.6.1、material 1.11、okhttp 4.12
- 构建：`cd android-app && gradle assembleDebug`（或 Android Studio）
- 产物：`android-app/app/build/outputs/apk/debug/app-debug.apk`

### Node 组件

- `relay-server`：`npm install` → `node server.js`（或 pm2）
- `admin`：`npm install` → `node admin-server.js`（监听 8899）
- `computer-agent`：`npm install`（依赖 `ws`）→ `node agent.js`
- `desktop-controller`：`npm install`（Electron 33，`.npmrc` 配置 npmmirror 镜像）→ 启动

### UI 预览稿

`ui-mockup/v3.html` 是当前 App 控制端对应的 V3 侧边栏设计稿（深色石墨 + 亮蓝），可直接浏览器打开查看；首页、连接页、控制页、操作/显示/键盘/快捷面板、游戏模式均有示意。修改 UI 前建议先更新该预览稿确认。

### 约定与注意事项

- `.bat` 与 `computer-agent/screen-io.ps1` 必须使用纯 ASCII，避免 Windows PowerShell / cmd 编码问题
- 电脑被控端修改后需重启被控端生效；中继修改后需重新部署
- 当前项目未内置自动化测试套件；改动后请至少完成：Node 语法检查（`node --check`）、Android 构建、关键流程手工验证

---

## 安全说明与脱敏规范

- **不要提交**：真实服务器 IP（`config.txt`）、SSH 密码、`computer-agent/config.json`、`agent.log`、`relay-server/bindings.json`、证书私钥 `server.key`、真实 `server.crt` / `res/raw/server_cert.crt`、`android-app/local.properties`。以上均在 `.gitignore` 中。
- 推送公开仓库前请全局搜索敏感字面量（IP、主机名、密码、token、本地用户名），预览稿/文档示例统一使用占位符（如 `wss://你的服务器IP:3000`、`47.123.45.67`、`your-server.example.com`）。
- **电脑被控端自动接受连接**：6 位配对码等同于密码，请仅在需要时开启，用完关闭；不要把配对码公开。
- 手机被控端每次连接需要手动点「允许」；建议保留「信任已链接设备」关闭（如对安全要求高）。
- 自签名证书仅用于个人自托管；公网环境建议：SSH 使用密钥登录并禁用密码登录、限制安全组端口来源、定期更换 root 密码。
- 中继仅转发数据，不保存画面；永久链接 token 存在服务器 `bindings.json`。

---

## 常见问题排查

### 画面卡顿 / 掉帧，但本机网络“看着正常”

1. 先看电脑被控端 `computer-agent/agent.log`：`实际发送 X Mbps（N 帧，丢 M 帧，控制端显示 K 帧），缓冲 ...KB`
   - 正常：码率接近目标值、丢帧 0、缓冲几十 KB 以内
   - 链路丢包：实际发送骤降（如 1Mbps）、丢帧很多、缓冲偶发升高，且日志可能出现 `[画质] 链路恢复，自动提高码率` / 服务器 `连接已断开（码 1006）`
2. 分段测网络：分别 ping 云服务器公网 IP、本地网关、公共 DNS（如 `223.5.5.5`）
   - 只有云服务器 IP 丢包（20%~30%）而网关/公共 DNS 0 丢包 → 运营商到该服务器的线路丢包，不是 App 或服务器资源问题
   - 可重启路由/光猫、改有线、换服务器地域，或临时降低清晰度/码率等待线路恢复
3. 检查服务器资源：CPU、内存、带宽峰值是否被同服务器其他程序占用

### 画面模糊

- 触发自动码率保护时码率会降到链路可承受值（最低 6%），4K 下会明显变糊；链路恢复 15 秒后自动回升
- 也可在「显示」面板手动降低清晰度（如 1080p）或帧率，获取更清晰的静态画面

### 连不上 / 一直等待

- 确认服务器安全组 + 系统防火墙已放行 TCP 3000
- 确认 `wss://服务器IP:3000` 地址与端口正确（证书存在用 `wss`，无证书退化为 `ws`）
- 确认 App 安装前已把服务器证书放到 `res/raw/server_cert.crt`（否则 TLS 校验失败）
- 浏览器访问 `https://服务器IP:3000/health` 是否返回 `status: ok`
- 管理面板部署日志 / `pm2 status` 查看 `relay` 是否 online

### 被控端重复启动

- 电脑被控端有单实例锁（`127.0.0.1:47321`），重复启动会自动退出
- 管理面板若同时拉起两个，旧进程退出回调已修复；如仍异常，在管理面板停止再启动

### 电脑已锁屏

- 锁屏属于 Windows 安全桌面，任何远程软件都无法操作；被控端会显示「电脑已锁屏」，需到电脑前解锁
- 被控期间被控端会阻止系统自动息屏

### App 覆盖安装后权限丢失？

- 用 `adb install -r` 或直接覆盖安装（**不要先卸载**）可保留无障碍等权限

### 游戏模式下外接鼠标指针受限

- 游戏模式会自动捕获外接鼠标（相对位移）；按 Esc 或打开侧边栏释放捕获
- 关闭「启用虚拟按键」可隐藏底部虚拟键盘

### 输入问题

- 中文输入法：使用键盘面板输入，组词阶段不会误发，上屏文字才发到电脑
- 外接物理键盘：即使没打开键盘面板也可直接打字（走隐藏输入框）
- 单键无反应：检查是否被修饰键（Ctrl/Alt）按住状态影响，或被控端权限不足（UAC 提权窗口无法注入）

---

## 已知限制

- Android 被控端仅支持 Android 8.0+（`dispatchGesture` 需 API 24+，minSdk 26），不支持 iOS
- 部分系统级界面（锁屏、权限弹窗）可能无法注入触摸；Android 10+ 每次开始屏幕捕获需用户确认
- 电脑被控端仅支持 Windows（依赖 DXGI/GDI、Win32 键鼠注入、PowerShell、ffmpeg）
- 以管理员权限运行的窗口（UAC 提权窗口、任务管理器等），普通权限的被控端无法向其注入操作，属 Windows 安全机制限制
- 自签名证书需要手动分发到 App 资源；浏览器端通过管理面板本地代理规避证书告警
- 公网自托管请自行评估安全风险，建议仅个人/家庭内部使用

---

## 免责声明

本项目供个人学习与家庭互助场景自托管使用。请遵守当地法律法规，仅在获得设备所有者明确授权的情况下使用远程控制功能，不得用于未经授权的访问或监控。
