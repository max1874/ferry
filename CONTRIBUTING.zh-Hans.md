# 为 Ferry 做贡献

> [English](CONTRIBUTING.md) | 简体中文

请构建并测试你正在修改的源码版本。[README](README.zh-Hans.md) 说明当前功能和各平台的验证范围。Server、内嵌 Web 应用和签名 Android APK 通过 [Ferry 发布页](https://github.com/max1874/ferry/releases)分发，iOS 单独分发。说明 v1.0.5 已发布的功能时，以[该版发布说明](docs/releases/1.0.5.zh-Hans.md)为准。请把贡献视为公开可见的内容。报告漏洞时请按[安全策略](SECURITY.zh-Hans.md)联系受影响仓库的维护者。

## 改代码之前

1. 先读 `AGENTS.md` 和 `docs/product-core.md`。
2. 让改动紧扣 Ferry 的核心：局域网剪贴板与文件旅程。
3. 没有明确的产品决定，不要让 Ferry 自身终止 TLS，也不要加入公网部署、自动剪贴板捕获、后台传输、账号或商店发布行为。已支持部署者在私网内自建 TLS 反向代理，并通过 `-trusted-origin` 显式指定来源。
4. 永远不要提交设备 token、密码、签名文件、本地 Server 数据或构建产物。

## 开发要求

- 优先使用平台原生代码和仓库里已有的机制。
- **Web 消息渲染：** 修改气泡布局时改 `internal/webui/assets/app.js` 中共用的 `messageFrame`；修改分组时改 `file-batches.js` 的 `fileBatchLayout`。搜索、收藏和时间线分类筛选都通过 `message-results.js` 从结果定位原消息。搜索和收藏只将匹配项分组；分类筛选在服务端查询整条选中的时间线，结果逐条显示、从新到旧，不提供分组或批量操作。请用不在聊天首屏 50 条内的匹配文件和同批不匹配的文件检查；翻页和 **Go to message**（定位消息）都不应发送草稿或推进实时更新游标。
- 线上行为改变时，保持 Server/OpenAPI/Web/iOS/Android 各处合约一致。要修改当前的附件大小上限，请改 `api/openapi.yaml` 中的 `FileSizeBytes.maximum`，再运行 `python3 scripts/sync-file-limit.py`，将生成的各端常量一并提交。旧版 v1.0.5 读取接口的上限独立固定，不随之改变。
- 每个确认的缺陷都要加回归测试。
- 失败要可见地报告出来；不要藏在重试或加载状态后面。
- 保持 `CLAUDE.md` 是指向 `AGENTS.md` 的软链接。
- 文档同时提供英文和简体中文：英文在原路径，中文在同名的 `*.zh-Hans.md`，改一种语言时在同一个 commit 里同步另一种。

运行与改动相关的检查，参见 [CI 工作流](.github/workflows/ci.yml)。至少要运行 `scripts/check-repo.sh`、`git diff --check`，以及每个被改动组件的测试和构建。关于真机的结论必须有真机证据，拿不到证据时必须明确标注为未验证。

- **Android 构建环境：**[应用构建配置](android/app/build.gradle.kts)要求 Android SDK Platform 37 和 Build Tools 37.0.0。`targetSdk` 为 35，最低设备 API 为 26，两者都不是编译使用的 SDK。当前 CI 安装步骤只显式安装 Platform 35 和 Build Tools 35.0.0，不能单靠该步骤配齐构建环境。
- **独立文本连接器：**将 `FERRY_BIN` 设为本机 Ferry 可执行文件，运行 `node --test scripts/local-ai/protocol-client.test.mjs`（需 Node 22+ 和 Python 3）。测试直接运行入门文档中的 Python 代码，核对两个语言版本的代码相同，并在没有 Pi 或模型的情况下验证纯文本连接器。
- **AI 连接器往返测试（以 pi-ferry 为例）：**此测试使用一种 [Ferry 连接器协议](docs/ai-connector-protocol.zh-Hans.md)实现。将 `FERRY_BIN`（刚构建的服务端）和 `FERRY_AGENT_CLI`（pi-ferry 的 `ferry/connect.mjs`）设为绝对路径并导出，然后运行 `node --test scripts/local-ai/real-connector.test.mjs`。测试使用临时 Pi 会话和回环地址上的模拟模型服务，不接入个人会话或真实模型服务。将 `FERRY_BROWSER_DRIVER` 指向已安装的兼容 Playwright 的模块，即可加入两个独立的浏览器配置；可用 `FERRY_CHROMIUM` 指定浏览器可执行文件。
- **Web 回归测试：**将 `FERRY_BIN` 指向构建好的服务端，按上文配置 Chromium 驱动，用 `node --test` 运行相关测试。`scripts/web-local-ai.test.cjs` 针对 Agent 界面，`scripts/web-storage.test.cjs` 针对存储指示器；历史翻页和分类筛选分别见 `scripts/web-paging.test.cjs` 和 `scripts/web-timeline-filter.test.cjs`。用支持命名时间线和集成令牌、尚无 AI 兼容功能的旧版程序运行 `python3 scripts/local-ai/upgrade-rehearsal.py /path/to/pre-ai-ferry "$FERRY_BIN"`，在临时数据上演练迁移和回退。

## 改动与评审

commit message 和 pull request 用英文写。commit message 要聚焦，说清可观察到的变化。pull request 里要写明：

- 解决的是哪个用户问题；
- 改动了哪些组件和合约；
- 确切的验证命令和结果；
- 只有在视觉行为发生实质变化时才附截图；
- 还剩哪些外部或只能在设备上完成的验证。

提交贡献即表示你同意你的贡献以 MIT 许可证授权。
