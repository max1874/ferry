# Docker 部署

> [English](docker-deployment.md) | 简体中文

新安装请看 [README](../README.zh-Hans.md)。已有部署请[先停止写入、备份整个数据卷，再更新](user-guide.zh-Hans.md#更新与备份)。保留原来的 Compose 项目名、自定义网络配置和 `ferry-data:/data` 挂载。

- **已发布版本：** [v1.0.5 部署包](releases/1.0.5.zh-Hans.md)默认运行 `ghcr.io/max1874/ferry:1.0.5`。在解压后的目录运行 `docker compose up -d`，不需要构建源码。
- **当前源码（含未发布改动）：** 请检出你打算运行的提交。在源码根目录运行 `docker compose up -d --build`，用该版本的源码构建服务端和内嵌 Web 应用，而不是使用发布镜像。用 `git rev-parse HEAD` 核对提交号，再用 `docker compose config` 确认 `ferry` 服务的 `build.context` 指向该源码目录。不能只凭镜像名判断用了哪份源码。

源码构建可能需要下载 Go/Alpine 基础镜像和 Go 模块，无需设置 `COMPOSE_FILE` 或 `FERRY_IMAGE`。旧的 `compose.build.yaml` 兼容文件不再更改配置；即使 `.env` 中残留了 `FERRY_IMAGE`，源码部署也不会改用发布镜像。

存储指示器显示附件目录（按上述挂载方式为 `/data/blobs`）所在文件系统的容量；同一文件系统上的其他数据也占用空间。它既不统计卷中 Ferry 文件的大小，也不是单条时间线的配额。

[AI 兼容](user-guide.zh-Hans.md#ai-兼容)默认关闭。在有操作权限的已加入设备上打开 **Settings → Integrations**，勾选 **AI compatibility**，再点 **Generate AI token**。请只将令牌交给实现 [Ferry 通信协议](ai-connector-protocol.zh-Hans.md)且你信任的连接器，不要写进 `.env`。开启此功能不需要重新构建或重启。Compose 不会启动连接器或模型服务。浏览器向 Ferry 提交请求，连接器向 Ferry 轮询领取任务，并决定如何处理、在哪里处理。Ferry 仍须部署在可信私网内。

**已有的设备限制：**如果部署中已有非空的 `FERRY_AI_OPERATOR_DEVICE_IDS`，升级时请保留原值。源码 Compose 会将其传给服务端：只有列出的已加入设备才能操作 AI。非空但格式错误时，所有设备都无权操作 AI；未设置或留空时，使用已加入设备的常规集成权限。该策略本身不会开启 AI。

**手机通过局域网访问、宿主机上的连接器需要回环地址时（例如独立版 pi-ferry）：** 仅发布在私有局域网 IP 上的端口不能通过宿主机回环地址访问。将 `FERRY_HOST_IP` 设为具体的私有局域网 IP，并在源码部署的 Compose 命令中加上 `-f compose.yaml -f compose.ai-loopback.yaml`。启动前运行 `docker compose -f compose.yaml -f compose.ai-loopback.yaml config`，确认同一个 Ferry 端口只发布在所选私有地址和 `127.0.0.1` 上。手机使用前者，连接器使用后者。不要将模型端口发布到局域网。如果 Ferry 已发布在回环地址上（例如浏览器通过私网 TLS 代理访问），无需添加此覆盖文件。运行在另一个 bridge 容器中的连接器有自己的回环地址，不能直接用宿主机的这项端口映射。

**连接器版本：** 只有 V2 连接器的心跳有效时才会列出 16 个命令；V1 连接器只能使用原有的五个命令。文件轮次还须[与在线连接器协商媒体能力](ai-connector-protocol.zh-Hans.md#可选的媒体-v1)，只升级 Ferry 不会自动支持。如需尝试本地方案，可按[独立版 pi-ferry 示例](user-guide.zh-Hans.md#示例独立版-pi-ferry)使用私有令牌文件和回环地址上的测试模型。该命令行工具要求 Ferry 和模型服务均使用回环地址，不会回退到云服务，无需配置 Telegram。

## 监听地址选项

| `FERRY_LISTEN_HOST` | 容器内的监听地址 | 谁能访问 Ferry | 适用场景 |
| --- | --- | --- | --- |
| 不设置（默认） | 容器唯一的 IP | 通过发布在 `FERRY_HOST_IP` 上的端口，以及同一 Docker 网络里的其他容器 | 容器只接入一个网络 |
| 具体的私有 IP | 这个 IP | 同上，但限定在这个网络 | 想在多个网络中指定一个 |
| `0.0.0.0` 或 `::` | 容器的所有网卡 | 通过发布的端口，以及所有已接入网络里的容器 | 容器接入多个网络，比如代理所在的网络 |

- 使用默认值时，如果容器没有 IP 或有多个 IP，启动会失败，报错会提示可以设置 `FERRY_LISTEN_HOST`。
- 使用自带的 bridge 配置时，`0.0.0.0` 扩大的是容器内部的监听范围，不会新增宿主机端口映射。基础 Compose 配置只指定一个宿主机地址，Ferry 要求它是回环、私有或链路本地地址。接入相同网络的其他容器也可能访问该监听端口。
- 使用 `network_mode: host` 时，`ports:` 不生效，`0.0.0.0` 就是宿主机的所有网卡，启用前请核对宿主机路由及防火墙规则。使用 bridge 网络时，不要只靠宿主机防火墙来限制 Docker 发布的端口；每个映射都应显式指定宿主机 IP。
- Ferry 监听所有网卡时，都会在日志里给出警告。

### 放在反向代理后面

请使用已有的、仅能从私网访问的 TLS 代理。将 `ferry.example.com` 换成你的私网域名，在 `.env` 中设置 `FERRY_TRUSTED_ORIGIN=https://ferry.example.com`，与浏览器地址的 origin 完全一致，并保留 `FERRY_HOST_IP=127.0.0.1`。代理须保留原始 `Host`（Caddy 转发到 HTTP 后端时的默认行为）。Ferry 不读取 `X-Forwarded-*`；从 Caddy 到 Ferry 这一跳是明文 HTTP。使用当前源码版上传文件时，代理的请求体上限须能容纳 512 MiB 加上 multipart 封装。

**Caddy 在宿主机上或使用 host 网络：** 将请求转发到 Ferry 发布在回环地址的端口。如果 Ferry 不用 Docker，直接启动时加上 `-listen 127.0.0.1:42817 -trusted-origin https://ferry.example.com`，Caddyfile 相同：

```Caddyfile
ferry.example.com {
    reverse_proxy 127.0.0.1:42817
}
```

**Caddy 在 bridge 容器里：** 此时容器里的回环地址指向 Caddy 自己。保留相同的 origin 和宿主机发布地址，通过 `.env` 设置 `FERRY_LISTEN_HOST=0.0.0.0`，让 Ferry 在容器内监听所有网卡。在 `compose.yaml` 旁新增如下 `compose.override.yaml`，将 `caddy_default` 换成 Caddy 已加入的网络名（用 `docker network ls` 查看）：

```yaml
services:
  ferry:
    networks: [default, proxy]
networks:
  default: {}
  proxy:
    external: true
    name: caddy_default
```

```Caddyfile
ferry.example.com {
    reverse_proxy ferry:42817
}
```

如果用 `-f` 或 `COMPOSE_FILE` 指定文件，需要把 `compose.override.yaml` 列在最后，否则不会自动加载。请用相同的文件组合运行 `docker compose config` 核对配置，再用 `docker compose up -d` 重新创建 Ferry 服务。

#### 代理的历史验证记录

- **Observed（2026-09-14）**：宿主机代理配置已在一台 Linux 主机上实测：Caddy v2.11.3 使用 host 网络，Ferry 从 `382f194` 构建。不设可信 origin 时，经代理访问页面返回 421；设置后，Chrome 两个会话分别加入，互发文字、一张图片和一个 12 MB 视频，其他域名的 `Host` / `Origin` 被拒绝。
- bridge 容器代理配置尚未做过端到端实测。

## 约束性检查

- `go test ./...` 和 `go vet ./...` 必须保持绿色。
- 镜像构建必须编译和 Docker 之外相同的 `./cmd/ferry` 入口。
- 如果未设置 `FERRY_LISTEN_HOST` 且容器地址为空或有歧义，或者 `FERRY_HOST_IP` 不是 loopback/私有/链路本地地址，启动必须失败；Ferry 本身仍是监听地址和发布主机两者数值/私有地址的最终裁决者。
- Compose 默认发布到 loopback；部署通过未跟踪的 `.env` 文件选择局域网地址。
- CI 必须用 `deploy/upstream-release/` 下仅运行镜像的配置检查两个架构的候选镜像，覆盖重启，以及保留数据卷从源码部署切换到镜像（`scripts/image-smoke.sh`）。只有 `max1874/ferry` 的 CI 会把这些发布模板打包为 `compose.yaml` 和 `.env.example`；发布也仅限于该仓库。
- `scripts/check-compose.sh` 检查解析后的源码、兼容和发布配置。`scripts/ferry-data.sh self-test` 在临时项目中通过 `compose.yaml` 构建当前源码；它绝不能去测一个拉取来的镜像。
- `git diff --check` 和一次完整文件的安全评审是发布门槛。

## 决策

- **Decided（Max，2026-09-13，issue #1）**：现在支持运维者自己运行的 TLS 反向代理，通过 `FERRY_TRUSTED_ORIGIN` / `-trusted-origin` 配置。监听规则不变：代理连到发布端口或容器地址，因此不需要绑定通配地址。对于经代理转发的浏览器写请求，配置的 origin 是 `Host` 和 `Origin` 的额外匹配条件，不会禁用正常的局域网或回环直连。Ferry 忽略 `X-Forwarded-*`。
- **Decided（Max，2026-09-14）**：监听地址由部署者选择。`FERRY_LISTEN_HOST` 默认仍是容器唯一的 IP，也可以设成具体的私有 IP，或 `0.0.0.0` / `::`。不用 Docker 时，`-lan` 现在接受 `0.0.0.0` 和 `[::]`；不带 `-lan` 时 Ferry 仍然只监听 loopback。这条决定取代下文 2026-08-30 对 `0.0.0.0` 的否决。
- **Decided（Max，2026-09-14）**：部署改用已发布的 `ghcr.io/max1874/ferry:<version>` 镜像，支持 `linux/amd64` 和 `linux/arm64`；当时用 `compose.build.yaml` 从源码构建。如今发布包仍可用 `FERRY_IMAGE` 选择版本，当前源码则无需覆盖配置即可在本地构建。详见[发布流程](release-process.zh-Hans.md)。
- **Observed**：镜像的构建阶段在构建机自己的平台上交叉编译（`CGO_ENABLED=0`），所以 `arm64` 镜像不会在模拟环境里编译 Go。
- **Observed**：Ferry 的 Go 进程同时内嵌 Web UI 和 API，并把 SQLite 和 blob 持久化在 `-data-dir` 下。
- **Observed（2026-08-30；2026-09-14 已被取代）**：Ferry 当时即使在 LAN 模式下也拒绝通配监听，普通的 bridge 容器因此不能绑定 `0.0.0.0`。
- **Recommended，在用户授权执行的前提下选定**：使用 bridge 网络，启动时取出容器唯一的 IPv4 地址，让 Ferry 绑定这个私有地址，并只发布到配置的宿主机局域网地址。
- **Rejected**：host 网络会让 OrbStack 的转发边界变得隐式，而且发布时不带 host-IP 映射。
- **Rejected（2026-08-30；2026-09-14 已被取代）**：允许 `0.0.0.0` 会仅仅为了部署方便而削弱一条已测试的安全边界。出现了单 IP 监听无法支持的真实部署后，这条否决被推翻：代理容器在第二个 Docker 网络里（issue #1）。

## 历史：2026-08-30 的测试服务器交付

> 准入方式在 2026-08-30 已改变：当前的 Ferry 直接加入，并可选使用在 Web 设置里配置的密码。下文关于配对码的旅程记录是历史部署证据；当前的接入合约以 `docs/password-access.md` 为准。部署变量不设置产品密码。在当前源码中，`FERRY_AI_OPERATOR_DEVICE_IDS` 还可限制 AI 操作权限。

### 交付记录

- 历史状态：2026 年 8 月的记录将测试服务器标为 `deployed`（已部署）；这不是当前可用性检查。免密码或可选密码准入下的跨设备复验见[发布就绪记录](release-readiness.zh-Hans.md)。
- 对象：最初的容器部署；下面的配对码检查清单只作为原始容器边界的历史证据保留。
- 需求（2026-08-30）：在测试服务器上用 Docker 运行 Ferry Server 和 Web，使用高位端口而不是 8080。
- 完成标准：Web 和 iPhone 通过 `http://192.168.1.20:42817` 互发真实消息，容器重启后数据仍在。
- 当时不做：TLS、域名、反向代理、公网暴露，以及迁移笔记本上的临时测试数据。
- 深度：contract，因为部署必须保持 Ferry 的已鉴权局域网监听边界。
- 预算：Dockerfile、Compose、`.dockerignore`、部署文档和直接必要的测试；不改 API 或数据库。
- **Observed**：测试服务器是 arm64，地址 `192.168.1.20`，运行 OrbStack Docker 29.4.0 / Compose 5.1.2，预检时 42817 端口未被占用。
- **Observed**：前一个项目的部署使用 Compose、命名数据卷、`restart: unless-stopped` 和 host 网络。

```text
iPhone / browser
      |
      | http://192.168.1.20:42817
      v
Test server host-IP port mapping
      |
      v
Ferry container private IPv4:42817
      |
      +-- embedded Web + authenticated API
      +-- /data named volume (SQLite + blobs)
```

一句话说明：这一步为现有的 Ferry Server + Web UI 组合加了一个可重复的容器打包方式。容器保留 Ferry「只监听具体私有地址」的规则，同时在测试服务器上暴露一个可配置的高位端口。如果地址接线或数据卷配错，设备会连不上，或者重启后数据消失。

### 配对时代的检查清单

1. **REQUESTED** — `docker compose config` 解析出宿主端口 42817 和持久化的 `/data` 数据卷。
2. **DESIGN_NECESSARY** — 运行中的进程绑定一个具体的容器私有 IP，而 Docker 只发布 `192.168.1.20:42817`；既有测试仍然拒绝通配绑定。
3. **REPO_REQUIRED** — `go test ./...`、`go vet ./...`、镜像构建和 `git diff --check` 通过。
4. **REQUESTED 旅程** — 真实浏览器在 `http://192.168.1.20:42817` 领取 bootstrap code，生成第二个 code，真实 iPhone 领取它。
5. **REQUESTED 旅程** — 浏览器发给 iPhone、iPhone 发给浏览器的消息，在两端都以完全相同的正文出现。
6. **REPO_REQUIRED** — `docker compose restart` 之后，已配对身份、消息和存储的文件都还在，并且不会签发新的 bootstrap code。
7. **DESIGN_NECESSARY kill probe** — 发布一个不同的/未配置的端口不会让已接受的 URL 成功；停掉容器会让旅程不可用。
8. **REPO_REQUIRED** — 对抗式自审和全新零上下文合约评审都没有未解决的 P0/P1/P2。

### 配对时代的旅程预期

- 浏览器入口：打开 `/` 显示 Ferry 的配对页面，而不是 API 错误或其他服务。
- Bootstrap：第一次成功领取返回一个 Web 设备身份；重放该 code 被拒绝。
- 第二台设备：Web 创建一个新的一次性 code；iPhone 配对后显示时间线，而不是一直停在连接中。
- 互发：浏览器发送 `from web via test-server 42817`，iPhone 显示完全相同的文字。iPhone 发送 `from iphone via test-server 42817`，Web 显示完全相同的文字。
- 重启：同一个 URL 恢复访问，两个 token 都仍有效，两条消息原样都在。

### 构建与评审记录

- `docker compose config` 默认使用 `127.0.0.1:42817` 和命名数据卷 `ferry-data:/data`；测试服务器未跟踪的 `.env` 明确发布到 `192.168.1.20:42817`。
- 本地和测试服务器的多阶段构建都通过。运行中的测试服务器容器报告用户 `ferry`、状态 `running`、容器 IP `192.168.148.2`、宿主映射 `192.168.1.20:42817->42817/tcp`。
- 重建后的容器返回 HTTP 200，真实 Web 会话从命名数据卷中保留了已配对身份和消息。Server 日志写明了具体的私有监听地址和可信 HTTP 警告。
- 在改成只允许四位数字的 UI 之前，Web/iPhone 互发产生了完全一致的消息 `from web via test-server 42817` 和 `hiho`；更新后的 iPhone 构建已安装，新的四位数字领取等待用户手动确认。
- 配对合约攻击和 13 项作者评审记录在 `docs/four-digit-pairing.md`；全新零上下文评审仍是 push 前的最后一道门。
- 一次独立评审发现：即使进程绑定的是私有 bridge IP，Docker 发布仍可能指向公网主机。运行时现在会校验 `-published-host`；一个带敌意公网 IP 的容器探针在监听之前就退出，而一个合法的 loopback 冒烟容器以 `ferry` 身份运行并返回 HTTP 200。
- 严格的无空白 PIN 归一化上线后，测试服务器重建了镜像 `sha256:209283f…`，用同一个命名数据卷重新创建容器，并在配置的局域网 URL 返回 HTTP 200。
