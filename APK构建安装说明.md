# 平板/手机安装 App 说明

## 方法一：用 Android Studio 构建（推荐，最靠谱）

### 第一步：安装 Android Studio

1. 下载：https://developer.android.com/studio
2. 安装时一路下一步，默认选项就行
3. 第一次打开会下载 SDK，等它下完

### 第二步：打开项目

1. 打开 Android Studio
2. 点 **Open an existing project**
3. 选择文件夹：`e:\code\ai solo\Remote control mobile phone software\android-app`
4. 等待右下角 Gradle 同步完成（进度条走完）

### 第三步：构建 APK

1. 顶部菜单 → **Build** → **Build Bundle(s) / APK(s)** → **Build APK(s)**
2. 等待构建完成（下方会有进度条）
3. 构建成功后会弹出提示，点 **locate** 就能找到 APK 文件

APK 文件位置：
```
android-app\app\build\outputs\apk\debug\app-debug.apk
```

> **构建报错 `Unsupported class file major version`？**
> 说明 Gradle 用的 JDK 版本太高（本项目 AGP 8.1.2 需要 **JDK 17**）。
> 打开 **File → Settings → Build, Execution, Deployment → Build Tools → Gradle**，
> 把 **Gradle JDK** 选成 **17**（列表里没有就点 `Download JDK` 下载 17），然后重新构建。

### 第四步：安装到平板

**方式 A：USB 连接安装**
1. 平板用数据线连电脑
2. 平板上开启「开发者选项」→ 打开「USB调试」
3. Android Studio 顶部选好你的平板设备
4. 点 ▶ Run 按钮，自动安装

**方式 B：发文件过去安装**
1. 把 `app-debug.apk` 发到平板上（微信/QQ/邮箱都行）
2. 平板上点开这个 APK 文件
3. 提示"未知来源" → 点允许 → 安装

---

## 方法二：用命令行构建（已配好环境时最快）

如果电脑上已有 JDK 17 和 Android SDK，直接在 `android-app` 目录下执行：

```bash
gradle assembleDebug
```

APK 同样生成在 `app/build/outputs/apk/debug/app-debug.apk`。

---

## 首次打开 App 需要做的设置

安装后第一次打开，按下面步骤配置：

### 1. 开启无障碍服务

1. 打开「远程控制」App
2. 点「开启无障碍服务」按钮
3. 系统设置里找到「远程控制」
4. 打开开关 → 确认开启

### 2. 填写服务器地址

在 App 的「服务器地址」栏填：
```
wss://你的阿里云公网IP:3000
```

比如：`wss://47.123.45.67:3000`

填好后 App 会自动保存，下次打开不用再填。

> 注意：前缀是 `wss://`（加密连接）。App 会校验服务器证书，因此在构建 APK 前，需先把服务器生成的 `server.crt` 内容放入 `android-app/app/src/main/res/raw/server_cert.crt`（把 `android-app/server_cert.crt.example` 复制过去并替换内容）。否则连接会因证书不匹配而失败。

---

## 每次使用流程

### 妈妈的平板上：
1. 打开「远程控制」App
2. 点「开始远程控制」
3. 弹框点「立即开始」
4. 把屏幕上的 6 位配对码告诉你

### 你的电脑上：
1. 双击 `启动管理面板.bat`（在 `e:\code\ai solo\Remote control mobile phone software\` 里，或运行 `open_controller.ps1`）
2. 输入配对码 → 点连接
3. 等妈妈在平板上点「允许」
4. 开始远程操作

### 用平板反过来控制电脑：
1. 电脑上双击 `computer-agent\启动电脑被控端.bat`，记下窗口里的 6 位配对码
2. 平板上打开 App，点 **控制其他设备**
3. 输入配对码 → 点「连接」
4. 连接成功后用手指操作电脑画面。平时画面上只有一个**悬浮球**，点它展开工具栏（右键 / 滚轮 / 键盘 / 快捷键 / 设置 / 断开），点画面任意位置收起

**轻点还是拖拽？** 不用选，自动判断：手指快速点一下就松开是单击，按住并移动就是拖拽窗口/框选，松手自动结束。

**觉得画面糊？** 展开工具栏 → 点齿轮 →「清晰度」选「高清」或「超清」，帧率也可以调高，改完立刻生效。

**接了鼠标键盘？** 平板通过蓝牙或 USB 接上鼠标键盘后可直接使用：鼠标按住左键拖动即拖拽，左右键、滚轮直接控制电脑，键盘可以直接打字，Ctrl+C、Alt+Tab 等组合键也支持。

---

## 常见问题

**Q: 安装时提示"风险应用"怎么办？**
A: 因为是自己打包的 APK，没有签名，系统会提示。点「仍要安装」或「允许本次安装」就行。

**Q: 平板上找不到"无障碍服务"在哪？**
A: 每个品牌位置不一样：
- 华为/荣耀：设置 → 智慧助手 → 无障碍
- 小米/红米：设置 → 更多设置 → 无障碍
- OPPO/vivo：设置 → 其他设置 → 无障碍
直接在设置里搜"无障碍"最快。

**Q: 服务器地址填什么？**
A: 填你阿里云服务器的公网IP，前缀是 `wss://`，后缀是 `:3000`。
比如你的IP是 47.123.45.67，就填 `wss://47.123.45.67:3000`
