# 发布流程

> [English](release-process.md) | 简体中文

Ferry 的发布工作流只从 [max1874/ferry](https://github.com/max1874/ferry) 发布。本文记录的最新版本是 [v1.0.5](releases/1.0.5.zh-Hans.md)，其 Compose 部署包指定该版本的镜像。要运行 1.0.5 之后新增的功能，请按[使用指南](user-guide.zh-Hans.md)从当前源码构建。下文带日期的清单记录维护者当时对相应版本的观察。标签能确认源码和配置，不能证明当前下载或商店可用性、签名、CI 结果或设备测试结果。账号密钥永远不写在这里。

## 发布身份

- **Decided（Max，2026-09-14）**：首个版本是 `1.0.0`，标签 `v1.0.0`。版本号固定、手动发布；不发布滚动的 `edge` 或 `latest` 标签。
- **Decided（Max，2026-11-01）**：在原有 Server + Web 发布基础上，包含镜像、部署包和正式签名的 Android APK。iOS 继续通过 TestFlight/App Store 单独分发，不在 GitHub Release 附加 IPA。Android 和 iOS 保持各自的 App 版本号和构建号。
- 镜像：`ghcr.io/max1874/ferry:<version>`，支持 `linux/amd64` 和 `linux/arm64`，是同一个多架构索引。镜像通过 `org.opencontainers.image.revision` 记录源码提交。
- Compose 下载包：`ferry-<version>-docker-compose.tar.gz`，内含 `ferry/` 目录，里面是 `compose.yaml`、`.env.example` 和 `scripts/ferry-data.sh`。它是配置文件，不是程序本身；可以运行的程序是镜像。工作流不附加单独的校验值文件；`SHA256SUMS` 仅供 CI 候选产物内部使用。
- **Decided（Max，2026-09-14）**：GitHub Release 正文使用英文：`docs/releases/<version>.md` 去掉标题和语言切换行，后面附上中文说明的链接，以及一行写有镜像摘要、提交和 CI run 的小字。说明开头先讲清楚该下载哪个文件。
- 手动添加的 Android 附件：`FerryDrop-<App版本>-<versionCode>.apk`。CI 构建的是 debug APK；两个工作流都不签署或附加发布 APK。应选用稳定发布签名包，并记录真机实际验收的范围。发布草稿之前用 `gh release upload` 上传，下载后核对字节和证书与已验收安装包一致。不上传 debug 包、验证驱动包、App 数据或签名材料。旧开发包签名不同时需要用户自行重装，不能宣称可直接覆盖升级。
- Workflow 认证：只使用仓库的 `GITHUB_TOKEN`。所有 action 都固定到提交 SHA。
- **Decided（Max，2026-09-15）**：CI 只在手动启动（`workflow_dispatch`）时运行，推送和 pull request 都不会触发。

## 从候选到正式发布

1. **先准备发布提交。** 本工作区只运行发布镜像的 `compose.yaml` 及其 `.env.example` 位于 `deploy/upstream-release/` 下。将两处镜像都设为 `ghcr.io/max1874/ferry:<version>`，`scripts/check-repo.sh` 会检查是否一致。在启动候选 CI 之前先提交模板和双语发布说明。历史标签从根目录打包这两个文件；现在根目录的配置从源码构建 `xalalau/ferry:local`，不使用 `FERRY_IMAGE`。
2. **在 `main` 上构建候选。** 获授权的维护者运行 `gh workflow run ci.yml -R max1874/ferry --ref main`。`image` 任务核对 amd64/arm64 镜像索引与 OCI 归档，使用发布配置分别启动两个平台，并检查重启以及从源码部署切换到镜像后设备身份、文字、文件字节和密码是否保留。只有满足 `github.repository == 'max1874/ferry'` 时才会打包并上传 `ferry-candidate`。产物包含 `ferry-image.oci.tar`、`ferry-deploy.tar.gz`、`candidate.json`（提交、ref、run、摘要、平台）和 `SHA256SUMS`。
3. **在下方清单里记录验收证据**，并取得 Max 的明确发布授权。
4. **运行 workflow**，传入版本号和 `main` 上成功的 CI run：

   ```bash
   # 将 VERSION 设为尚未使用的 x.y.z 版本号，CI_RUN_ID 设为CI run 的数字 ID。
   gh workflow run release.yml -R max1874/ferry --ref main \
     -f version="${VERSION:?Set VERSION}" -f ci_run_id="${CI_RUN_ID:?Set CI_RUN_ID}"
   ```

   以下条件任一不满足，workflow 就会拒绝继续：该 run 是 `main` 上成功的 `CI` run（校验接受 `workflow_dispatch` 或 `push`，不检查日期；当前 CI 只能手动启动）；它的提交仍在 `main` 上；该版本还没有 Release 或标签；产物校验值和摘要与记录一致；部署包指向所请求的镜像。它不重新构建，直接推送归档里的镜像并保留摘要，然后重新读取 registry 里的摘要。该版本已经以不同摘要存在时拒绝，不会覆盖；摘要相同则允许重跑继续。
5. **包的可见性。** 如果匿名拉取是因包不公开而失败，请在包设置里将其设为 Public，再重跑工作流。仅凭拉取失败不能断定原因。
6. **匿名拉取。** workflow 使用空的 Docker 客户端配置，按标签拉取两个架构，确认都解析到发布的摘要，并在每个架构上跑一遍容器旅程。
7. **Release 草稿。** workflow 在候选提交上创建 `v<version>` 的 Release 草稿，附带 Compose 下载包、链接到中文说明的英文正文、镜像摘要和 CI run。发布之前附加已验收的 Android APK。发布草稿需要 Max 明确授权（可以授权代理代为发布），同时创建标签。
8. **把 README 指向新版本。** 发布之后，先确认镜像能匿名拉取、Compose 下载地址能访问，再更新中英文 README 中的稳定版下载地址和固定版本的镜像名。`FERRY_IMAGE` 用于在发布包中选择版本，不用于源码构建。在此之前 README 继续指向上一个版本，绝不指向尚未发布的下载。
9. **发布之后**，更新 `SECURITY.md`、`CONTRIBUTING.md` 及其中文版里关于受支持版本的表述。

## 1.0.0 交付清单

2026-09-14 冻结。以下是发布时的状态（包括暂缓和跳过的项目），并非对当前源码的检查。

| # | 项目 | 状态 |
| --- | --- | --- |
| 1 | Web：空时间线引导和 **Connect another device**；Devices 页的连接区域，包括地址、复制、本地二维码和私有网络说明；仅本机地址显示提示而不是二维码 | 已实现；加入和传送旅程已在真实浏览器里通过（第 9 项）；第 10 项的边界情况已跳过 |
| 2 | 启动日志分别写出监听地址和浏览器访问地址 | 已实现；CI 容器旅程会断言 loopback 提示 |
| 3 | `compose.yaml` 拉取镜像；`compose.build.yaml` 构建源码；`.env.example` 保存镜像和网络配置 | 已实现 |
| 4 | CI 构建、启动并检查两个架构，针对当前源码检查源码到镜像的升级和备份恢复自检，并保留候选 | done（2026-09-14）：发布 run 34818862090 接受了 `84c355b` 上成功的 CI push run 作为候选 |
| 5 | 发布 workflow：核对 run 和产物、不重新构建、不覆盖、匿名拉取、Release 草稿 | done（2026-09-14）：发布 run 34818862090 推送了 `84c355b` 候选，并创建了 Release 草稿 |
| 6 | README 和本文提供中英文；产品核心记录首次使用旅程 | done |
| 7 | 隔离部署：按 README 从空目录安装，重启保留数据，现有源码部署切换到镜像，备份与恢复 | done（2026-09-14），有限定：在一台已装好 Docker、没有任何 Ferry 容器、数据卷或镜像的 arm64 macOS 主机上，从已发布的 Compose 下载包开始，在空目录里按 README 快速开始操作。第 1–5 步约 13 秒，拉取了已发布的 `linux/arm64` 镜像，日志给出要打开的局域网地址。另一台电脑上的浏览器直接加入，Devices 页显示了二维码；另一个隔离的浏览器会话也加入，两者之间互传了文字、一张图片和一个文件，下载的文件逐字节一致。重启之后，再执行 README 的备份和恢复命令，两个会话都保持加入，消息都在。走查的人本来就熟悉 Ferry，所以看不出新用户会卡在哪里（见「1.0.0 之后」）。未覆盖：手机（见第 9 项）、复制控件、访问密码，以及源码部署的迁移（由 CI 覆盖） |
| 8 | 取自最终候选的真实桌面和手机截图，以及约 15 秒的传送动图，单个文件小于 3 MiB | 暂缓（Max，2026-09-14）；README 保留现有截图 |
| 9 | 真实电脑和手机浏览器：扫码加入、发送并复制文字、图片预览、文件下载，覆盖无密码和有密码；逐一记录设备和浏览器 | done（Max，2026-09-14）：在测试服务器上以 host 网络部署的 `84c355b` 上，iPhone 相机扫码后打开 Safari 并加入；以 Mac 浏览器作为另一台设备，发送并复制文字、图片预览和文件下载在无密码和有密码两种状态下都通过。具体的 iPhone 型号、iOS 版本和桌面浏览器没有记录。当时原生 App 没有扫码入口；本次扫码通过 Safari 加入 |
| 10 | 仅本机提示、IPv4、IPv6、私有代理域名、复制失败、二维码失败、离线与重连 | 按 Max 的决定跳过（2026-09-14）；未验证 |
| 11 | 包设为 Public，匿名拉取两个架构 | done（2026-09-14）：包本来就是公开的。发布 run [34818862090](https://github.com/max1874/ferry/actions/runs/34818862090) 不带凭据拉取了两个架构，并在每个架构上跑了容器旅程；在 CI 之外匿名请求清单，也返回了 `linux/amd64` 和 `linux/arm64`，摘要为 `sha256:3eba51a1d91902543afd91c8f2c3eed85deb450d291a20d6b5599402e41a5bce`，与 CI 候选的摘要一致 |
| 12 | Max 授权并发布 Release 草稿 | done（Max，2026-09-14T11:27Z）：`v1.0.0` 指向 `84c355b`。发布之后，附件改名为 `ferry-1.0.0-docker-compose.tar.gz`，删除了校验值文件，正文改为英文；当时新地址匿名可访问，旧地址已不可用 |
| 13 | 镜像能匿名拉取、部署包地址能访问之后，README 快速开始从源码构建切换为部署包；在此之前 README 不得指向未发布的下载 | done（2026-09-14） |

浏览器验收不是原生 App 验收，CI 里的容器运行也不是真机证据。

- **Observed（2026-09-14）**：1.0.0 构建自 `84c355b`，早于 `main` 上后来的提交。它的 Web 图标是 `360c300` 重画之前的版本。其 `compose.yaml` 设置了 `TZ: Asia/Shanghai`，但 Dockerfile 未安装 `tzdata`。新图标和移除时区默认值的改动首次出现在 1.0.1 标签。

## 1.0.1 记录

- **Observed（2026-09-15）**：`v1.0.1` 指向 `c7f10d7`，由发布 run [34922661122](https://github.com/max1874/ferry/actions/runs/34922661122) 从 CI run [34922312922](https://github.com/max1874/ferry/actions/runs/34922312922) 发布，摘要为 `sha256:a3dc11c83cc993d5408a2ed528a9f5df9c02bb0766be443d009c14b8ea5e84d5`。在 CI 之外匿名请求清单，返回了 `linux/amd64` 和 `linux/arm64`；Compose 下载地址也能匿名访问。这是第一次从手动启动的 CI run 发布。
- **Observed（2026-09-15）**：1.0.1 的第一次 CI run 在 Android 构建之前就失败了。`setup-android` 默认安装 `tools platform-tools`，而 `sdkmanager` 当时报 `Failed to find package 'tools'`；同一个 runner 镜像前一天还通过，所以变的是 SDK 仓库，不是 Ferry。标签中的修复将 setup action 的 `packages` 输入改为 `platform-tools`；CI 仍有单独步骤安装 SDK 平台和构建工具。
- **Observed（2026-09-15）**：在一台 arm64 macOS 主机上，用一个隔离的 Compose 项目、只监听 loopback，按 1.0.1 发布说明从 1.0.0 升级到 1.0.1。先在 1.0.0 上创建一台设备、一条文字、一个 200 KB 的文件和访问密码，再执行说明里的备份、改镜像、pull 和 `up -d`。升级到 1.0.1 后，设备 token 仍然有效，消息列表完全一致，下载的文件 SHA-256 一致，错误密码被拒绝（401），正确密码可以加入（201），日志显示了新的容器内监听地址那一行。旧 `compose.yaml` 里留着的 `TZ` 行没有造成问题。未覆盖：用这份备份恢复、手机，以及 amd64。

## 1.0.2 记录

- **Observed（2026-10-13）**：`v1.0.2` 指向 `209e477`，由发布 run [38364727661](https://github.com/max1874/ferry/actions/runs/38364727661) 从 CI run [38363293046](https://github.com/max1874/ferry/actions/runs/38363293046) 发布，摘要为 `sha256:43daceb1059f0e3d287141e6372d0699d8aa6b23e30a1defc788735db3bf471a`。Max 于 2026-10-13 授权发布并由代理点击发布。在 CI 之外匿名请求清单，返回的就是这个摘要；Compose 下载地址也能匿名访问。
- **Observed（2026-10-13）**：Server 和 Web 的改动是下载链接（`docs/web-download-links.zh-Hans.md`）；用 `8371f22` 构建的镜像，桌面 Chrome 下载下来的文件 SHA-256 与原文件一致。Max 免除了安卓内置浏览器的检查。
- **Observed（2026-10-13）**：维护者自己的部署先用 `scripts/ferry-data.sh` 备份，再在同一个数据卷上从 1.0.0 经本地 `main` 构建换到已发布的 1.0.2 镜像；容器报告的 revision 是 `209e477`，并提供新版 Web 应用。

## 1.0.3 记录

- **Observed（2026-10-19）**：`v1.0.3` 指向 `871b592`，由发布 run [39216949492](https://github.com/max1874/ferry/actions/runs/39216949492) 从 CI run [39215682042](https://github.com/max1874/ferry/actions/runs/39215682042) 发布，摘要为 `sha256:881e9273d6ffa3b9d34b8f66b00b39e85fbd0614c574d18d3138a05054def09f`。Max 授权发布并由代理点击发布。在 CI 之外匿名请求清单，返回的就是这个摘要；Compose 下载地址也能匿名访问。
- **Observed（2026-10-19）**：Web 的改动是图片加载中的样式，以及重试和 60 秒超时（`9a68b8c`）。用 `9a68b8c` 构建的本地 Server、桌面 Chrome，在页面里把图片请求挂住：浅色和深色都显示转圈而不是破图图标；挂住期间重新连接，图片在第二次请求时加载出来；挂住超过 60 秒的请求变成文件卡片。
- **Observed（2026-10-19）**：维护者自己的部署先用 `scripts/ferry-data.sh` 备份，再在同一个数据卷上从 1.0.2 换到 1.0.3；容器报告的 revision 是 `871b592`，并提供新版 Web 应用。

## 1.0.4 记录

- **Observed（2026-11-01）**：`v1.0.4` 指向 `b9709da569837c5215371018456e763b64314ce6`，由代理在 Max 明确授权下发布。[CI 41311622932](https://github.com/max1874/ferry/actions/runs/41311622932) 的五个 job 全部通过；[发布 41312302524](https://github.com/max1874/ferry/actions/runs/41312302524) 以 `sha256:f831a92a18bc9c37219db4840a608ef7afc04f071f1d44b30054fa79d517f0e6` 发布候选。在 CI 外匿名读取 registry，摘要和两个架构一致；匿名下载两个附件，字节均与已发布内容一致。Compose 部署包指向 `ghcr.io/max1874/ferry:1.0.4`。
- **Observed（2026-11-01）**：在隔离的 OrbStack 容器运行已发布的 `linux/arm64` 镜像。两个设备身份收到文字和原字节文件；接收方撤回两者，增量撤回列出两个 ID，重复撤回成功，旧文件地址和已签发票据均返回 404。在相同存储上重启后，撤回内容仍不存在，后续正常发送的文字仍保留，文件 blob 已删除，被动日志显示正常启动。第一次观察使用的动态宿主端口被 Docker 在重启时重新分配；读取新映射后恢复访问，无需修改产品。CI 另行运行过两个架构，本次运行观察只覆盖 arm64。
- **Observed（2026-11-01）**：据维护者记载，`FerryDrop-1.0.0-2.apk` 是已在 Android 真机安装和验证的稳定发布签名包，来自 `36703f0`，该提交到发布候选之间没有 Android 源码变更。草稿与公开下载的 SHA-256 都是 `17926d542cf3bc06265ae02547b51a41fdc0744a9cf7309b714ef64434b1ea8a`；证书 SHA-256 为 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`。发布前已经观察到真实 Android 发送、文件原字节下载和跨设备撤回。据当时的发布说明，内部 TestFlight 构建为 `1.0.1 (1)`；实际 iPhone 的撤回验收当时明确暂缓。本次 GitHub 发布没有改动现用部署或设备，也未在本机运行测试或检查套件。

## 1.0.5 记录

- **实测（2026-11-02）**：`v1.0.5` 指向 `6f5315f57212babe8a040c0db41bd83b88994dca`，由 agent 在 Max 明确授权（“没事直接发吧”）后发布。[CI 41371139439](https://github.com/max1874/ferry/actions/runs/41371139439) 五个任务全部通过；[release 41371544665](https://github.com/max1874/ferry/actions/runs/41371544665) 发布了该候选。CI 之外，镜像仓库为 `ghcr.io/max1874/ferry:1.0.5` 列出 `linux/amd64` 和 `linux/arm64`，Release 页面、Compose 下载和 APK 下载都可匿名访问。
- **实测（2026-11-02）**：`FerryDrop-1.0.1-3.apk`（SHA-256 `ae6f02698546f7a0c1e0a0eaffd2f4adc45565e52c378d37946a8fe754b1154f`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.0 (2) 相同）已在真实 Android 手机上覆盖 1.0.0 (2) 安装，从手机拉回的 APK 与附件下载逐字节一致。当时手机连不上它的服务器，没有用真实消息看到新的 Android 时间线；Max 选择照常发布。Web 和 iOS 模拟器的观察见发版说明。

## 1.0.0 之后

当时的后续计划是请三位新用户各自按 README 独立部署 Ferry，记录耗时及遇到的困难，不收集遥测。本文未记载这项计划的结果。
