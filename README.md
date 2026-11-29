![SoloPi：开源移动端自动化测试与安全执行平台](readme-assets/solopi-readme-hero.png)

<p align="center">
  <a href="https://www.solopi.cn/">官方网站</a> ·
  <a href="#solopiharness">SoloPiHarness</a> ·
  <a href="#实机演示">实机演示</a> ·
  <a href="https://github.com/alipay/SoloPi/releases/latest">经典 Android APK</a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="README_eng.md">English</a>
</p>

<p align="center">
  <a href="https://github.com/alipay/SoloPi"><img src="https://img.shields.io/github/stars/alipay/SoloPi.svg" alt="GitHub stars" /></a>
  <a href="https://github.com/alipay/SoloPi/releases/latest"><img src="https://img.shields.io/github/v/release/alipay/SoloPi" alt="Latest release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/alipay/SoloPi.svg" alt="License" /></a>
</p>

SoloPi 是一个开源移动端自动化项目。SoloPiHarness 把对话、手机操作和自动记忆带到 Android 设备上。SoloPi Desktop、经典 Android App 和 Skill / Harness 提供录制回放、性能诊断和可复核的真机测试。

> 6.3k+ GitHub Stars · [历史 Java Trending 日榜最高第 2，曾连续 6 天上榜](https://github.com/frodeaa/github_trending_archive/tree/master/archive/2019-07)
>
> SoloPi Harness 获第四届开放原子大赛「2026 开源行业解决方案创新赛」[开源基础软件与解决方案赛道三等奖](https://www.oschina.net/oa2026/winners)。

## SoloPiHarness

**SoloPiHarness 2.0.0** 是运行在 Android 手机上的个人智能体（Personal Agent）。从对话框交代任务，也可以在设置中为不同的应用和联系人配置自动回复、聊天归档和知识库。

| 能力 | 使用方式 |
| --- | --- |
| 对话与模型 | 在「设置 → 模型配置」选择 Qwen、DeepSeek、Kimi、Gemini 等预设服务商，或填写自定义接口和模型。 |
| 副屏与悬浮窗 | 在「设置 → 显示」开启副屏操控和悬浮预览。任务运行时可查看进度和副屏画面，需要亲自操作时可接管。 |
| 按联系人回复与归档 | 在「设置 → Agent 配置 → 通讯应用」按名称或包名查找已安装的微信、钉钉等应用。每个智能体可绑定多个私聊联系人，分别设置是否归档、是否自动回复及回复要求。开启归档后，设备能识别的新消息会存入该智能体的本机知识库。 |
| 自动记忆 | 在「设置 → 记忆管理」开启「使用记忆」和「自动记住我说过的事」。聊天完成后，SoloPi 用所选模型从本轮对话提取长期信息，供后续对话使用。记忆可以查看、编辑或删除。 |

微信副屏自动回复已完成真机收发验证。其他应用的归档与回复可用性取决于应用版本、通知内容、会话识别和回复通道。开启外部模型回复时，相关消息和检索到的上下文会交给所配置的模型处理。

### 实机演示

视频展示微信副屏操作、联系人自动回复、聊天归档、自动记忆、录制回放和性能测试。横竖屏均为 **1 分 38 秒**，旁白为 1.6 倍速。

[观看横屏 MP4](readme-assets/solopi-harness/demo-landscape.mp4) · [观看竖屏 MP4](readme-assets/solopi-harness/demo-portrait.mp4)

| 微信副屏悬浮窗 | 联系人回复设置 | 录屏历史 | 性能趋势图 |
| --- | --- | --- | --- |
| <img src="readme-assets/solopi-harness/wechat-task.webp" alt="悬浮窗预览微信副屏" width="160" /> | <img src="readme-assets/solopi-harness/contact-rules.webp" alt="微信联系人回复设置" width="160" /> | <img src="readme-assets/solopi-harness/record-history.webp" alt="查看和导出录屏的实机界面" width="160" /> | <img src="readme-assets/solopi-harness/performance-chart.webp" alt="内存性能趋势图" width="160" /> |

### 构建与初次使用

源码位于 [`solopi-harness-apk/`](solopi-harness-apk/)。APK 支持 Android 8.0 及以上系统的 `arm64-v8a` 和 `x86_64` 设备。界面提供简体中文、繁体中文和英语，可跟随系统语言。

准备 JDK 17、Android SDK 36、NDK `28.2.13676358` 和 CMake `3.22.1`，在仓库根目录运行：

```bash
./solopi-harness-apk/gradlew -p solopi-harness-apk :app:assembleDebug
adb install -r solopi-harness-apk/app/build/outputs/apk/debug/SoloPiHarness.apk
```

首次打开应用后，在「设置 → 模型配置」添加自己的模型配置。副屏操控需要 Android 14 及以上、本机 ADB 和无障碍服务。查看悬浮预览需要悬浮窗权限，接收聊天通知需要通知读取权限。

## 三种使用方式

| | Desktop | Skill / Harness | Android App |
| --- | --- | --- | --- |
| **适合** | 图形化设备操作与用例管理 | Agent、CLI 与自动化集成 | 手机端对话、自动化与性能诊断 |
| **能力** | 页面检查、节点选择、录制、回放、报告 | 动作约束、执行复核、固定验收、结构化产物 | 个人智能体、设备执行、录制回放和性能工具 |
| **入口** | [`solopi-desktop/`](solopi-desktop/README.md) | [`solopi-skill/`](solopi-skill/SKILL.md) | [SoloPiHarness](#solopiharness) · [经典 Android App](solopi-app/README.md) |

三者可以独立使用，也可以组合成完整链路：Desktop 提供工作台，Skill 约束 Agent 的使用方式，Harness 负责任务编排与验收，Android App 在设备侧采集和执行。

## 为什么使用 SoloPi

- **真实设备，低接入成本**：直接观察和操作移动应用，目标应用通常无需集成 SoloPi SDK。
- **从录制到复现**：记录页面节点、操作和检查条件，用固定用例重复验证真实流程。
- **让 Agent 在边界内执行**：提交动作前复核当前页面和目标，页面变化时避免继续执行已经失效的旧动作。
- **完成动作不等于测试通过**：使用预先定义的检查点读取业务状态，独立给出 `passed`、`failed` 或 `not_tested`。
- **证据随运行保存**：保留截图、日志、动作回执和结构化报告，便于定位与复核。

## 快速开始

### 1. 查看内置工作流

在仓库根目录运行。这个命令不需要连接设备，也不会操作应用：

```bash
./solopi-skill/scripts/solopi-ai --pretty workflow-list
```

### 2. 检查 Android 设备

设备已开启 USB 调试并完成授权后：

```bash
adb devices -l

./solopi-skill/scripts/solopi-ai \
  --serial <设备序列号> \
  --pretty doctor
```

### 3. 启动 Desktop

需要 Node.js、npm、Python 3.9+ 和相应平台的设备工具。Desktop 文档使用 Node.js 22.14.0 验证。

```bash
cd solopi-desktop
npm ci
npm run dev
```

首次连接、录制与回放步骤见 [Desktop 使用说明](solopi-desktop/README.md)和[三端设备控制指南](solopi-desktop/docs/THREE_PLATFORM_CONTROL.md)。

### 4. 运行一个准备好的工作流

仓库提供需要特定应用、账号和初始页面的只读示例。确认环境符合模板要求后运行：

```bash
./solopi-skill/scripts/solopi-ai \
  --serial <设备序列号> \
  --pretty workflow-run \
  --template alipay-more-services
```

运行结束后，根据输出中的 `artifacts` 查看本次运行报告。模板不是通用冒烟用例；应用版本、账号状态或初始页面不符合要求时，应先调整环境或编写自己的用例。

## 工作方式

```text
Desktop / Agent / CLI
          │
          ▼
  Skill + Harness
  计划、会话、动作约束与证据
          │
          ▼
Android SoloPi / iOS WDA / NEXT 驱动
          │
          ▼
观察页面 → 提交前复核 → 执行动作
          │
          ▼
固定检查点 → 独立结果判定
```

Harness 把“动作是否执行”和“业务是否正确”分开处理：

- `passed`：必需检查点和清理条件通过。
- `failed`：已确认结果不符合预期。
- `not_tested`：证据不足，无法可靠判定。

动作结果不确定时，请先检查执行记录和设备状态，再决定是否重试。测试结果由检查点及其证据判定。

## 平台与成熟度

| 能力 | 状态 | 当前范围 |
| --- | --- | --- |
| SoloPiHarness Android 个人智能体 | **2.0.0** | 对话、多模型配置、自动记忆、通讯规则、聊天归档和副屏操控。微信副屏自动回复已真机验证。 |
| 经典 Android App 录制回放与性能工具 | **核心能力** | 支持范围取决于系统、设备、目标应用和权限 |
| Desktop 控制 Android | **Beta** | 已验证页面检查、录制回放及特定真实 App 流程 |
| Skill / Harness 安全执行 | **Beta** | 已验证受控任务中的动作复核、固定验收与证据产物 |
| iOS / WebDriverAgent | **实验能力** | 已验证原生测试应用与特定真实 App 只读流程 |
| HarmonyOS NEXT / HDC | **实验能力** | 当前以模拟器上的受控原生应用流程为限 |
| 经典工具链后台屏幕、Laya、视觉辅助 | **研究原型** | 默认关闭或需要额外环境，使用前请查阅对应模块的配置说明 |

三端共用部分控制入口和结果语义，具体功能支持因平台而异。Android 性能插件、录屏等能力的支持范围，请以各平台文档为准。

Harness 的拦截效果取决于动作约束、页面信息和运行环境，接入新场景时需验证。配置前提与限制见[三端设备控制指南](solopi-desktop/docs/THREE_PLATFORM_CONTROL.md)和[原生回归指南](solopi-skill/references/native-regression-guide.md)。

## Android 经典功能

### 录制回放

![Android 录制回放示例](solopi-app/assets/replay.gif)

### 性能工具

![Android 性能工具示例](solopi-app/assets/performance.gif)

## 构建与测试

构建 [SoloPiHarness](#构建与初次使用) 或按下列命令构建经典 Android 调试包。

```bash
./solopi-app/gradlew -p solopi-app :portal:assembleDebug
adb install -r solopi-app/portal/build/outputs/apk/debug/portal-debug.apk
```

运行 Harness 单元测试：

```bash
python3 -m unittest discover -s solopi-skill/scripts/harness/tests -v
```

若设备上已有不同签名的 SoloPi，覆盖安装会失败。首次启动和辅助功能等系统授权需要在设备上完成。Android 单元测试、Desktop 打包及更多开发命令见各模块 README。

## 文档

- [SoloPiHarness 构建与初次使用](#构建与初次使用)
- [经典 Android 使用与功能说明](solopi-app/README.md)
- [Desktop 使用说明](solopi-desktop/README.md)
- [三端设备控制](solopi-desktop/docs/THREE_PLATFORM_CONTROL.md)
- [Skill 与 Harness](solopi-skill/SKILL.md)
- [内置工作流](solopi-skill/references/workflows.md)
- [验证计划与结果判定](solopi-skill/references/verification-engine.md)
- [托管执行与设备池](solopi-skill/references/managed-execution.md)
- [故障处理](solopi-skill/references/troubleshooting.md)

## 社区与贡献

欢迎通过 [Issue](https://github.com/alipay/SoloPi/issues)、Pull Request 或 [TesterHome SoloPi 板块](https://testerhome.com/topics/node152)讨论问题与改进。提交前请阅读[贡献指南](CONTRIBUTING.md)。

| 钉钉交流群 | 微信交流群 |
| --- | --- |
| <img src="solopi-app/assets/dingtalk-group.png" width="180" alt="SoloPi 钉钉交流群" /> | <img src="readme-assets/wechat-group-2.jpg" width="280" alt="SoloPi 体验与交流群（2.0）微信群二维码，2026 年 11 月 17 日前有效" /> |

## 许可与使用边界

涉及设备、账号、图片或日志时，请使用经授权的测试环境；分享报告前检查个人信息。启用外部模型或上传图片前，请确认发送范围和被测数据适合共享。

SoloPi 以 [Apache License 2.0](LICENSE) 开源；第三方组件及素材适用各自许可证，详见 [NOTICE](NOTICE.md)。使用前请阅读[免责声明](Disclaimer.md)。
