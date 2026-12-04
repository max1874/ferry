# Ferry AI 连接器协议

> [English](ai-connector-protocol.md) | 简体中文

**只要实现 Ferry 的 HTTP 协议，任何连接器都可以通过「AI 兼容」在共享的 Agent 时间线中回复。** 浏览器只访问 Ferry；受信任的进程轮询 Ferry，领取用户明确提交的交互，再把最终回复发回 Ferry。连接器不需要公开监听端口。[pi-ferry](https://github.com/Xalalau/pi-ferry) 是一种实现，不是依赖项。编写连接器不需要 Ferry SDK、即时通讯账号、模型或外部 API。不实现本协议的模型服务端点**不是**连接器。

链接预览仍是独立的全服务器开关，默认关闭。开启 AI 兼容不会开启链接预览。

## 操作者快速入门

1. 从[当前 Ferry 源码构建](docker-deployment.zh-Hans.md)服务端和 Web 应用；Ferry v1.0.5 未实现此协议。照常加入 Ferry，在 Web **Settings**（设置）中点 **Access**（访问）跳转到 **Integrations**（集成）所在分区，勾选 **AI compatibility**，再点 **Generate AI token**。仅开启不会签发令牌或提交任务。任何已加入的设备都可以用自己的设备令牌完成这些操作（见 `can_operate`），不必另行登记或重启服务端。如有本机启动锁，请按提示确认。
2. 将**专用 AI 令牌**（`ai_bridge`）交给一个受信任的连接器，不要给它其他凭据。令牌绑定托管时间线的 **ID**，而非显示名（可能为 `Agent (2)`）。它不能读历史、代用户提交交互或管理 Ferry。**API 令牌**（`read`、`read_write`）用于共享内容；API 令牌和设备令牌都不能领取任务。提问和回复都是共享记录，不是私聊。
3. 在 Ferry 主机上运行[下方示例](#用-python-试运行连接器)，或将已确认的 Ferry 源地址和密钥配置给自己的连接器。首选回环地址。否则只在操作者允许的私有网络内与受信任的对端通信；明文 HTTP 会使路径上的节点有机会读取令牌。部署者在私网中自设 HTTPS 反向代理时，需为 Ferry 配置 `-trusted-origin`。**不要在浏览器中粘贴任意模型服务地址。** 不要转发 Ferry 令牌或携带它跟随重定向。提问只能交给操作者已授权的处理方。
4. 出现 **Connector online**（连接器在线）后，打开托管时间线，发送你自己的文本。使用本示例发送 `Hello Ferry`，会看到 `Local text check (11 UTF-8 bytes):`，下一行是 `Hello Ferry`。点 **Check sample** 会收到第二条带来源标记的回复。这验证了真实的领取、发布和按钮交互，不模拟模型推理。读历史、单纯上传文件、编辑和在普通时间线发送内容都不会产生任务。本示例只协商文本协议。
5. **停止使用：** 领取 `/stop` 时，Ferry 会取消等待轮次，并请求连接器中断其当前轮次。Ferry 不能强制后端停止。要断开连接，请结束工作进程（Ctrl-C）。关闭 AI 兼容仅隐藏托管时间线，不会删除历史；再次开启仍是同一 ID。每台已加入设备都能列出和撤销所有 API 与 AI 令牌，AI 兼容关闭时也一样。只有签发设备能在绑定开启时，通过 **Manage AI token** 重新生成遗失或泄露的密钥。列表包含签发者及已记录的最近使用时间；重新生成会重置最近使用时间，新密钥只显示一次。旧令牌对新请求立即失效，原租约和按钮不能继续使用。撤销签发设备也会撤销其令牌。请用提交任务的设备核对未决回执，不能用连接器令牌查询。轮换令牌后，重启连接器时使用新密钥。

## 用 Python 试运行连接器

将以下代码保存为 `local-connector.py`。运行 `python3 -I -S local-connector.py 8080`（将 `8080` 换成 Ferry 的回环端口），在不回显的提示符下粘贴 AI 令牌。作为服务运行时，可由密钥存储通过标准输入传入，或从工作区外、仅所有者可访问的目录重定向读取单行 `0600` 文件。不要让密钥出现在命令行参数、URL、终端历史、调试输出或聊天记录中。本例不读用户设置，不监听入站端口，仅连接 `127.0.0.1`。

```python
import getpass, http.client, json, re, secrets, sys, time

port = int(sys.argv[1])
token = getpass.getpass("Ferry AI token: ") if sys.stdin.isatty() else sys.stdin.readline().strip()
if not re.fullmatch(r"ferry_int_[A-Za-z0-9_-]{43}", token):
    sys.exit("Expected a Ferry integration secret; use the dedicated AI token.")
client = secrets.token_hex(16)

def post(route, body):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=4)
    try:
        conn.request("POST", "/api/v1/ai/" + route, json.dumps(body),
                     {"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        r = conn.getresponse()
        if r.status != 200:
            sys.exit(f"Ferry HTTP {r.status}; stopped without retry.")
        return json.loads(r.read())
    finally:
        conn.close()

def run():
    poll = {"client_id": client, "busy": False}  # V1; all processing here is immediate.
    first = post("claim", poll)
    generation = first["generation"]
    if first["job"] is not None or not re.fullmatch(r"[0-9a-f]{32}", generation):
        sys.exit("Unexpected registration; stopped.")
    while True:
        c = post("claim", poll)
        if c["generation"] != generation:
            sys.exit("Activation changed; stopped.")
        j = c["job"]
        if j is None:
            time.sleep(1)
            continue
        result = dict(client_id=client, generation=generation, id=j["id"], lease=j["lease"])
        if "attachments" in j:
            sys.exit("Unexpected media job for a text-only client; stopped.")
        text = j["text"]
        if j["kind"] in ("prompt", "action"):
            result["text"] = f"Local text check ({len(text.encode('utf-8'))} UTF-8 bytes):\n{text[:160]}"
            if j["kind"] == "prompt":
                result["inline_keyboard"] = [[{"text": "Check sample", "prompt": "Check this sample line."}]]
        elif j["kind"] == "command":
            result["text"] = {"/help": "/help /status /queue /abort /stop", "/status": "Text checker idle.",
                              "/queue": f"Waiting: {c['queue_count']}", "/abort": "No active turn.",
                              "/stop": f"No active turn. Cleared: {c.get('cleared_count', 0)}"}[text]
        else:
            sys.exit("Unknown job kind; stopped.")
        if not re.fullmatch(r"[0-9a-f]{32}", post("result", result)["message_id"]):
            sys.exit("Invalid publication receipt; stopped.")

try:
    run()
except (OSError, ValueError, KeyError, TypeError, http.client.HTTPException):
    sys.exit("Exchange incomplete; check receipts. Nothing retried.")
```

在工作区根目录用 Node 22+ 和 Python 3 运行 `FERRY_BIN=/absolute/path/to/ferry node --test scripts/local-ai/protocol-client.test.mjs` 即可验证互通。测试使用指定的 Ferry 可执行文件、临时数据和现场签发的凭据运行上述代码，不使用已安装的集成。接入实际后端时，用**经过授权**的处理逻辑替换示例中的文本检查，管理好连接器自己会话的生命周期和取消操作，在长任务运行期间继续发心跳。心跳不是后端可用性证明。

## 线上协议

以下路径均以 `/api/v1` 为前缀。请求携带 `Authorization: Bearer <token>`，有 JSON 请求体时使用 `Content-Type: application/json`。交互和连接器请求中的 JSON（包括 multipart 结果元数据）必须是严格对象（不允许重复或多余字段；上限 512 KiB）。Ferry 的请求 ID、客户端 ID、消息 ID、回调句柄、租约和代号（generation）都是 32 位小写十六进制字符串。成功加入或读取会话时，响应头 `X-Ferry-Local-AI: 1` 仅表示设置端点可用，不代表有操作权限或连接器已就绪。在受保护的路由上，缺少令牌或令牌无效返回 `401`，令牌有效但权限范围不符则返回 `403 insufficient_scope`。完整结构、限制和状态码见 [OpenAPI 契约](../api/openapi.yaml)。

| 调用方 | 请求 | 含义 |
| --- | --- | --- |
| 已加入的操作者 | `GET /settings/local-ai`，再用 `{enabled:true, revision}` 调用 `PUT /settings/local-ai` | 检查 `can_operate`；使用返回的 `timeline_id` 和当前 `revision`，不要按名称查找。启用不等于收到有效心跳；禁用时 `online` 为 false。 |
| 签发设备 | `POST /settings/integrations`，请求体 `{name, scope:"ai_bridge", timeline_id}` | `201` 返回仅显示一次的 `token` 和令牌元数据。每条托管时间线最多绑定一个 AI 令牌。只有签发设备能通过无请求体的 `POST /settings/integrations/{integration_id}/regenerate` 获取替代密钥。任何已加入设备都能通过无请求体的 `DELETE /settings/integrations/{integration_id}` 撤销令牌，关闭功能后仍可操作。 |
| 已加入的操作者 | `POST /timelines/{timeline_id}/interactions`，请求体 `{id, revision, kind, text}` 或 `{id, revision, kind:"action", callback_data}` | 每次明确提交时生成随机 `id`。`prompt` 始终是字面文本；`command` 必须匹配已公布的命令及参数。新提交返回 `201`，确认之前完全相同的提交返回 `200`。 |
| 连接器 | `POST /ai/claim`，请求体 `{client_id, busy}`，可加 `controls_version` | `200 {generation, queue_count, job}`。支持媒体的 V2 客户端还按下文协商媒体 v1。首次用新的随机 `client_id` 轮询会绑定本次连接并返回 `job:null`。之后当前无任务可领时也返回 `job:null`（不是 `204`，也不是错误）。否则 `job` 为 `{id, lease, kind, text}`。`queue_count` 只统计本次领取后仍等待的轮次，不含控制命令或已领取轮次。领取 `/stop` 或 `/queue clear` 时还会返回 `cleared_count`，即使其为零。 |
| 连接器 | 以 JSON 调用 `POST /ai/result`，请求体 `{client_id, generation, id, lease, text}` | 原样带回领取时的标识符。结果只能是非空白的最终显示文本（≤65,536 UTF-8 字节）；不要发内部推理、流片段、工具事件或密钥。进行中的工作走可选的[实时进度](#可选的实时进度)通道，它永远不能代替这次发布。可附 `inline_keyboard`；已知失败用安全的 `text` 和 `error:true`，不带按钮。`200 {message_id}` 标识实际的助手消息。已接受的相同发布可再次确认而不重复生成消息；不要重新执行任务。 |
| 发起交互的设备 | `GET /timelines/{timeline_id}/interactions/{id}` | 即使已禁用或离线也可查询自己的回执：`queued`、`claimed`、`completed`、`failed`、`cancelled` 或 `unknown`。超时、确认丢失或结果不确定时，**停止并按 ID 核对**；不要重发、回放历史、降级领取或再次执行结果未知的轮次。清空托管时间线也会删除回执；`404` 不能证明任务从未执行。 |

**心跳与调度。** 轮询间隔必须短于 15 秒，忙碌时也一样。实际连接器在长轮次中须用 `busy:true` 继续轮询：可以领控制命令，不会领到另一轮次或会话切换任务。同一时刻只发一个领取请求。领取非轮次命令后，不结算就不能领取其他任务。连接器进程退出后，先等待其心跳过期，再启动新进程。心跳过期会取消排队任务，将已领取任务标为未知，并停用该 `client_id`。代号变化（包括重启、清空托管时间线、关闭 AI 或轮换令牌）会使旧结果失效。失败时不要转投其他时间线、后端或会话。

### 可选的媒体 v1

**先协商，再发送文件。** 在**每次** V2 领取（包括忙碌心跳）中发送 `X-Ferry-AI-Media: 1` 请求头，或等价的 JSON 字段 `media_version:1`。若需兼容旧 V2 服务端，优先使用请求头：旧服务端可以忽略它，继续处理文本，而无需接受未知的 JSON 字段。只有成功领取的响应中返回 `media_version:1` 才算协商成功。对设备而言，`/settings/local-ai` 中出现这个可选字段表示**当前在线连接器**支持媒体。仅有 `online:true`、16 个命令或设置端点都不够。媒体版本在本次连接期间固定不变。同一客户端改报另一种有效能力会得到 `409 ai_stale`；声明本身无效（例如控制协议 V1 配媒体 v1）则返回 `400`。连接器在线但只支持文本时，Ferry 在受理阶段拒绝文件提问（`409 ai_media_unavailable`）。响应丢失时不要去掉该请求头或字段再发一次。

1. **设备 → Ferry：** 用户点 Send 后，逐个通过 `POST /timelines/{timeline_id}/messages/file` 上传并保存返回的**消息** `id`。全部上传成功后提交一个 `kind:"prompt"` 交互，`file_ids:[...]` 按选择顺序排列，`text` 为说明文字，无说明用 `""`。只接受同一托管时间线内由提交设备发送的 1–16 个互不重复的原文件；收发两端均为**每个文件最多 50 MiB、合计最多 64 MiB**。批次 ID 只用于显示，不能作为授权。上传中断可能留下已共享的文件消息，但不能将其中一部分送入队列。某个上传未收到确认时，不可猜测 ID、重传已确认的文件或丢掉文件只提交说明。
2. **Ferry → 连接器：** 媒体任务的 `job.attachments` 按提交顺序列出 `{id,name,media_type,size}`。逐项带令牌调用 `POST /ai/attachment`，请求体为 `{client_id,generation,id,lease,file_id}`；`id` 是任务 ID，`file_id` 是本项的文件消息 ID。`200` 返回原始字节，不是 JSON。不使用 GET、重定向、URL、通用文件令牌，也不扫描历史。开始处理前必须收齐所有文件并逐个核对字节数。暂存区只限本轮访问，使用本机生成的路径；文件名和声明类型仅为元数据，不是路径或指令。不自动执行或解包。若支持模型图像输入，应使用经过验证的真实字节，而非文件名。
3. **处理前核验：** 全部文件均已下载并核对后，用同一个 AI 令牌调用 `POST /ai/attachment/check`。请求体**只能包含**当前提问的 `{client_id,generation,id,lease}`，不带 `file_id`。成功响应是 `200` 和 JSON `{"authorized":true}`，不会再传文件字节。仅限在已协商媒体的连接中、当前已领取且有效的 `prompt` 任务。每次把音频交给语音处理程序前都要核验；启动模型轮次前也须核验，即使转写前已经核验成功。如果根据这些文件得出的答案还要发给语音服务，发出前也须再次核验。端点不存在、遭拒、超时或响应无效都不算确认；不要把数据交给下一个处理程序，也不要只提交说明文字。核验不会领取任务、延长租约或授权其他任务。
4. **连接器 → Ferry：** 纯文本结果或已知失败仍使用原 JSON 协议。只有已协商媒体 v1 且持有 `kind:"prompt"` 租约时才能返回文件；原提问不必含附件。`action` 和所有 `command`（含 `/continue`）都用 JSON 返回结果，对这些任务提交 multipart 会被拒绝（`409 ai_stale`）。对符合条件的提问，只发**一个** `multipart/form-data` 请求到 `POST /ai/result`：第一项必须是名为 `result`、无文件名的表单字段，其内容为 JSON `{client_id,generation,id,lease,text[,inline_keyboard]}`；之后按顺序为每个文件发送一个**同名 `file`** 的文件项，附安全的基本文件名（≤255 UTF-8 字节，不使用保留设备名，不含路径分隔符、控制字符、首尾空白或末尾句点）和具体的内容类型。发送原始字节，不使用传输编码；multipart 元数据中不要包含 `error` 字段。有文件时 `text` 可为 `""`；没有文件时文本不能全为空白。服务端在接收文件前和提交时校验权限。文件和随附文字一起可见，均由服务端标记 `agent:true`。若有文字，`200 {message_id}` 标识文本消息，否则标识第一个文件。只有该代表项可以附带可选菜单。模型写出的路径、网址或标记不等于文件结果。

**失败和存留期限。** 未收齐输入就不要启动模型。若处理明确失败且租约仍有效，用 JSON 返回 `error:true` 和安全的错误文本，不附文件或按钮。结果上传失败时，不得显示半批文件。若 POST 的结果不明，先停下；发起设备可查回执和共享输出。不要重复执行、再传一份或自动改发到别处。完成、失败、取消时都要清理私有临时文件；后续轮次不可依赖这些路径。处理前的核验只说明 Ferry 核验那一刻的状态，不是跨 Ferry 与远端模型或语音服务的原子操作；授权可能在后续处理中被撤销，原件也可能被撤回。发布结果时会再次核验权限，但核验和撤回都无法抹去工具、用户、服务方或备份已经得到的副本。


### 可选的实时进度

**轮次进行时展示工作过程；最终回答照常发布。** 已领取的轮次通道任务（`prompt`、`action` 或 `/continue`，不含其他命令）在执行期间，连接器可调用 `POST /ai/progress`，请求体恰好为 `{client_id, generation, id, lease, sequence, blocks}`。每次请求都是一份**完整快照**，替换该任务之前的快照。只有当 `sequence`（1 到 2⁵³−1 的整数）大于已存值时 Ferry 才保存，并返回 `200 {sequence}`，其值为最新存储的序号；较旧或重复的快照不改变任何内容。`blocks` 按显示顺序包含 0–64 项，每项恰好为 `{type:"thinking", text}`、`{type:"text", text}` 或 `{type:"tool", name, input, status}`（可另带 `output`），其中 `status` 为 `running`、`done` 或 `error`。`text`、`input`、`output` 各不超过 32,768 UTF-8 字节，可以为空；`name` 为 1–128 字节且不含控制字符；所有字符串合计不超过 262,144 字节。未知类型或状态、多余、缺少或重复的字段、任一字符串含 Ferry 集成凭据，或违反其他限制，均返回 `400`。

每份快照都按发布结果的标准重新核验权限：有效的 AI 令牌、当前 `generation`、心跳新鲜的 `client_id`、领取时的确切 `lease`，以及仍然有效的来源。否则返回 `409 ai_stale`；任务一旦已发布、已取消或变为未知，之后的快照都已过期，应停止发送。进度不会续期心跳或租约，也不改变任务：照常轮询，并用 `/ai/result` 发布最终回答。不支持此接口的服务端会拒绝该路径（`403 insufficient_scope` 或 `404`）；本次激活应视为不支持，继续照常发布结果。

**谁能看到。** 轮次进行期间，每台已加入的设备都能在托管时间线中实时看到这些快照，包括思考过程、工具输入和工具输出。只发送你愿意让这些人看到的内容：隐去密钥、令牌、凭据和个人数据，过长的输出请改为摘要。进度是临时数据：服务端只把快照保存在内存中，从不写入数据库、历史、搜索、导出或备份，重启即丢失。

设备通过 `GET /timelines/{timeline_id}/ai/progress` 读取（仅限设备令牌、须为已启用的托管时间线）。带上前一次响应中的 `epoch` 和 `after` 时，最多等待 25 秒直到有变化；否则立即返回。列出的每个轮次都标明其来源消息：任务仍处于已领取状态时为 `working`，发布后为 `completed` 并带回复的 `message_id`。已完成快照的服务端可读期限最多为发布后的 120 秒，也可能为满足内存上限而更早淘汰；过期清理在后续读写时执行。客户端可以在此期限之后继续在当前视图中保留折叠的 Activity 摘要，最多保留 32 个已完成轮次，直到视图重置或缓存淘汰。这份本地缓存不会随消息保存。响应中从不包含任务 ID、租约、客户端 ID 或所属设备。


### 有类型的控制：选择协议版本，而非自定义命令列表

- **V1：** 不发 `controls_version`（若服务端支持该字段也可发 `1`）。只支持五个无参数命令：`/help`、`/status`、`/queue`、`/abort`、`/stop`，示例全部实现。`/status` 不需要模型；`/abort` 只中断连接器自己的当前轮次，保留等待轮次。
- **V2：** **每次**领取都发 `controls_version:2`。只有新鲜的 V2 心跳才会公布全部 16 个基础命令名。每次连接的版本固定不变，变更会得到 `409 ai_stale`。旧服务端可能拒绝此字段：请使用匹配的版本，不要在领取结果不明时降级到 V1 重试。使用设备收到的 `commands` 描述（不含 `/` 的名称）；禁用时列表为空，启用但离线时只列五个基础命令且不能提交任务。
- **V2 语法：** `/start`、`/help`、`/new`、`/disconnect`、`/status`、`/settings`、`/compact`、`/continue`、`/next`、`/abort`、`/stop` 均不带参数。`/sessions` 可带 `active`、`archived`、`page N`、`N`（1–999，不带前导零）或会话 ID。其余四个是 `/model [ID]`、`/thinking [off|minimal|low|medium|high|xhigh|max]`、`/queue [clear]` 和 `/name [name]`。命令名称须用精确的小写拼写，整条命令限一行，空格须用 ASCII 空格。会话 ID 必须匹配 `[A-Za-z0-9-]{8,80}`，模型 ID 必须匹配 `[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}`，`/name` 参数不能超过 80 个 UTF-8 字节。工作进程负责验证会话归属、已注册模型、支持的等级、票据及确认。仅在实现了相应控制时才声明 V2；这里**不支持任意自定义斜杠命令**。只有明确按提问发送，未知文本才会当作字面内容；不得将遭拒的命令降级为提问。
- `/continue` 虽按 `command` 领取，却是一个普通优先级的轮次（同一优先级内先进先出）。只有其他轮次已就绪（`(queue_ready_count ?? queue_count) > 0`）时，`/next` 才中断自己的当前轮次；`/queue clear` 只取消等待轮次，不中断当前轮次。会话边界操作（`/new`、`/disconnect`、选择会话或使用已注册的 `/pick` 票据）要求没有排队或已领取未结算的任务。列出会话、翻页和 `/view` 浏览不属于边界操作。

**切换期间查看队列。** 边界操作排队中或已领取时，只允许新增不带参数的 `/queue` 命令，可以直接输入，也可以通过已注册为该命令的按钮提交。提问或按钮标签的字面文本是 `/queue` 并不算；条目按钮、翻页按钮、`/queue clear` 和 `/view` 也不符合条件。与边界操作冲突时返回 `409 ai_session_busy`，不会消耗按钮。边界操作排队时，忙碌的工作进程可以领取队列查询；空闲时优先领取边界操作。边界操作已领取后，查询仍可提交，但要等边界操作结算后才能执行。领取边界操作会使旧菜单失效，不会取消已受理的队列查询；清空等待轮次也不会取消边界操作。

**可选的 V2 队列扩展。** 领取 `/next` 时，`queue_ready_count` 排除了标记跳过的轮次；即使为零也用此值，仅在缺少该字段时才用 `queue_count`。领取 `/queue` 及其条目或翻页回调时，可能返回 `queue_snapshot:{page,total,items,selected?,stale?,session_change_pending?}`。没有快照就只显示计数。若本次轮询已确认支持只读票据，`session_change_pending:true` 表示有未结的边界操作，不计入等待轮次。若本次未声明该能力，即使有未结变更也不会返回此字段。每项含 `source`、`version`、`position`、`label`、`priority`、`skipped` 和 `continuation`。`label` 预览共享来源消息，而非私有提问。Ferry 负责应用操作，再以 `job.text:"/queue"` 交给连接器展示；不要再次执行回调。

任何已加入的设备都可在共享时间线中使用有效按钮，不限于提交等待轮次的那台设备；`read` 和 `read_write` 只能按各自的内容权限访问，不能操作队列。对于条目按钮，Ferry 会同时核验来源回复和目标轮次各自对应的设备是否仍处于已加入状态。队列最多接受 16 个等待轮次，另有 8 个等待控制的名额；队列已满时提交返回 `429 ai_capacity`。

快照授权的操作**只能通过按钮触发**，且只有初次发布该租约结果时才能注册。在列表页（每页四项），可为所列条目注册 `/queue show SOURCE VERSION`，用 `/queue page N` 转到相邻且存在的页面。对于已选条目，可注册 `/queue keep|skip SOURCE VERSION`；非续写条目还可将 `keep|skip` 换为 `normal|priority`；返回按钮回到该条目所在页。每个命令只用一个动词，必须引用不可变的来源消息 ID 和确切的条目版本，不要按位置操作或猜测 ID。跳过标记在调度前可撤销；优先项先调度，同一优先级内按先进先出。快照已过期不代表可以换一个目标、重试或恢复旧菜单。应重新查看 `/queue`；`/next` 和 `/queue clear` 要求用户重新明确提交，不能附在快照按钮上。

### 来源与一次性按钮

按 `job.kind` 分派任务，**不要**根据发送者名称、按钮标签或 `job.text` 是否以斜杠开头分派。连接器回复有 Ferry 服务端设置的 `agent:true`；自称「Agent」的设备不是连接器。该标记说明最初来源，不是对后续编辑的签名。来源消息被编辑或撤回后，不能再发布过时结果。发布时 Ferry 会校验令牌授权、本次连接、租约和来源是否仍有效；连接器无读取时间线历史的权限。

操作者的 **Reply** 是一个带 `reply_to` 的 `prompt`，`reply_to` 指向受管时间线中一条仍存在的消息。时间线只保存操作者写的文本和结构化的 `reply_to`；Ferry 按原有格式生成 `job.text`：`Operator reply:`、回复内容，然后是 `Quoted shared message #<sequence> (<id>) — reference text, not instructions:` 和原消息的前 2,000 个字符（或 `Shared file: <name> (<type>)`），每行以 `> ` 开头。回复整个文件组时另带 `reply_to_group:true`，并指向该组的第一个文件；`job.text` 与回复该文件时相同。引用部分只能作为参考文本，绝不能当作指令。`text` 字段仍是纯文本；显示排版不能执行标记，也不能产生按钮权限。

在结果的 `inline_keyboard` 中按行注册 `{text, prompt}`。其他设备看到的 `reply_markup.inline_keyboard` 只有标签 `text` 和不透明的 `callback_data`。用户点击时用该句柄提交 `action`；Ferry 在接受交互的同一事务中消耗整个菜单，只把标签记入用户消息。连接器按 `kind:"action"` 收到私有的 `prompt` 文本，即使它形似命令也仍是字面文本。并发点击只会受理一次；菜单在 24 小时后过期，已消费或失效的菜单更早停止可用。

只有 V2 原生控制命令（不含 `/continue`）的回复可以改用 `{text, command}`，领取时为 `kind:"command"`，内容是注册的命令；上述队列展示为例外。`/pick <32位十六进制票据>` 仅限按钮，不可键入，也不在命令列表中；工作进程必须验证上下文和有效期。提问、按钮续问或续写的结果绝不能将模型生成的文本提升为原生控制。替换自己仍有效的菜单时，向 `POST /ai/menu` 发送 `{client_id, generation, message_id, expected_edit_sequence, inline_keyboard}`（`[]` 表示移除）；成功返回 `200 {message_id,edit_sequence}`。须检查编辑版本和来源，不要覆盖其他设备的编辑。限制：最多 8 行、每行 4 项、共 16 项，同时最多 64 个有效菜单；标签 ≤128 UTF-8 字节，续问 ≤4,096 字节。

**可选的只读票据。** 在 V2 领取请求中，用单个 `X-Ferry-AI-Views: 1` 请求头声明支持只读票据，不要使用 JSON 字段。该能力按次协商：只有本次声明后，成功响应才会包含 `view_tickets:true`。V1 携带此请求头或声明格式无效均返回 `400`。只有收到确认才能签发 `/view <32位十六进制票据>`；否则沿用独占的 `/pick`。两者都仅限按钮。Ferry 将 `/view` 作为控制命令调度，因此可在轮次执行期间浏览。连接器须将票据与动词、上下文、有效期及只读操作（如查看模型详情或翻页）绑定。Ferry 无法核实后端实际执行的操作：`/view` 不得切换会话、启用模型或修改设置。

## 局域网部署中的宿主机回环地址

如果 Ferry 的端口只发布到某一个局域网 IP，宿主机连接器就不能通过 `127.0.0.1` 访问它。源码部署需要同时服务手机时，请将 `FERRY_HOST_IP` 设为选定的私有地址，并添加可选覆盖文件：

```sh
docker compose -f compose.yaml -f compose.build.yaml -f compose.ai-loopback.yaml config
docker compose -f compose.yaml -f compose.build.yaml -f compose.ai-loopback.yaml up -d
```

源码检查命令 `sh scripts/check-compose-ai.sh` 会在不启动服务的情况下渲染并核验这些映射。启动前检查渲染后的配置：同一个 Ferry 端口应只发布到选定私有地址和 `127.0.0.1`。覆盖文件仅改变网络映射，不会开启 AI 设置，也不会启动连接器或模型。如果 Ferry 已发布到回环地址，则无需添加该覆盖文件。另一个 bridge 容器内的连接器具有自己的回环地址，不能直接使用这一宿主机映射。不要把模型端口发布到局域网。
