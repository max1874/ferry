# iOS 原生纵切（历史实现记录）

> [English](ios-mvp.md) | 简体中文

> 下文的配对流程已于 2026-08-30 改为[直接连接，可选共享密码](password-access.zh-Hans.md)。

下文的模拟器结果属于最初的 iOS MVP。[v1.0.5 发布说明](releases/1.0.5.zh-Hans.md)另行记录了向已有内部 TestFlight 测试员提供的 FerryDrop 1.0.1 (2)。两份记录都不能验证当前源码中尚未发布的 iOS 改动：这些改动仅做过源码审查，没有 Apple 平台的构建、模拟器运行或真机验收记录。构建方法见[用户指南](user-guide.zh-Hans.md)。当前源码还为[通知检查](user-guide.zh-Hans.md#接收通知)声明了 `fetch` 后台模式和一个 `BGTaskScheduler` 标识符；下文“后台任务”和“推送通知”等条目描述的是 MVP 范围。提交 App Review 时需要说明使用该后台模式的理由。

`d268b7a` 的范围记录写明 Max 回复 `go`，并要求最低 iOS 26、默认使用 Liquid Glass。工程设置和 SwiftUI 控件可核对实现；仓库不包含当时的对话。

## S0 — Confirmed scope

- **REQUESTED**：继续下一阶段，创建 Ferry iOS App；最低 iOS 26，默认使用 Liquid Glass。
- **MVP 旅程**：UI 测试在 iOS 模拟器中输入 Ferry Server 地址和配对码，进入原生时间线，发送文字与一个文件；Server 撤销该设备后，App 回到配对状态并显示原因。
- **DESIGN_NECESSARY**：设备 token 存 Keychain、Server URL 存 UserDefaults；否则重启 App 后身份或入口丢失。
- **DESIGN_NECESSARY**：Server/credential 切换以 generation + task cancellation 隔离；否则旧 poll/send 可覆盖新会话。
- **DESIGN_NECESSARY**：允许 local-network HTTP，并声明本地网络用途；否则当前可信 LAN Server 无法从 iOS 访问。
- **REPO_REQUIRED**：SwiftUI、Apple 原生框架、file-system synchronized Xcode project、独立 DerivedData、单一 Simulator、单元测试、真实 Server + Simulator 旅程、自审与独立 review。
- **Decided（Max）**：iOS 26；Liquid Glass 是默认视觉，不维护 iOS 17–25 fallback。
- **MVP 工程配置**：无第三方依赖；Team 留空；临时 Bundle ID `com.max1874.ferry`，发布身份以后再定。
- **Superseded on 2026-09-11（Max）**：发布身份定了，其中「临时 Bundle ID」一项不再成立。商店名为 `FerryDrop`，Bundle ID 改为 `com.max1874.ferrydrop`（三个 target 同步），为发 TestFlight 而定。`735b404` 记载的原因是七个语言地区存在名称冲突。账号查询记录不公开，不能据此判断今天能否使用这个名称。本条只作用于 Bundle ID 与发布身份，工程未设置开发团队，也不依赖 Swift 包。当前录音实现含注明来源的改编代码。注意 `CredentialStore.swift` 里的 Keychain service `com.max1874.ferry.device` 是独立标识，未随之更名，改它会使已配对设备丢失 token。
- **Decided（Max，2026-09-11）**：iOS 版本号用 `x.x.x` 三段格式，从 `1.0.0` 起。`MARKETING_VERSION` 由 `0.1.0` 改为 `1.0.0`，因为首段为 0 的版本号能否被 App Store Connect 接收没有证据，而 archive 要跑几分钟，不值得押在上传那一步才知道。Android 的 APK v0.1.0 记录是既有事实，不受此条影响。
- **Non-goals**：Android、自动发现、后台剪贴板、文件预览/下载、设备管理、TLS、公网连接、离线消息缓存、推送通知。
- **Superseded on 2026-09-09（Max）**：其中「文件预览/下载」不再是 Non-goal。`docs/product-core.md` 的核心动作 3 一直包含预览和下载文件，Web 与 Android 后来都实现了，只有 iOS 停在这条里程碑边界上，收到文件却存不下来。现在 iOS 的文件卡片与图片全屏查看都带保存控件，图片在三端内联显示。这是当时的里程碑边界，不代表三端行为相同：当前 iOS 设置还可管理共享加入密码，内联图片预览也仅限符合条件且不超过 8 MiB 的文件。
- **Depth**：full；新增原生 client 和跨进程用户旅程，但不改变既有 HTTP contract/schema/auth boundary。
- **Budget**：最多 10 个 production Swift files、净新增 800 行；一个 Xcode project、一个 unit-test target、一个 UI-test target；不新增持久化 schema 或第三方 package。
- **Artifact budget**：本文件承载 S0–S7；不创建第二份总结。
- **Execution budget**：只使用 1 个既有 Simulator，不创建/删除用户设备；验收后默认 commit + push。
- **Boundary plan**：unit tests 用 contract-aware URLProtocol fake 关闭 decode/error/race；真实 Go Server + iPhone 17 Pro Simulator + XCUITest 关闭用户可见 Done。
- **Expansion triggers**：API 变更、mDNS、TLS、后台任务、第二份本地数据库、分享扩展或超过预算触发 HALT。

## S1 — Architecture decision

### 三句话说明

这一阶段把现有 Ferry API 接到真正的 SwiftUI App：用户配对后，在一条原生聊天时间线发送文字和文件。Server 仍是消息与身份的唯一权威，此 MVP 在 UserDefaults 保存服务器地址，在 Keychain 按 origin 保存设备令牌，并用会话 generation 阻止旧异步任务写入新状态。如果边界做错，用户会丢失身份、把内容发到错误 Server，或被撤销后仍看到假在线状态。

```mermaid
flowchart LR
    Pair["PairingView\nServer / name / code"] --> Model["AppModel @MainActor\nstate + generation"]
    Timeline["TimelineView\nLiquid Glass composer"] --> Model
    Model --> Client["FerryClient\nURLSession + Bearer"]
    Model --> Keychain["CredentialStore\norigin -> token"]
    Client --> Server["Existing Ferry Server\nOpenAPI 0.2.0"]
```

### Observed problems

1. **Observed**：在 `d268b7a` 之前，仓库没有 Xcode 工程或 Swift 源码；当时的 AppIcon 资产只声明 mac idiom。
2. **Observed**：API 已提供 public claim、Bearer session/messages/text/file；iOS 无需新增 Server endpoint。
3. **Observed**：Xcode 26.6 SDK 提供 `.glassEffect(...)`、`GlassEffectContainer`、`.buttonStyle(.glass/.glassProminent)`；原始记录中安装的是 iOS 26.5 runtime。
4. **Observed**：Ferry 工程采用 objectVersion 77 和文件系统同步根组。范围记录提到以另两个项目为先例；无需取得它们即可核实仓库内的工程设置。

### Candidates

- **A — Native SwiftUI + handwritten narrow client（Selected）**：只实现本纵切使用的 5 个 API，模型与 OpenAPI exact keys 对齐。优点是没有生成器/依赖、错误与取消语义可控；代价是 API 扩展时要同步模型测试。
- **B — OpenAPI generated client（Rejected）**：减少长期手写，但本仓库没有 generator gate，首次引入会增加工具、生成物与 drift 机制，超过本纵切预算。
- **C — WKWebView wrapper（Rejected）**：最快看到现有 Web，但无法证明原生 Keychain、文件选择和 Liquid Glass 交互，也不构成 iOS 原生纵切。

### Authority and lifecycle

| Decision | Authority | Work identity | Ordering | Opens | Closes |
| --- | --- | --- | --- | --- | --- |
| 当前 Server | normalized origin in AppModel | session generation UUID | newest generation only | connect/pair | endpoint change |
| 当前身份 | Server `/session` + Keychain token | origin + token | 401 outranks older success | claim/session 200 | 401/disconnect |
| 时间线 | Server sequence/cursor | generation + cursor | ascending sequence | authenticated | generation change |
| send terminal state | request task + generation | generation + local send ID | current generation only | user submits | response/error/cancel |
| file bytes lifetime | security-scoped URL | one send task | task-owned | file selected/send | response/error/cancel |

Original counterexample：会话 A 的 poll 已发出，用户切到 Server B 并完成配对，A 随后返回 401/200。每次切换先替换 generation UUID 并取消旧 task；任何 response 在改状态前比较 generation，不相等则丢弃，因此 A 无权清除或覆盖 B。

### Rules and counterexamples

| Rule | Mechanism | Counterexample |
| --- | --- | --- |
| token 不进 UserDefaults/log | Keychain CredentialStore 是唯一 token writer | 搜索 defaults/log 无 token key/value |
| origin 不得带 credential/path/query | URL normalization at construction | `http://user@10.0.0.1:8080/x?q=1` 被拒绝 |
| unknown message kind fail closed | custom Codable enum | `{kind:"link"}` decode 失败 |
| Server error 可观察 | decode API error, retain user-facing message | 401 → Pairing；503 → Offline/error，不是假成功 |
| 旧任务不能回写 | generation check before every mutation | A delayed result after switch B is ignored |
| 该 MVP 的单文件上限为 64 MiB | preflight resource size + Server enforcement | 67,108,865-byte file client-side rejected |
| Liquid Glass 是结构而非装饰截图 | glass APIs on toolbar/composer/action controls | source/build gate 缺少 glass API 即失败 |

## S2 — Frozen ship checklist

| ID | Provenance | Finite property | Evidence |
| --- | --- | --- | --- |
| IOS-01 | REQUESTED | iOS 26 app project builds with supplied Ferry icon | `xcodebuild build` + installed app icon |
| IOS-02 | DESIGN_NECESSARY | origin validation, Codable contract, API errors and generation isolation | unit tests |
| IOS-03 | DESIGN_NECESSARY | token is origin-keyed in Keychain; URL persists without token leakage | unit tests + source search |
| IOS-04 | REQUESTED | real Simulator pairs with real Server and renders current device/timeline | XCUITest actual labels |
| IOS-05 | REQUESTED | real Simulator sends text and Server-backed timeline renders exact sender/body | XCUITest + Server response/history |
| IOS-06 | REQUESTED | real Simulator selects and sends a file; timeline renders exact name/size | XCUITest + Server history/blob bytes |
| IOS-07 | REQUESTED | Server revocation moves App to pairing with visible reason | real Server + XCUITest |
| IOS-08 | REQUESTED | iOS 26 Liquid Glass controls are present and interactive | source gate + Simulator screenshot/interaction |
| IOS-09 | REPO_REQUIRED | build/test/diff/self-review/fresh review all close on final subject | S3–S7 |

Frozen journey：empty data dir Server prints code → iPhone 17 Pro launches → user enters `http://<private-ip>:<port>`, `iPhone`, code → header shows `iPhone` → send `hello from iOS` → same row shows sender/body → attach `ios-fixture.txt` and send → row shows file name/byte count → another authenticated client revokes iPhone → next poll shows pairing screen and `This device is no longer paired.`

## S3 — Build and attack record

实现保持在预算内：9 个 production Swift files、721 行；无第三方 package。工程为 Xcode 26.6 / objectVersion 77 / file-system synchronized groups，deployment target 为 iOS 26.0；App icon 使用仓库根目录的用户提供图标生成 1024×1024 iOS asset。

构建阶段固化的反例：

- `try?` 可选值被二次绑定导致首次编译失败；删除重复绑定后同一 generic Simulator build 通过。
- 撤销后 `pollTask` 只 cancel 不清 owner，重新配对无法启动新 poll；`testPollingRestartsAfterRevocationAndRepair` 先红后绿。
- Server A 的迟到认证可能覆盖 Server B；`testStaleAuthenticationCannotReplaceNewPairing` 固化 generation gate。
- inactive 取消 poll 会被当作离线；`testBackgroundCancellationDoesNotTurnConnectedSessionOffline` 固化 CancellationError/URLError.cancelled 边界。
- host 大小写和默认端口会把同一 origin 分成多个 Keychain account；endpoint tests 固化小写 host 与 80/443 归一化。
- 文件发送会清掉已有文字草稿；`testSendingFilePreservesExistingTextDraft` 固化“文件发送不消费草稿”。
- Keychain 保存错误会被 refresh 清掉；独立 `credentialWarning` 持久显示，`testCredentialSaveFailureRemainsVisibleWhileConnected` 固化。
- 发送错误与连接错误共用状态会被健康 poll 擦掉；独立 `sendError` 固化失败保留，离线态提供 Change Server 逃生口。
- 会话切换只隔离旧回写却不停止旧 I/O；model 持有 send task，reset/inactive 取消，文件按 256 KiB 分块并在每块间检查取消和 64 MiB 上限。
- 慢发送成功会清掉之后的新草稿/附件；最终使用彼此独立、单调递增的 draft/file revision，关闭不同值、ABA 相同值及跨字段交错。
- 公共 pairing claim 的 401 曾被误判成已认证设备撤销；客户端现在只对带 Bearer 的 401 产生 unauthorized，公开 claim 保留 Server 的 `invalid_pairing_code` 文案。

七类协议攻击：

| Pattern | Attack | Outcome / gate |
| --- | --- | --- |
| Two judges | OpenAPI 路径/方法/Bearer/query 与 Swift request；Server 返回与 Codable | URLProtocol 精确断言请求，真实 Server journey 解码成功；客户端刻意容忍未知 response key，但 discriminator/payload invariant 更严格 |
| Extremes | 空 page、unknown/mismatched kind、64 MiB + 1 | decoder/empty poll tests；oversized sparse file 在选择边界失败 |
| Equivalent spellings | `HTTPS://Example.COM:443/`、`:80` | 均规范成小写、移除默认端口的单一 origin |
| Defaults | 默认 Server、缺失/未知 kind、nil file/text | UI 测试输入的是夹具配置的服务器地址；unknown/mismatched payload fail closed |
| Side doors | 直接构造伪造 `SelectedFile(size: 0)` 绕过 selection preflight | `FerryClient` 按真实 bytes 二次检查，测试禁止请求抵达 URLProtocol |
| Policy needs a gate | iOS 26、Liquid Glass、10 files/800 LOC、无 package | pbx/source/LOC search + build/test commands；任何漂移产生可见 diff 或编译失败 |
| No self-certification | App 自己显示“发成功”不算证据 | Owner API 读取 exact sender/text/file，下载 blob 与 fixture `cmp=0`，Owner DELETE 204 后 XCUITest 等到真实 401 UI |

**当时：** MVP 分块读取文件，但在内存中组装 multipart 请求体，单文件上限为 64 MiB。**现在：** 源码在 Default 时间线最多排队 16 个文件，`TransferIO.multipart` 在私有临时目录中组装请求体，`FerryClient` 从该文件上传。新版客户端需要 Default 历史快照；若服务端不支持，会提示升级，不会改读旧消息流。普通文件每个最多 512 MiB；粘贴的字节另限 64 MiB。保存收到的文件使用前台下载，不是后台传输。

## S4 — Adversarial self-review

结论：作者侧 gate **PASS**。按 1–13 顺序记录：

1. Coupled state — `generation/token/endpoint/cursor/pollTask/sendTask/isActive/isSending/selectedFile/draftRevision/fileRevision/status` 全量追踪；poll repair、stale auth、inactive cancellation、composer ABA/cross-field 均有命名单测。
2. Failure paths — 401、API rejection、invalid decode、Keychain read/save、cancel、oversize 均可观察或显式忽略取消；对应 tests + real revoke journey。
3. Unchanged callers — `rg 'FerryServicing|CredentialStoring|ServerEndpoint|setActive' ios/Ferry` 只命中 App、唯一 model、test seams，无第二调用方。
4. Contract surfaces — 未改 Server/OpenAPI/DB；URLProtocol 断言 `/messages?after=7&limit=200` 与 Bearer，真实 0.2.0 Server 完成 claim/text/file/session。
5. Fix reproduction — poll restart 用例修复前唯一失败、修复后全套通过；首次 Swift compile error 的同一 build 后续通过。
6. MVP 旅程（`d268b7a`）— 实现修复后，在 iPhone 17 Pro 模拟器（iOS 26.5）中用 ad-hoc 签名构建重放；Server sequence 11 text、12 file，exact sender `iPhone UI Test`，下载 bytes `cmp=0`，DELETE 204，XCUITest 1/1、exit 0。
7. Mechanism discrimination — 使用真实 Keychain round-trip；去掉 signing 的 kill probe 返回 `-34018` 且新 warning 可见，不再把模拟失败当 Keychain 成功。
8. Regression scan — 候选为 warning 遮住 revoke、file 发送丢 draft、取消变 offline；分别用独立 warning/reset、draft test、cancellation test关闭。
9. Scale/edge — empty timeline、duplicate append、64 MiB + 1、伪造 size side door、invalid origin/kind 覆盖；streaming 明确留作后续。
10. Contract attacks — 本文件 S3 七类表逐项记录 attack 与 gate。
11. Predicate producers — `phase/statusMessage/credentialWarning/ClientError.unauthorized` 的所有 producer 经 `rg` 审阅；只有 HTTP 401 产生 unauthorized，warning 不参与 auth phase。
12. Reversed findings — Keychain `-34018` 不是产品成功：改用 ad-hoc signing + 真实 round-trip；Files fixture 不是缺失而是 iOS 26 Cell identifier，最终按 Cell 选择且 Server blob 证明。
13. Pass limit — 本记录只作为 author pre-filter；S5 fresh verifier 是最终独立 gate。

## S5/S6 — Independent verification

`d268b7a` 记录的独立评审先后发现并推动修复：发送错误被 poll 擦除、离线无换站入口、security scope 太晚、旧 send 未取消、慢发送覆盖新 composer、相同值 ABA、文字/附件共用 revision 的跨字段耦合，以及 pairing 401 错误语义混淆。最终版使用独立 draft/file revision，并按请求是否带 Bearer 区分 401，以 18/18 signed Simulator unit tests 与真实 Server XCUITest 收口。最终 verdict：**SHIP，无剩余 P0/P1/P2**。Contract parity unchanged，因为本阶段未改 `api/openapi.yaml` 或 Server routes。

## S7 — Closure

- `xcodebuild build` generic iOS Simulator：PASS。
- signed iPhone 17 Pro / iOS 26.5 unit tests：18/18 PASS。
- `d268b7a` 的 Server + 模拟器旅程（历史记录）：text/file API exact、blob `cmp=0`、DELETE 204、XCUITest 1/1 PASS。
- `go test -count=1 ./...`、`go test -race -count=1 ./...`、`go vet ./...`：PASS。
- `plutil -lint`、`git diff --check`：PASS。
- Fresh verdict：SHIP，无剩余 P0/P1/P2；这是对 `d268b7a` 的原始报告，不是对当前源码的结论。当前工程版本字段仍是 1.0.1 (2)，不能据此把当前源码当成 TestFlight 上的二进制。
