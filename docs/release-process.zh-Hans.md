# 发布流程

> [English](release-process.md) | 简体中文

本文负责 Ferry 的发布身份、CI 候选如何成为正式版本，以及 1.0.0 的验收记录。账号密钥永远不写在这里。

## 发布身份

- **Decided（2026-09-14）**：首个版本是 `1.0.0`，标签 `v1.0.0`。版本号固定、手动发布；不发布滚动的 `edge` 或 `latest` 标签。
- **Decided（2026-11-01）**：在原有 Server + Web 发布基础上，包含镜像、部署包和正式签名的 Android APK。iOS 继续通过 TestFlight/App Store 单独分发，不在 GitHub Release 附加 IPA。
- **Decided（2026-12-27）**，取代 App 各用各的版本号：所有部分共用一个版本号。发布时只要包含 App，就两个 App 一起发，并直接使用这次 Ferry 发布的版本号，跳过中间的号：Ferry 是 1.0.15、App 是 1.0.10 时，下一次这样的发布，Ferry、Android 和 iOS 都是 1.0.16。只改 Server 或 Web 应用的发布不动 App。构建号（`versionCode`、`CURRENT_PROJECT_VERSION`）仍各自递增。
- 镜像：`ghcr.io/max1874/ferry:<version>`，支持 `linux/amd64` 和 `linux/arm64`，是同一个多架构索引。镜像通过 `org.opencontainers.image.revision` 记录源码提交。
- Compose 下载包：`ferry-<version>-docker-compose.tar.gz`，内含 `ferry/` 目录，里面是 `compose.yaml`、`.env.example` 和 `scripts/ferry-data.sh`。它是配置文件，不是程序本身；可以运行的程序是镜像。GitHub 会显示每个附件的 SHA-256，所以不再单独提供校验值文件。
- **Decided（2026-09-14）**：GitHub Release 正文使用英文：`docs/releases/<version>.md` 去掉标题和语言切换行，后面附上中文说明的链接，以及一行写有镜像摘要、提交和 CI run 的小字。说明开头先讲清楚该下载哪个文件。
- Android 下载包：`FerryDrop-<App版本>-<versionCode>.apk`，使用已在真机验收的稳定发布签名包。发布草稿之前用 `gh release upload` 上传，下载后核对字节和证书与已验收安装包一致。不上传 debug 包、验证驱动包、App 数据或签名材料。旧开发包签名不同时需要用户自行重装，不能宣称可直接覆盖升级。
- Workflow 认证：只使用仓库的 `GITHUB_TOKEN`。所有 action 都固定到提交 SHA。
- **Decided（2026-09-15）**：CI 只在手动启动（`workflow_dispatch`）时运行，推送和 pull request 都不会触发。

### iOS 分享扩展

为主应用及 `com.max1874.ferrydrop.Share` 配置签名。在两个 target 上都启用 App Group `group.com.max1874.ferrydrop.share`，并让扩展可以读取已有的 `$(AppIdentifierPrefix)com.max1874.ferrydrop` 钥匙串访问组。应用和内嵌扩展的版本号及构建号应保持一致。分发前核对两者签名后的权限，在已配置的真机上把 PDF 和照片分别分享至不同时间线。检查一次失败的分享和下载后的文件字节。

## 从候选到正式发布

1. **CI 构建候选。** 用 `gh workflow run ci.yml --ref main` 在 `main` 上手动启动 CI。它的 `image` job 会一次构建两个架构，检查本地 registry 和 OCI 归档里是同一个索引摘要，通过 `compose.yaml` 分别启动两个架构，让设备、文字、文件和密码挺过一次重启，并把源码构建的部署切换到镜像而不丢数据。它上传 `ferry-candidate`：OCI 归档、部署包、`candidate.json`（提交、ref、run、摘要、平台）和 `SHA256SUMS`。
2. **版本文件已经写好版本号。** `compose.yaml` 和 `.env.example` 默认使用 `ghcr.io/max1874/ferry:<version>`，`scripts/check-repo.sh` 保证两者一致。选定候选之前，先用一个提交更新两者并加入发布说明；这次发布包含 App 时，同时把 `android/app/build.gradle.kts` 和 `ios/Ferry/Ferry.xcodeproj/project.pbxproj` 改成同一个版本号。
3. **在下方发布记录里记录验收证据**；合入 `main` 本身就是发版授权。
4. **运行 workflow**，传入版本号和 `main` 上成功的 CI run：

   ```bash
   gh workflow run release.yml -f version=1.0.0 -f ci_run_id=<run id>
   ```

   以下条件任一不满足，workflow 就会拒绝继续：该 run 是 `main` 上成功的 `CI` run（手动启动的，或 2026-09-15 之前由推送触发的）；它的提交仍在 `main` 上；该版本还没有 Release 或标签；产物校验值和摘要与记录一致；部署包指向所请求的镜像。它不重新构建，直接推送归档里的镜像并保留摘要，然后重新读取 registry 里的摘要。该版本已经以不同摘要存在时拒绝，不会覆盖；摘要相同则允许重跑继续。
5. **仅首次发布：把包设为公开。** GitHub 新建的容器包默认是私有的。这时 workflow 会在匿名拉取一步失败，并给出包设置页的链接。把包设为 Public 后重跑 workflow。
6. **匿名拉取。** workflow 使用空的 Docker 客户端配置，按标签拉取两个架构，确认都解析到发布的摘要，并在每个架构上跑一遍容器旅程。
7. **Release 草稿。** workflow 在候选提交上创建 `v<version>` 的 Release 草稿，附带 Compose 下载包、链接到中文说明的英文正文、镜像摘要和 CI run。发布之前附加已验收的 Android APK。发布草稿会创建标签。`main` 每次合入都按此发布，不再另行请求批准（2026-12-19 决定，见 `AGENTS.md`）。
8. **把 README 指向新版本。** 发布之后，先确认镜像能匿名拉取、Compose 下载地址能访问，再修改中英文 README 里的版本号：下载命令、快速开始里提到的镜像，以及配置项表里 `FERRY_IMAGE` 的默认值。在此之前 README 继续指向上一个版本，绝不指向尚未发布的下载。
9. **发布之后**，更新 `SECURITY.md`、`CONTRIBUTING.md` 及其中文版里关于受支持版本的表述。

## 1.0.0 交付清单

2026-09-14 冻结。状态取值：`done` 并附证据，`pending` 并注明负责人，或 `blocked`。

| # | 项目 | 状态 |
| --- | --- | --- |
| 1 | Web：空时间线引导和 **Connect another device**；Devices 页的连接区域，包括地址、复制、本地二维码和私有网络说明；仅本机地址显示提示而不是二维码 | 已实现；加入和传送旅程已在真实浏览器里通过（第 9 项）；第 10 项的边界情况已跳过 |
| 2 | 启动日志分别写出监听地址和浏览器访问地址 | 已实现；CI 容器旅程会断言 loopback 提示 |
| 3 | `compose.yaml` 拉取镜像；`compose.build.yaml` 构建源码；`.env.example` 保存镜像和网络配置 | 已实现 |
| 4 | CI 构建、启动并检查两个架构，针对当前源码检查源码到镜像的升级和备份恢复自检，并保留候选 | done（2026-09-14）：发布 run 34818862090 接受了 `84c355b` 上成功的 CI push run 作为候选 |
| 5 | 发布 workflow：核对 run 和产物、不重新构建、不覆盖、匿名拉取、Release 草稿 | done（2026-09-14）：发布 run 34818862090 推送了 `84c355b` 候选，并创建了 Release 草稿 |
| 6 | README 和本文提供中英文；产品核心记录首次使用旅程 | done |
| 7 | 隔离部署：按 README 从空目录安装，重启保留数据，现有源码部署切换到镜像，备份与恢复 | done（2026-09-14），有限定：在一台已装好 Docker、没有任何 Ferry 容器、数据卷或镜像的 arm64 macOS 主机上，从已发布的 Compose 下载包开始，在空目录里按 README 快速开始操作。第 1–5 步约 13 秒，拉取了已发布的 `linux/arm64` 镜像，日志给出要打开的局域网地址。另一台电脑上的浏览器直接加入，Devices 页显示了二维码；另一个隔离的浏览器会话也加入，两者之间互传了文字、一张图片和一个文件，下载的文件逐字节一致。重启之后，再执行 README 的备份和恢复命令，两个会话都保持加入，消息都在。走查的人本来就熟悉 Ferry，所以看不出新用户会卡在哪里（见「1.0.0 之后」）。未覆盖：手机（见第 9 项）、复制控件、访问密码，以及源码部署的迁移（由 CI 覆盖） |
| 8 | 取自最终候选的真实桌面和手机截图，以及约 15 秒的传送动图，单个文件小于 3 MiB | 暂缓（2026-09-14）；README 保留现有截图 |
| 9 | 真实电脑和手机浏览器：扫码加入、发送并复制文字、图片预览、文件下载，覆盖无密码和有密码；逐一记录设备和浏览器 | done（2026-09-14）：在测试服务器上以 host 网络部署的 `84c355b` 上，iPhone 相机扫码后打开 Safari 并加入；以 Mac 浏览器作为另一台设备，发送并复制文字、图片预览和文件下载在无密码和有密码两种状态下都通过。具体的 iPhone 型号、iOS 版本和桌面浏览器没有记录。原生 App 没有扫码入口，扫码总是通过 Safari 加入 |
| 10 | 仅本机提示、IPv4、IPv6、私有代理域名、复制失败、二维码失败、离线与重连 | 按决定跳过（2026-09-14）；未验证 |
| 11 | 包设为 Public，匿名拉取两个架构 | done（2026-09-14）：包本来就是公开的。发布 run [34818862090](https://github.com/max1874/ferry/actions/runs/34818862090) 不带凭据拉取了两个架构，并在每个架构上跑了容器旅程；在 CI 之外匿名请求清单，也返回了 `linux/amd64` 和 `linux/arm64`，摘要为 `sha256:3eba51a1d91902543afd91c8f2c3eed85deb450d291a20d6b5599402e41a5bce`，与 CI 候选的摘要一致 |
| 12 | 维护者授权并发布 Release 草稿 | done（2026-09-14T11:27Z）：`v1.0.0` 指向 `84c355b`。发布之后，附件改名为 `ferry-1.0.0-docker-compose.tar.gz`，删除了校验值文件，正文改为英文；新地址匿名可访问，旧地址已不存在 |
| 13 | 镜像能匿名拉取、部署包地址能访问之后，README 快速开始从源码构建切换为部署包；在此之前 README 不得指向未发布的下载 | done（2026-09-14） |

浏览器验收不是原生 App 验收，CI 里的容器运行也不是真机证据。

- **Observed（2026-09-14）**：1.0.0 构建自 `84c355b`，早于 `main` 上后来的提交。它的 Web 应用仍是 `360c300` 重画之前的图标；它 Compose 下载包里的 `compose.yaml` 仍设置了 `TZ: Asia/Shanghai`——这是维护者本地的默认值，`main` 上已经删除，而且 Alpine 镜像里没有时区数据，这项设置本来就没有可靠效果。这两处改动要到下一个版本才会到达用户。它们已随 1.0.1 发布。

## 1.0.1 记录

- **Observed（2026-09-15）**：`v1.0.1` 指向 `c7f10d7`，由发布 run [34922661122](https://github.com/max1874/ferry/actions/runs/34922661122) 从 CI run [34922312922](https://github.com/max1874/ferry/actions/runs/34922312922) 发布，摘要为 `sha256:a3dc11c83cc993d5408a2ed528a9f5df9c02bb0766be443d009c14b8ea5e84d5`。在 CI 之外匿名请求清单，返回了 `linux/amd64` 和 `linux/arm64`；Compose 下载地址也能匿名访问。这是第一次从手动启动的 CI run 发布。
- **Observed（2026-09-15）**：1.0.1 的第一次 CI run 在 Android 构建之前就失败了。`setup-android` 默认安装 `tools platform-tools`，而 `sdkmanager` 现在报 `Failed to find package 'tools'`；同一个 runner 镜像前一天还通过，所以变的是 SDK 仓库，不是 Ferry。CI 现在只安装 `platform-tools`；setup-android v4 仍保留旧的默认值。
- **Observed（2026-09-15）**：在一台 arm64 macOS 主机上，用一个隔离的 Compose 项目、只监听 loopback，按 1.0.1 发布说明从 1.0.0 升级到 1.0.1。先在 1.0.0 上创建一台设备、一条文字、一个 200 KB 的文件和访问密码，再执行说明里的备份、改镜像、pull 和 `up -d`。升级到 1.0.1 后，设备 token 仍然有效，消息列表完全一致，下载的文件 SHA-256 一致，错误密码被拒绝（401），正确密码可以加入（201），日志显示了新的容器内监听地址那一行。旧 `compose.yaml` 里留着的 `TZ` 行没有造成问题。未覆盖：用这份备份恢复、手机，以及 amd64。

## 1.0.2 记录

- **Observed（2026-10-13）**：`v1.0.2` 指向 `209e477`，由发布 run [38364727661](https://github.com/max1874/ferry/actions/runs/38364727661) 从 CI run [38363293046](https://github.com/max1874/ferry/actions/runs/38363293046) 发布，摘要为 `sha256:43daceb1059f0e3d287141e6372d0699d8aa6b23e30a1defc788735db3bf471a`。2026-10-13 获得发布授权，由代理点击发布。在 CI 之外匿名请求清单，返回的就是这个摘要；Compose 下载地址也能匿名访问。
- **Observed（2026-10-13）**：Server 和 Web 的改动是下载链接（`docs/web-download-links.zh-Hans.md`）；用 `8371f22` 构建的镜像，桌面 Chrome 下载下来的文件 SHA-256 与原文件一致。安卓内置浏览器的检查已免除。
- **Observed（2026-10-13）**：维护者自己的部署先用 `scripts/ferry-data.sh` 备份，再在同一个数据卷上从 1.0.0 经本地 `main` 构建换到已发布的 1.0.2 镜像；容器报告的 revision 是 `209e477`，并提供新版 Web 应用。

## 1.0.3 记录

- **Observed（2026-10-19）**：`v1.0.3` 指向 `871b592`，由发布 run [39216949492](https://github.com/max1874/ferry/actions/runs/39216949492) 从 CI run [39215682042](https://github.com/max1874/ferry/actions/runs/39215682042) 发布，摘要为 `sha256:881e9273d6ffa3b9d34b8f66b00b39e85fbd0614c574d18d3138a05054def09f`。获得发布授权，由代理点击发布。在 CI 之外匿名请求清单，返回的就是这个摘要；Compose 下载地址也能匿名访问。
- **Observed（2026-10-19）**：Web 的改动是图片加载中的样式，以及重试和 60 秒超时（`9a68b8c`）。用 `9a68b8c` 构建的本地 Server、桌面 Chrome，在页面里把图片请求挂住：浅色和深色都显示转圈而不是破图图标；挂住期间重新连接，图片在第二次请求时加载出来；挂住超过 60 秒的请求变成文件卡片。
- **Observed（2026-10-19）**：维护者自己的部署先用 `scripts/ferry-data.sh` 备份，再在同一个数据卷上从 1.0.2 换到 1.0.3；容器报告的 revision 是 `871b592`，并提供新版 Web 应用。

## 1.0.4 记录

- **Observed（2026-11-01）**：`v1.0.4` 指向 `b9709da569837c5215371018456e763b64314ce6`，由代理在明确授权下发布。[CI 41311622932](https://github.com/max1874/ferry/actions/runs/41311622932) 的五个 job 全部通过；[发布 41312302524](https://github.com/max1874/ferry/actions/runs/41312302524) 以 `sha256:f831a92a18bc9c37219db4840a608ef7afc04f071f1d44b30054fa79d517f0e6` 发布候选。在 CI 外匿名读取 registry，摘要和两个架构一致；匿名下载两个附件，字节均与已发布内容一致。Compose 部署包指向 `ghcr.io/max1874/ferry:1.0.4`。
- **Observed（2026-11-01）**：在隔离的 OrbStack 容器运行已发布的 `linux/arm64` 镜像。两个设备身份收到文字和原字节文件；接收方撤回两者，增量撤回列出两个 ID，重复撤回成功，旧文件地址和已签发票据均返回 404。在相同存储上重启后，撤回内容仍不存在，后续正常发送的文字仍保留，文件 blob 已删除，被动日志显示正常启动。第一次观察使用的动态宿主端口被 Docker 在重启时重新分配；读取新映射后恢复访问，无需修改产品。CI 另行运行过两个架构，本次运行观察只覆盖 arm64。
- **Observed（2026-11-01）**：`FerryDrop-1.0.0-2.apk` 是已在真机安装和走过验证的正式稳定签名包，来自 `36703f0`，该提交到发布候选之间没有 Android 源码变更。草稿与公开下载的 SHA-256 都是 `17926d542cf3bc06265ae02547b51a41fdc0744a9cf7309b714ef64434b1ea8a`；证书 SHA-256 为 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`。发布前已经观察到真实 Android 发送、文件原字节下载和跨设备撤回。iOS 撤回版通过内部 TestFlight 分发为 `1.0.1 (1)`，实际 iPhone 的撤回验收继续按决定暂缓。本次 GitHub 发布没有改动现用部署或设备，也未在本机运行测试或检查套件。

## 1.0.5 记录

- **实测（2026-11-02）**：`v1.0.5` 指向 `6f5315f57212babe8a040c0db41bd83b88994dca`，由 agent 在明确授权后发布。[CI 41371139439](https://github.com/max1874/ferry/actions/runs/41371139439) 五个任务全部通过；[release 41371544665](https://github.com/max1874/ferry/actions/runs/41371544665) 发布了该候选。CI 之外，镜像仓库为 `ghcr.io/max1874/ferry:1.0.5` 列出 `linux/amd64` 和 `linux/arm64`，Release 页面、Compose 下载和 APK 下载都可匿名访问。
- **实测（2026-11-02）**：`FerryDrop-1.0.1-3.apk`（SHA-256 `ae6f02698546f7a0c1e0a0eaffd2f4adc45565e52c378d37946a8fe754b1154f`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.0 (2) 相同）已在真实 Android 手机上覆盖 1.0.0 (2) 安装，从手机拉回的 APK 与附件下载逐字节一致。当时手机连不上它的服务器，没有用真实消息看到新的 Android 时间线；仍照常发布。Web 和 iOS 模拟器的观察见发版说明。

## 1.0.6 记录

- **实测（2026-12-02）**：`v1.0.6` 指向 `2d1a488d527a77fb1335431a03b94a152545a82d`，由 agent 在明确授权后发布。[CI 46801171090](https://github.com/max1874/ferry/actions/runs/46801171090) 五个任务全部通过；[release 46803568484](https://github.com/max1874/ferry/actions/runs/46803568484) 发布了该候选。CI 之外，镜像仓库为 `ghcr.io/max1874/ferry:1.0.6` 列出 `linux/amd64` 和 `linux/arm64`，Compose 下载和 APK 下载都可匿名访问；下载的部署包指向 `ghcr.io/max1874/ferry:1.0.6`。上一个 head `da33ea7` 的 CI 在 iOS 任务上失败两次，原因是托管 runner 上列不出任何 iOS 模拟器（与一小时前通过的那次是同一个 runner 镜像）；下一次运行未做改动即通过。
- **实测（2026-12-02）**：`FerryDrop-1.0.2-4.apk`（SHA-256 `f4be641bf5598311776a48d32aa59af94681a6f810b60b918c6f2a3f8501c581`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.1 (3) 相同）已在真实 Android 手机上覆盖 1.0.1 (3) 安装，并连接用发布代码起的局域网服务端实际操作：Delete 及其确认、一次删除 3 条、向上翻看时和在底部时发送。真机检查发现在底部时图片加载完成会让时间线不再跟随之后的新消息；已在 `da33ea7` 修复并在发布前于手机上复查。下载的 APK 与实际操作的文件逐字节一致。

## 1.0.7 记录

- **实测（2026-12-07）**：`v1.0.7` 指向 `fc1e934a17528d79cd410169977610906c96a8aa`，由 agent 在明确授权（全平台）后发布。[CI 47840219435](https://github.com/max1874/ferry/actions/runs/47840219435) 六个 job 全部通过；[release 47843578382](https://github.com/max1874/ferry/actions/runs/47843578382) 以 `sha256:7e58355832433dade365448f7c660bc30e716ca7c0c477a3aed0aed5cc1b835c` 发布候选镜像。Compose 部署包和 APK 均可匿名下载，部署包指向 `ghcr.io/max1874/ferry:1.0.7`。`main` 上的 CI 自 #93 起一直失败：它让 `sdkmanager` 安装 `platforms;android-37`，正确的包名是 `platforms;android-37.0`（#95）。
- **实测（2026-12-07）**：用发版分支构建的 Server 打开 v1.0.6 Server 写入的数据目录：32 条消息都在，1.0.6 上删除的消息仍不存在，文件下载逐字节一致。用 v1.0.6 构建的 FerryDrop iOS（即 App Store 1.0.2）在 iOS 模拟器中加入并收发文字；在其上覆盖安装 1.0.3 (4) 后保持连接，显示 Markdown 和发送者名字，并与 agent Chrome 中的 Web 互发文字和文件。
- **实测（2026-12-07）**：`FerryDrop-1.0.3-5.apk`（SHA-256 `7d6a67333ac84091cbde05508df130f25b526856efc4aafa5385c64c83bf416f`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.2 (4) 相同）在真机 Android 上覆盖安装到 1.0.2 (4) 之上，保留了数据，连接发版分支的局域网 Server，收发文字，并把 Web 发来的文件逐字节一致地保存到 Downloads/Ferry。从手机拉回的 APK 和发布的下载与它逐字节一致。
- **实测（2026-12-07）**：维护者自己的部署在 `scripts/ferry-data.sh` 备份后，从本地构建的 `36703f0` 换到 `ghcr.io/max1874/ferry:1.0.7`，沿用同一个数据卷；容器报告 revision `fc1e934a`，升级前后都是 34 条消息、13 台设备、23 个文件，现在位于 Default 时间线。App Review 演示服务器以同样方式从 1.0.6 升到 1.0.7。

## 1.0.8 记录

- **实测（2026-12-18）**：`v1.0.8` 指向 `c6d1474760f29015f6b3412ca37146df292151c1`，由 agent 在明确授权（全平台，Server 先）后发布。[CI 50084608279](https://github.com/max1874/ferry/actions/runs/50084608279) 第四次尝试六个 job 全部通过：前三次 iOS job 因为分不到托管的 `macos-26` runner（“capacity constraints”）被取消，几次之间代码没有变化。[Release 50106386467](https://github.com/max1874/ferry/actions/runs/50106386467) 以 `sha256:d4dcb8772c0854914cd6274bcc92c2f4401df8a387f1d4f4d1bdd77398dc9714` 发布候选；registry 列出 `linux/amd64` 和 `linux/arm64`，Compose 下载和 APK 下载可匿名访问，部署包指向 `ghcr.io/max1874/ferry:1.0.8`。
- **实测（2026-12-17）**：用发版分支构建的 Server 打开 v1.0.7 Server 写入的数据目录：文字、图片和文件都在，1.0.7 上删除的消息仍不存在，两个文件下载逐字节一致，图片生成了服务端缩略图。用 v1.0.7 构建的 FerryDrop iOS（即 App Store 1.0.3）在 iOS 模拟器中加入，显示历史并发送文字，Web 收到；在其上覆盖安装 1.0.4 (5) 后重启仍保持连接，经服务端缩略图显示图片并能发送文字。
- **实测（2026-12-17）**：`FerryDrop-1.0.4-6.apk`（SHA-256 `7dc4053a85be1bbe96d9586c1171e6003523e8ea56a9543913e8d564b1baf610`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.3 (5) 相同）；发布的下载与它逐字节一致。**Decided（2026-12-17）**：这个 APK 只凭 CI（构建和单元测试）发布，没有做真机检查。
- **实测（2026-12-18）**：FerryDrop iOS 1.0.4 (5) 在没有演示服务器的情况下提交 App Review；这次发布没有升级维护者自己的部署和审核演示服务器。
- **实测（2026-12-19）**：维护者自己的部署还在 1.0.7 时，装了 FerryDrop iOS 1.0.4 的手机把时间线上所有图片都显示成文件卡片，因为 1.0.4 只读服务端缩略图，而 1.0.7 不提供。升级前，1.0.7 和 1.0.8 部署包里的 `scripts/ferry-data.sh backup` 拒绝了这个数据卷（"unexpected archive entry: ./blobs/<id>.preview.jpg"）：它只接受 `.blob` 文件，而 Server 从 1.0.7 起还会把 HEIC 渲染图、从 1.0.8 起还会把缩略图写进 `blobs/`。把脚本改成接受 Server 在那里拥有的文件名后，备份成功，部署在同一个数据卷上换到 `ghcr.io/max1874/ferry:1.0.8`；容器报告 revision `c6d14747`，升级前后都是 50 条消息、15 个设备、38 个文件。在带有修复后脚本的版本发布之前，看过 HEIC 或缩略图的部署者无法用部署包自带的脚本备份。

## 1.0.9 记录

- **实测（2026-12-19）**：`v1.0.9` 指向 `0c76c4549d51af56b3618940c50f53ebf04606bf`，是“每次合入即发版”规则（#118）下发布的第一个版本，包含 #115、#116 和 #117。[CI 50503970669](https://github.com/max1874/ferry/actions/runs/50503970669) 六个 job 全部通过；[release 50505076880](https://github.com/max1874/ferry/actions/runs/50505076880) 以 `sha256:f5f93b6e3dba3132b4e41c1cbc63f7747968dbfb7c94f7529bf65f11d2b9b662` 发布候选。匿名读取 registry，该摘要下列出 `amd64` 和 `arm64`；Compose 下载和 APK 下载可匿名访问，部署包指向 `ghcr.io/max1874/ferry:1.0.9`。
- **实测（2026-12-19）**：`FerryDrop-1.0.5-7.apk`（SHA-256 `a4a4b21d43911561903bee46f027758d763ac49e9d9dfe6b1214e4a4edd1171c`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.4 (6) 相同）从发布提交构建；已发布的下载与它逐字节一致。只经过 CI 检查，没有装到手机上验证。
- **实测（2026-12-19）**：FerryDrop iOS 1.0.5 (6) 从发布提交构建并提交审核（`WAITING_FOR_REVIEW`，过审自动上架），审核备注部署 1.0.9 的 Compose 部署包。前两次上传因这台机器网络上的上传工具 TLS 错误，安装包没有到达 App Store Connect；第三次上传同一个已校验的安装包成功。
- **实测（2026-12-19）**：维护者自己的部署用 1.0.9 的脚本备份后，在同一个数据卷上从 1.0.8 换到 `ghcr.io/max1874/ferry:1.0.9`，容器报告 revision `0c76c454`。设备仍是 15 台；消息从 61 条变成 64 条、存储文件从 49 个变成 52 个，差额是备份和切换之间发送的三个文件。首次启动时，一次性任务 `image_previews_profiled` 删除了旧版本写下的 18 个缩略图和 14 个 HEIC 渲染图。在那台主机上拉镜像时，`ghcr.io` 多次返回 `EOF` 后才成功。

## 1.0.10 记录

- **实测（2026-12-25）**：`v1.0.10` 指向 `fb28038a3e67183af712a4507035fc63af75a81c`，包含 #122（iPhone Duo 适配和 iPhone 上的回复卡片），那次合并已获明确同意。[CI 51714869707](https://github.com/max1874/ferry/actions/runs/51714869707) 六个 job 全部通过；[release 51716426731](https://github.com/max1874/ferry/actions/runs/51716426731) 以 `sha256:74bffccb81782d70c701b0fab7a96e66d546a9f653b05fa546d428ecea4cfdaf` 发布候选。匿名读取 registry，该摘要下列出 `amd64` 和 `arm64`；Compose 下载和 APK 下载可匿名访问，部署包指向 `ghcr.io/max1874/ferry:1.0.10`。
- **实测（2026-12-25）**：Android 源码从 1.0.9 起没有改动，所以这一版附的是同一个 `FerryDrop-1.0.5-7.apk`；已发布的下载与 1.0.9 记录里的 SHA-256 一致。
- **实测（2026-12-25）**：FerryDrop iOS 1.0.6 (7) 用 Xcode 27.3 从发布提交构建（iPhone Duo 的代码需要它），并提交审核（`WAITING_FOR_REVIEW`，过审自动上架）。同一提交的 Release 构建在 iPhone Duo 模拟器上运行：合上、展开、半开和竖屏时聊天都停在最新消息，合上、展开和半开时回复卡片都是两行高。没有在真机上试过。
- **实测（2026-12-25）**：维护者自己的部署备份后，在同一个数据卷上从 1.0.9 换到 `ghcr.io/max1874/ferry:1.0.10`，容器报告 revision `fb28038a`，升级前后都是 95 条消息、15 台设备、83 个文件。在那台主机上拉镜像时，`ghcr.io` 返回五次 `EOF` 后才成功。

## 1.0.11 记录

- **实测（2026-12-25）**：`v1.0.11` 指向 `4564570f57839f97227016035d530c286585d868`，包含 #126（iPhone 聊天卡死）和 #125（Copy 排第一、打开就在最新消息、手机上一行的输入框），两次合并都已获明确同意。[CI 51795069373](https://github.com/max1874/ferry/actions/runs/51795069373) 第二次运行时六个 job 全部通过：第一次因为没有分配到托管的 macOS runner，iOS job 被取消。[release 51798989427](https://github.com/max1874/ferry/actions/runs/51798989427) 以 `sha256:58897dbcbe0b9de838622a1e2449a1b31b7a70da65d4c9268ac1500fdae06b22` 发布候选。匿名读取 registry，该摘要下列出 `amd64` 和 `arm64`；Compose 下载和 APK 下载可匿名访问，部署包指向 `ghcr.io/max1874/ferry:1.0.11`。
- **实测（2026-12-25）**：`FerryDrop-1.0.6-8.apk`（SHA-256 `695bb2cc98653e0a64470a9808a887e0a9af019447662d700182738228ca325c`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.5 (7) 相同）从发布提交构建，已发布的下载与它逐字节一致。发布前，这个文件在一台 Android 16 真机上覆盖安装了版本号和签名都相同的 APK：打开就在最新消息、从 Media 筛选回到原来的位置、键盘、跳到最新消息和发送都正常，没有崩溃。那台手机上的 App 是 2026-11-01 装的，之后一直覆盖更新。没有试录音和相机。
- **实测（2026-12-25）**：FerryDrop iOS 1.0.6 (7) 在上架前从审核撤回，因为 iPhone Duo 的改动会让聊天卡死（#126）。1.0.6 (8) 用 Xcode 27.3 从发布提交构建并提交审核（`WAITING_FOR_REVIEW`，过审自动上架），审核备注部署 1.0.11 的 Compose 部署包。上传工具在这台机器的网络上因 TLS 错误失败六次后才成功。没有在 iPhone 真机上试过。
- **实测（2026-12-25）**：维护者自己的部署备份后，在同一个数据卷上从 1.0.10 换到 `ghcr.io/max1874/ferry:1.0.11`，容器报告 revision `4564570f`，升级前后都是 97 条消息、15 台设备、85 个文件，每个文件都与备份逐字节一致。在那台主机上拉镜像时，`ghcr.io` 报错四次后才成功。

## 1.0.12 记录

- **实测（2026-12-26）**：`v1.0.12` 指向 `f6a05d1147eb7e2c0558e0c4f4c841b2489f5681`，包含 #128（Android 修复）和 #129（Web 整组复制、手机上没有描边的输入框、iPhone 组内照片），发布已获明确授权。[CI 51827972426](https://github.com/max1874/ferry/actions/runs/51827972426) 六个 job 全部通过。[release 51829837311](https://github.com/max1874/ferry/actions/runs/51829837311) 以 `sha256:41f7453db2019a1ba8d67ae1761c71e3786504b95c489d3763bd745b695fe748` 发布候选。匿名读取 registry，该摘要下列出 `amd64` 和 `arm64`；Compose 下载和 APK 下载可匿名访问，部署包指向 `ghcr.io/max1874/ferry:1.0.12`。
- **实测（2026-12-26）**：`FerryDrop-1.0.7-9.apk`（SHA-256 `24fcb117ee8d91bb23979f9b03585c1b6931a1b8527a9f07b8f854258401ac86`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.6 (8) 相同）从发布提交构建，已发布的下载与它逐字节一致。**Decided（2026-12-26）**：这个 APK 只凭 CI 发布，没有在真机上检查；新输入框没有在 Android 设备上看过。
- **实测（2026-12-26）**：FerryDrop iOS 1.0.7 (9) 从发布提交构建，在内部 TestFlight 中。1.0.6 (8) 仍在等待审核，所以 1.0.7 尚未提交 App Store。没有在 iPhone 真机上试过。
- **实测（2026-12-26）**：维护者自己的部署备份后，在同一个数据卷上从 1.0.11 换到 `ghcr.io/max1874/ferry:1.0.12`，容器报告 revision `f6a05d11`，升级前后都是 100 条消息、16 台设备、88 个文件，每个文件都与备份逐字节一致。

## 1.0.13 记录

- **实测（2026-12-26）**：`v1.0.13` 指向 `1b6e5045df6f70839e210f7fca9357c3f3f6da55`，包含 #131（iPhone 和 Android App 里复制单张照片或整组，以及 Web 在聊天打开时保持阅读位置的修复）。[CI 51894317633](https://github.com/max1874/ferry/actions/runs/51894317633) 六个 job 全部通过。[release 51896286811](https://github.com/max1874/ferry/actions/runs/51896286811) 以 `sha256:bf16fb0beee53b7292732a32caebd146138408adb47249c805c4eae09cbf9e49` 发布候选。匿名读取 registry，该摘要下列出 `amd64` 和 `arm64`；Compose 下载和 APK 下载可匿名访问，部署包指向 `ghcr.io/max1874/ferry:1.0.13`。
- **实测（2026-12-26）**：`FerryDrop-1.0.8-10.apk`（SHA-256 `be268df0289df01a50e69764bfa508f603bfda079de3826fe92b8cc3e5359a86`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.7 (9) 相同）从发布提交构建，已发布的下载与它逐字节一致。它只凭 CI 发布：没有在 Android 设备上试过复制。
- **实测（2026-12-26）**：写这条记录时，FerryDrop iOS 1.0.8 (10) 还没有上传：读不到上传用的密钥。1.0.6 (8) 仍在等待审核，1.0.7 (9) 留在内部 TestFlight。复制在 iOS 模拟器里用过，没有在 iPhone 真机上试过。
- **实测（2026-12-26）**：维护者自己的部署备份后，在同一个数据卷上从 1.0.12 换到 `ghcr.io/max1874/ferry:1.0.13`，容器报告 revision `1b6e5045`，升级前后都是 100 条消息、16 台设备、88 个文件，每个文件都与备份逐字节一致。

## 1.0.14 记录

- **实测（2026-12-27）**：`v1.0.14` 指向 `e42a16f481d63b9b85da3366db1e661928fd179f`，包含 #121（在 Android 和 iOS 上从其他应用分享到选定的时间线）。[CI 52056191324](https://github.com/max1874/ferry/actions/runs/52056191324) 六个 job 全部通过。[release 52057842028](https://github.com/max1874/ferry/actions/runs/52057842028) 以 `sha256:c17d57cec71396ba1086df1f5420d503dbe5ea019c67ea43ffc715e4f95af5f1` 发布候选。匿名读取 registry，该摘要下列出 `amd64` 和 `arm64`；Compose 下载和 APK 下载可匿名访问，部署包指向 `ghcr.io/max1874/ferry:1.0.14`。
- **实测（2026-12-27）**：`FerryDrop-1.0.9-11.apk`（SHA-256 `ddde6bcfec78abe66527957a67f56797a06e04343249cb2c750b00550447a874`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.8 (10) 相同）从发布提交构建，已发布的下载与它逐字节一致。它只凭 CI 发布：没有在 Android 设备上试过分享。
- **实测（2026-12-27）**：FerryDrop iOS 1.0.9 (11) 从发布提交构建，已进入内部 TestFlight，并已提交 App Review。上传前读取了签名后的应用和分享扩展：两者都带有 App Group、共用的钥匙串访问组和相同的版本号。**Decided（2026-12-27）**：这一版接受 iOS 模拟器上的分享检查，代替「iOS 分享扩展」一节要求的真机检查；没有在 iPhone 真机上试过分享。iOS 1.0.8 (10) 在 1.0.13 记录写完之后上传并提交，现已在售。
- **实测（2026-12-27）**：维护者自己的部署备份后，在同一个数据卷上从 1.0.13 换到 `ghcr.io/max1874/ferry:1.0.14`，容器报告 revision `e42a16f4`，升级前后都是 100 条消息、17 台设备、88 个文件，每个文件都与备份逐字节一致。

## 1.0.18 记录

- **Observed（2027-01-02）**：`v1.0.18` 指向 `bf19e0fb9cdd87adc79fec87fc9f445490a5a258`，包含 #145（iPhone 上轻提示浮动胶囊、短等服务器回执确认与单遍流式上传，以及 Android 同步确认）。Server 和 Web 应用没有变化。[CI 53164988405](https://github.com/max1874/ferry/actions/runs/53164988405) 六项任务全部通过。[发布 53167503083](https://github.com/max1874/ferry/actions/runs/53167503083) 以 `sha256:50e01ba03d4fbcd9e499477adb22ef4404b62f82c2144925be074bf453a7090b` 发布了候选镜像。Compose 下载包和 APK 都能匿名下载，下载包里写的镜像是 `ghcr.io/max1874/ferry:1.0.18`。
- **Observed（2027-01-02）**：`FerryDrop-1.0.18-16.apk`（SHA-256 `0348d148adbe42fff46d9f8b6f0b01d5969e289956fd1eaa9a68abb95e09e90e`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.17 (15) 相同）从发布提交构建，发布的下载文件与它逐字节一致。它只凭 CI 发布：没有在 Android 设备上试过其中任何内容。
- **Observed（2027-01-02）**：FerryDrop iOS 1.0.18 (16) 从发布提交构建，已进入内部 TestFlight（`VALID`）；签名后的应用和分享扩展都带有 App Group、共用的钥匙串访问组和相同的版本号（`get-task-allow=false`）。分享在 iOS 模拟器里实测过（浅色与深色、Photos 照片、Safari 链接、断网转后台与恢复、未连接失败提示），没有在 iPhone 真机上用过。`v1.0.18` 发布后已提交 App Review（`WAITING_FOR_REVIEW`，`AFTER_APPROVAL`）；在售的是 1.0.17。
- **Observed（2027-01-02）**：维护者自己的部署在备份后，于同一数据卷上从 1.0.17 升级到 `ghcr.io/max1874/ferry:1.0.18`；容器报告的 revision 是 `bf19e0fb`，`/healthz` 返回 `{"status":"ok"}`。

## 1.0.17 记录

- **Observed（2026-12-31）**：`v1.0.17` 指向 `b3cf67e13e035d921a81c7132646438873e6253f`，包含 #142（两种手机上点一下分享菜单就收起，分享发到最近打开的普通时间线）。Server 和 Web 应用没有变化。[CI 52894763762](https://github.com/max1874/ferry/actions/runs/52894763762) 六项任务全部通过。[发布 52897507658](https://github.com/max1874/ferry/actions/runs/52897507658) 以 `sha256:c5a2d6e58cc40b1115ca4388dc22269b263642493ec279bb00ff8eb3f3e83ad0` 发布了候选镜像。匿名读取镜像仓库，该摘要下有 `amd64` 和 `arm64`；Compose 下载包和 APK 都能匿名下载，下载包里写的镜像是 `ghcr.io/max1874/ferry:1.0.17`。
- **Observed（2026-12-31）**：`FerryDrop-1.0.17-15.apk`（SHA-256 `9946f5af54699938fa775e66e7ba140196348006607d217e86ef38231ab2306d`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.16 (14) 相同）从发布提交构建，发布的下载文件与它逐字节一致。它只凭 CI 发布：没有在 Android 设备上试过其中任何内容。
- **Observed（2026-12-31）**：FerryDrop iOS 1.0.17 (15) 从发布提交构建，已进入内部 TestFlight；签名后的应用和分享扩展都带有 App Group、共用的钥匙串访问组和相同的版本号。分享只在 iOS 模拟器里用过，没有在 iPhone 真机上用过。仍在等待审核的 1.0.16 已撤回，`v1.0.17` 发布后改为提交 1.0.17，读回 `WAITING_FOR_REVIEW`；在售的是 1.0.9。提交前已更新线上的隐私政策。
- **Observed（2026-12-31）**：维护者自己的部署在备份后，于同一数据卷上从 1.0.16 升级到 `ghcr.io/max1874/ferry:1.0.17`；容器报告的 revision 是 `b3cf67e1`，升级前后都是 159 条消息、19 台设备和 127 个文件，文件内容没有变化。

## 1.0.16 记录

- **实测（2026-12-30）**：`v1.0.16` 指向 `40dd4acb3117dc6a438bd2c746c7680953f1b2bf`，包含 #139（只有一条时间线时，分享立即发送）和 #140（分享在后台上传，服务器对重复上传只保存一份）。从这一版起，服务器和两个 App 共用一个版本号。[CI 52773629480](https://github.com/max1874/ferry/actions/runs/52773629480) 六个 job 全部通过。[release 52776215362](https://github.com/max1874/ferry/actions/runs/52776215362) 以 `sha256:2d6ba07bf224db3aaef99b9f8ba37b076b77689c74d6ed36af78d1df5d453ea5` 发布候选。匿名读取 registry，该摘要下列出 `amd64` 和 `arm64`；Compose 下载和 APK 下载可匿名访问，部署包指向 `ghcr.io/max1874/ferry:1.0.16`。
- **实测（2026-12-30）**：`FerryDrop-1.0.16-14.apk`（SHA-256 `d85abfa8e9e5b163cb7f20960b04e7c5f4145f71ceaa035639939f3e3abeb539`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.10 (12) 相同）从 PR 分支构建，它的 `android/` 目录与发布提交完全相同；已发布的下载与它逐字节一致。它只凭 CI 发布：其中的改动没有在 Android 设备上试过。
- **实测（2026-12-30）**：FerryDrop iOS 1.0.16 (14) 从发布提交构建，已进入内部 TestFlight；签名后的应用和分享扩展都带有 App Group、共用的钥匙串访问组和相同的版本号。分享只在 iOS 模拟器里用过，没有在 iPhone 真机上试过。`v1.0.16` 发布之后已提交 App Review，读回 `WAITING_FOR_REVIEW`；1.0.9 在售，1.0.10 只到 TestFlight。提交之前，线上的隐私政策已更新，写明后台上传。
- **实测（2026-12-30）**：维护者自己的部署备份后，在同一个数据卷上从 1.0.15 换到 `ghcr.io/max1874/ferry:1.0.16`，容器报告 revision `40dd4acb`，升级前后都是 155 条消息、18 台设备、124 个文件，文件内容不变。
- **实测（2026-12-30）**：发布说明里列出的模拟器检查是在建立标签之后更正的，所以 `main` 上的 `docs/releases/1.0.16.zh-Hans.md` 比标签里的那份新。

## 1.0.15 记录

- **实测（2026-12-27）**：`v1.0.15` 指向 `d34c8ae675809433f5f9eb04ee52e87bb9cf13d1`，包含 #134（iPhone 字号上限）、#135（待发送的文件放进消息框，和文字一起发送）和 #136（在看图页保存照片）。[CI 52111632221](https://github.com/max1874/ferry/actions/runs/52111632221) 六个 job 全部通过；其中 Android job 第一次因为取不到一个 Gradle 插件而失败，代码不变，第二次通过。[release 52114874763](https://github.com/max1874/ferry/actions/runs/52114874763) 以 `sha256:9f90243f51cf3c53eeb8053ecda48fcf5350ecc6eee45e54ecffa4604e61d184` 发布候选。匿名读取 registry，该摘要下列出 `amd64` 和 `arm64`；Compose 下载和 APK 下载可匿名访问，部署包指向 `ghcr.io/max1874/ferry:1.0.15`。
- **实测（2026-12-27）**：`FerryDrop-1.0.10-12.apk`（SHA-256 `0026d7de52c7783651c2c216b6df0ec9f62604b2f83c00cb7574706cd45d17ac`，证书 SHA-256 `e4d615cd77de880201c044034090bb9340a5af11c887b03d006310a00d2786ff`，与 1.0.9 (11) 相同）从 PR 的最后一个提交构建，它的文件树与发布提交完全相同；已发布的下载与它逐字节一致。它只凭 CI 发布：其中的改动没有在 Android 设备上试过。
- **实测（2026-12-27）**：FerryDrop iOS 1.0.10 (12) 从发布提交构建，已进入内部 TestFlight。上传前读取了签名后的应用和分享扩展：两者都带有 App Group、共用的钥匙串访问组和相同的版本号。它只在 iOS 模拟器里用过。**Decided（2026-12-27）**：新的 iOS 构建直接上传 TestFlight，不等上一版通过 App Review。iOS 1.0.9 仍在等待审核；1.0.10 还没有提交，等 1.0.9 在售后再提交。
- **实测（2026-12-27）**：维护者自己的部署备份后，在同一个数据卷上从 1.0.14 换到 `ghcr.io/max1874/ferry:1.0.15`，容器报告 revision `d34c8ae6`，升级前后都是 114 条消息、18 台设备、97 个文件，每个文件都与备份逐字节一致。

## 1.0.0 之后

三位新用户会各自按 README 独立部署 Ferry。记录每次部署的耗时和每个人卡住的具体位置。Ferry 不为此收集任何遥测。
