<p align="center">
  <img src="https://raw.githubusercontent.com/RonnyJung2021/dsh-studio-for-jetbrains/main/assets/icon-512.png" alt="dsh-studio-for-jetbrains" width="96">
</p>

<h1 align="center">dsh-studio-for-jetbrains</h1>

<p align="center"><em>将 DeepSeek Harness（DSH）集成至 JetBrains IDE：编辑器中的文件与选区可直接转为会话引用，会话中的文件链接亦可定位回源码。</em></p>

<p align="center">
  <img src="https://img.shields.io/badge/version-0.1.4-blue" alt="version">
  <img src="https://img.shields.io/badge/IDE-%E2%89%A5%20262-8b5cf6" alt="IDE">
  <img src="https://img.shields.io/badge/platform-macOS%20%7C%20Windows%20%7C%20Linux-lightgrey" alt="platform">
  <img src="https://img.shields.io/badge/checks-307%20passing-brightgreen" alt="checks">
  <img src="https://img.shields.io/badge/license-Apache--2.0-blue" alt="license">
</p>

<p align="center">中文 | <a href="README.en.md">English</a></p>
<p align="center">
  <img src="https://raw.githubusercontent.com/RonnyJung2021/dsh-studio-for-jetbrains/main/assets/readme-hero.png" alt="在 IntelliJ IDEA 中打开的 DSH 面板">
</p>

## 功能

### 项目锁定

![工作区固定到当前 IDE 项目](https://raw.githubusercontent.com/RonnyJung2021/dsh-studio-for-jetbrains/main/assets/features/project-lock.jpg)

面板仅保留当前 IDE 项目的工作区，其余工作区及其会话整体隐藏；「添加工作区」与工作区切换器置灰，避免误切换至其他项目。

### 多个入口打开面板

![右侧工具窗栏的 DSH 图标与状态栏的 DSH-Studio](https://raw.githubusercontent.com/RonnyJung2021/dsh-studio-for-jetbrains/main/assets/features/panel-entry-points.jpg)

面板可从右侧工具窗栏的 DSH 图标、状态栏右下角的 **DSH-Studio** 以及 `DSH: Open Panel` 命令打开或聚焦；打开受信任项目时面板会自动出现。关闭页签仅隐藏面板，引擎继续运行，状态栏 `DSH-Studio` 可随时恢复。

### 项目树右键加入会话

![在项目树右键加入当前会话或新建会话](https://raw.githubusercontent.com/RonnyJung2021/dsh-studio-for-jetbrains/main/assets/features/explorer-add-to-chat.jpg)

在项目树右键，可 **Add to Chat** 加入当前会话，也可 **Add to New Chat** 直接新建会话并带入引用；文件与文件夹均支持，文件夹按整目录引用。同一批次中的重复项自动去除，未能加入的数量通过通知提示。

### 会话链接直达编辑器

![DSH 回答中的文件链接点击后在编辑器中打开](https://raw.githubusercontent.com/RonnyJung2021/dsh-studio-for-jetbrains/main/assets/features/chat-link-to-editor.jpg)

DSH 回答中的文件路径、引用条目与工具调用行均可点击，点击后在 IDE 中打开对应文件并定位至行列。宿主拒绝该请求时，回退至页面内置预览，并在控制台输出原因；外部链接默认先确认，再交由系统浏览器打开。

### 选区引用携带行号范围

![选中段落后右键加入，引用为 README.md:15-15](https://raw.githubusercontent.com/RonnyJung2021/dsh-studio-for-jetbrains/main/assets/features/selection-add-to-chat.jpg)

选中代码段或段落后再右键加入，引用会携带行号范围（如 `README.md:15-15`），仅将选中的内容带入上下文，比引用整个文件更聚焦。

### 编辑器右键加入会话

在编辑器正文或页签右键，选择 **dsh-studio: Add to Chat**，当前文件即作为引用条目加入会话输入框，无需复制路径或在窗口之间切换。

### 面板布局随需调整

![面板放置在编辑器下方](https://raw.githubusercontent.com/RonnyJung2021/dsh-studio-for-jetbrains/main/assets/features/panel-layout.jpg)

面板是标准编辑器页签，可置于编辑器下方、右侧或独立编辑器组，行为与 JetBrains 的分屏和拖动一致；调整布局不会中断引擎或会话。

### 共享引擎

多个 JetBrains 与 VS Code 窗口可共用同一引擎。默认数据目录为 `~/.dsh-studio`，先启动的窗口持有引擎，后启动的窗口接管使用；该目录与官方 DSH 的 `~/.dsh` 相互隔离。修改 `harnessHome` 可切换为独立模式。

### 环境自检

Node 或 DSH 未就绪时，面板展示配置引导卡片，列出检测结果与安装入口，并提供「重新检查」。`DSH: Run Doctor` 可输出逐项只读诊断结果。

### 统一安装包

产物为单个 jar，不含原生库与内置运行时，同一安装包适用于 macOS、Windows 与 Linux。

## 适用场景

- **日常编码**：在 JetBrains IDE 中完成代码修改，同时让 DSH 读取上下文、生成或调整代码。
- **选区引用**：将多段代码选区或整个文件加入会话，无需复制路径或在窗口之间切换。
- **长会话定位**：回答引用大量文件时，点击链接即可回到源码对应行。
- **跨 IDE 协作**：VS Code 与 JetBrains 并行使用，引用与会话保持一致。
- **多窗口并行**：同时打开多个项目窗口，共享同一引擎与会话状态。

## 快速开始

### 环境要求

| 项 | 要求 |
|---|---|
| IDE | IntelliJ IDEA 2026.2（build 262.x），需带 JCEF 的桌面版 |
| Node | ≥ 22.18 |
| DSH 引擎 | 0.2 线，验证版本 `0.2.2-rc.5`；0.3 及以上不受支持 |
| 工作区 | 需为受信任项目，未受信任时不激活 |

当前支持 macOS 13+（arm64 / x64）、Windows 10 1809+ 与 Windows 11（x64）、Linux x64（Ubuntu 22.04+，已在 WSLg 验证）；Windows 11 arm64 为尽力支持；Linux arm64 与 JetBrains Remote Development（Gateway）不受支持。

### 安装

```bash
# 从源码构建安装包
GRADLE_USER_HOME="$PWD/.gradle-user" ./gradlew buildPlugin
```

直接使用仓库 `artifacts/` 下的发行包亦可。随后在 **Settings › Plugins › ⚙ › Install Plugin from Disk…** 中选择 `dsh-studio-for-jetbrains-0.1.0.zip`，重启 IDE 后生效。

### 首次使用

1. 使用 IDE 打开受信任的项目目录。
2. 面板将自动打开并启动引擎；若依赖缺失，按「DSH 配置」卡片中的提示补齐 Node 22.18+ 与 `npm i -g @deepseek-ai/dsh@0.2.2-rc.5`。
3. 在编辑器、编辑器页签或项目树中右键选择 **Add to Chat**，将上下文加入会话。

### 卸载

在 **Settings › Plugins** 中卸载并重启 IDE。若需同时清除本地数据，请先停止引擎，再删除 `~/.dsh-studio`；该目录与 VS Code 版共用，删除前请确认另一端未在使用。

## 配置

| 项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| Node 可执行文件 | string | 空 | node 可执行文件路径；Windows 建议填写 `node.exe` 绝对路径，留空则依次查找 PATH 与登录 shell |
| DSH 入口 | string | 空 | `lib/bin.js` 路径，留空则自动扫描 |
| 引擎家目录 | string | 空 | 引擎数据目录，默认为 `~/.dsh-studio`，与 VS Code 版共用 |
| 日志级别 | enum | `info` | 日志级别：`error` / `warn` / `info` / `debug` |
| 打开外部链接前确认 | boolean | `true` | 打开外部链接前是否二次确认 |
| 界面语言 | enum | `auto` | `auto` / `en` / `zh-CN` |
| 发送匿名使用统计 | boolean | `true` | 匿名使用统计开关，关闭后立即停止采集并清空本地队列 |

前三项为路径配置，修改后需重启引擎方可生效。失败提示与日志中以 `dshStudio.nodePath` 等形式引用同一设置项。

## 命令

| 命令 | 说明 |
|---|---|
| `DSH: Open Panel` | 打开或聚焦 DSH 面板 |
| `dsh-studio: Add to Chat` | 将当前文件、文件夹或选区加入已有会话 |
| `dsh-studio: Add to New Chat` | 新建会话并带入当前上下文 |
| `DSH: Start Engine` | 启动引擎 |
| `DSH: Stop Engine` | 停止引擎并释放共享 |
| `DSH: Restart Engine` | 重启引擎并重新接管 |
| `DSH: Reload Panel` | 重新加载页面，不重启引擎 |
| `DSH: Open in Browser` | 使用系统浏览器打开同一会话，便于排查白屏 |
| `DSH: Show Logs` | 打开 `DshLog` 日志窗口 |
| `DSH: Run Doctor` | 输出平台、node 与引擎路径、数据目录、端口与进程号等只读诊断信息 |

界面语言为中文时，命令显示为「DSH：打开面板」等中文文本。

## 数据与隐私

本插件默认开启匿名使用统计，只上报数值与枚举，用于改进产品：

- **采集**：与插件运行相关的技术参数，包括随机生成后哈希的设备标识、版本与平台、事件枚举、Token 与耗时、哈希后的会话标识、`文件名:行:列` 形式的错误位置。
- **不采集**：任何与用户或项目相关的信息，包括代码、对话内容、文件路径、URL 全文、窗口标题、明文会话标识、账号与凭据。
- **关闭**：在 `Settings › DSH` 中关闭「发送匿名使用统计」，关闭后立即停止采集并清空队列。

字段清单由 `telemetry/contract.json` 定义。最后更新：2026-12-05。

## FAQ

**面板未自动打开，或打开后显示空白。**
面板仅在受信任的项目中激活。若已信任仍为空白，可通过 `DSH: Open in Browser` 在浏览器中打开同一会话：浏览器同样空白说明引擎异常，浏览器正常则问题位于面板侧。

**面板持续显示「正在启动」。**
先查看工具条最左侧的状态徽标，再尝试 `DSH: Restart Engine`。若仍无响应，执行 `DSH: Run Doctor`，检查 node 与引擎路径、端口及进程号是否符合预期。

**提示 Node 版本过低，或未检测到 DSH。**
本插件要求 Node ≥ 22.18、DSH 0.2 线。请将「Node 可执行文件」指向真实的 `node` 或 `node.exe`；指向 `.cmd`、`.bat` 或 `.ps1` 会直接报错。

**另一窗口提示「引擎记录不见了，请重启引擎」。**
Windows 下引擎归属于最初启动它的窗口，该窗口关闭时引擎随进程树退出。在另一侧执行 `DSH: Restart Engine` 即可接管。

**点击文件链接后未在 IDE 中打开。**
通常表示页面插件未应答，状态栏会显示「未响应」。可先执行 `DSH: Reload Panel`；若仍无效，请查看 `DshLog` 与 `DSH: Run Doctor` 的输出。

**首次安装后为什么需要重新登录 DSH？**
`~/.dsh-studio` 是独立的引擎目录，不会从官方 `~/.dsh` 复制凭据。

**如何关闭匿名统计？**
在 `Settings › DSH` 中取消勾选「发送匿名使用统计」，或关闭构建期上报端点；任一关闭即停止采集。

**如何彻底清理插件数据？**
先停止引擎，再删除 `~/.dsh-studio`。该目录与 VS Code 版共用，删除会同时影响两端。

## 许可证

本项目采用 [Apache License 2.0](LICENSE) 许可协议。

本项目为非官方社区项目，与 DeepSeek 无隶属关系，不代表 DeepSeek 官方立场。
