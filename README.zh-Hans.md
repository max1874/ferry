<p align="center">
  <img alt="Go 1.26" src="https://img.shields.io/badge/Go-1.26-00ADD8?logo=go&amp;logoColor=white">
  <img alt="iOS 26+" src="https://img.shields.io/badge/iOS-26%2B-111827?logo=apple">
  <img alt="Android 8+" src="https://img.shields.io/badge/Android-8%2B-3DDC84?logo=android&amp;logoColor=white">
  <img alt="MIT 许可证" src="https://img.shields.io/badge/license-MIT-22c55e">
  <img alt="无需云账号" src="https://img.shields.io/badge/cloud%20account-none-06b6d4">
</p>

# Ferry

[English](README.md) · [快速开始](#快速开始) · [功能](#功能) · [排错](#排错)

Ferry 是自己设备之间的聊天工具，运行在**可信私网**中。从手机发一个链接，在电脑上复制；也可以从电脑发回原画质照片。一个 Go 进程同时提供 Web 应用和 API，历史记录和原文件都保存在你的服务器上。设备只要有浏览器就能用：不需要云账号，也不会自动监视剪贴板。

| 桌面 | 窄屏 |
| --- | --- |
| [![桌面浅色主题](docs/images/features/showcase-desktop-light.png)](docs/images/features/showcase-desktop-light.png) | [![窄屏浅色主题](docs/images/features/showcase-narrow-light.png)](docs/images/features/showcase-narrow-light.png) |
| [![桌面深色主题](docs/images/features/showcase-desktop-dark.png)](docs/images/features/showcase-desktop-dark.png) | [![窄屏深色主题](docs/images/features/showcase-narrow-dark.png)](docs/images/features/showcase-narrow-dark.png) |

[观看 Web 演示](docs/demo.zh.gif) · [试用交互演示](https://max1874.com/ferry/) · [浏览功能图解](docs/whats-new.zh-Hans.md)

## 功能

- **连接自己的设备。** 在浏览器打开服务器地址，或用同一 Wi-Fi 下的手机扫码。可设置共享密码以限制新设备加入，查看已加入的设备，撤销不再使用的设备的访问权。[原生应用](#原生-app)按需安装。
- **在屏幕之间传递文字和链接。** 把笔记、网址或命令粘贴到聊天里，点发送，再到另一台设备复制。记录保存在服务器上，稍后仍能接着用。已发送的文字可以修改，消息可以逐条或[批量删除](docs/message-recall.zh-Hans.md#批量撤回当前源码)；超长的粘贴内容也可以作为 `.txt` 附件加入待发队列。还可以为消息设置[过期时间](docs/user-guide.zh-Hans.md#发送会过期的消息)，或让时间线自动清理超过指定时长的消息；到期后服务器会为所有设备删除。
- **发送原文件。** 选择照片、视频和文档，或将它们拖入待发队列。发送前可以核对，中断后只需重试剩余项目。同一次发送的文件可以成组显示，每个文件仍保留原名和原画质，可单独下载。最大文件大小是服务器设置，默认 512 MiB，最高 56 GiB，任何已加入的设备都可在设置中修改。也可以录制语音，或在从当前源码构建的原生应用中拍照、录像。停止录音或确认拍摄后，文件才加入待发队列；点发送才会发布。Web 麦克风需要 HTTPS 或 localhost；通过普通 HTTP 局域网地址使用时，请改选音频文件。Web 版可内嵌播放支持的音视频，也能保存原文件；MKV 文件只提供下载。 iOS Photos 提供系统选择器当前导出的表示，可能经过重新编码；Ferry 保留收到的字节。
- **浏览照片和链接。** 直接在聊天中预览照片，或打开 Web 图库浏览并保存原图。HEIC 和 HEIF 照片使用服务器生成的 JPEG 预览；保存或下载得到的仍是原文件。链接卡片可显示网站标题和缩略图。点 YouTube 链接可以打开原页面，点缩略图则可在聊天里播放。链接预览在整个服务器上默认关闭。任何已连接设备都可以在 **Settings → This server** 阅读发布者说明后开启；此开关影响所有已连接设备。
- **查找和整理记录。** Web 聊天顶部的漏斗可在整条时间线中筛选媒体、文件、链接、音乐、语音或 GIF。可同时勾选多种类型，并用旁边的标签按钮按标签缩小范围。**Reset filters** 可一次清空两个筛选；清空筛选即回到原阅读位置，保留草稿。回看旧消息时，新消息不会移动页面，本机发出的消息也一样；输入区上方的 ↓ 可返回最新消息。要找某句话或文件名，请用 **Search**；要方便在其他设备上找到某条消息，可以为它加星，或给消息和文件分组加上共享[标签](docs/user-guide.zh-Hans.md#给消息和文件分组加标签)。不同项目可以使用不同的[时间线](docs/user-guide.zh-Hans.md#使用共享时间线web)。所有时间线共用同一批已加入的设备，不是私密房间。用当前源码构建的原生应用可在菜单中切换时间线。
- **调整聊天界面。** 设置其他设备会在你的消息旁看到的名称和头像（Web、Android 和 iOS，当前源码），选择主题，调整字号与间距。Web 版可以收起侧栏，也可以选择用 Enter 发送还是换行。服务器图标外圈表示**服务器附件所在磁盘**的占用率；聚焦或轻点即可查看具体容量。可选的本机解锁密码只锁定这台设备上的聊天界面，不加密文件，也不代替服务器的加入密码。可选的[通知](docs/user-guide.zh-Hans.md#接收通知)会在 有新消息时提醒你。各客户端直接向你的服务器查询，不经推送服务，因此浏览器只在开着 Ferry 标签页时才会通知。
- **留存副本或还原服务器。** [导出对话](docs/user-guide.zh-Hans.md#导出整个会话)可得到可读文字记录和原文件；以后可以增量更新目录，也可以在 Web、Android 和 iOS 上将一条时间线或一组文件下载为 ZIP。[命令行工具](cmd/ferry-export/)可导出 Default；其他工具可通过 [HTTP API](api/openapi.yaml) 接入。要一起还原记录、文件和设备访问权，应使用[服务端备份](#升级与备份)，而不是导出副本。
- **连接工具。** 在 Web 的 **Settings → Integrations → Manage API tokens** 中，签发可只读或读写共享内容的 **API 令牌**。每台已连接设备都能列出和撤销令牌；只有签发设备能重新生成令牌。
- **与自己的连接器对话。** 开启可选的 [AI compatibility](docs/user-guide.zh-Hans.md#使用-agent-时间线)，签发专用 AI 令牌，让可信工作进程连接共享的 Agent 时间线。Ferry 提供会话和投递协议；处理程序由你选择并运行。普通历史记录不会自动发送给它。

[使用指南](docs/user-guide.zh-Hans.md)介绍具体操作和各平台限制。以上介绍的是当前源码；要了解某个正式版包含的功能，请查看其[发布说明](https://github.com/max1874/ferry/releases)。

当前源码集成的历史、文件和媒体流程另见[功能指南](docs/features.zh-Hans.md)。链接预览须先在 **Settings → This server** 中查看外站访问提示并启用；YouTube 预览还需本机单独选择。

## 快速开始

以下两种 Docker 安装方式**任选一种**。都需要一台保持开机、装有 Docker 和 Compose v2 的电脑，同时运行服务端和 Web 应用。全新安装请从空目录开始。**已有部署？** 升级或切换到源码构建前，请[先备份](#升级与备份)。

### 安装正式发布的 Docker 镜像

请从 Ferry 的[最新稳定版发布页](https://github.com/max1874/ferry/releases/latest)下载 Docker Compose 部署包，**不是** GitHub 自动生成的源码压缩包。不需要 Git、Go 或本地构建。以下命令适用于 [v1.0.6](docs/releases/1.0.6.zh-Hans.md)；如有更新版本，请使用该版本的部署包和配套镜像。

```sh
curl -fLO https://github.com/max1874/ferry/releases/download/v1.0.6/ferry-1.0.6-docker-compose.tar.gz
tar -xzf ferry-1.0.6-docker-compose.tar.gz
cd ferry
cp .env.example .env
docker compose up -d
docker compose logs --tail=50 ferry
```

保留解压后的目录结构：`compose.yaml`、`.env.example` 和 `scripts/ferry-data.sh`。Compose 会拉取适用于 `linux/amd64` 或 `linux/arm64` 的 `ghcr.io/max1874/ferry:1.0.6`。这个正式版的单文件上限为 64 MiB。若需传送更大的文件（默认 512 MiB，最高可设为 56 GiB）、使用命名时间线、搜索或导出对话，请从包含相应功能的源码构建。

### 从源码构建镜像

要试用尚未发布的功能，请构建包含该功能的提交。从本仓库的 **Code** 菜单复制克隆地址，用 Git 克隆仓库。如需测试某个拉取请求，请先检出该请求的最新提交。在新检出的源码根目录中运行：

```sh
cp .env.example .env
docker compose -f compose.yaml -f compose.build.yaml up -d --build
docker compose logs --tail=50 ferry
```

[源码构建覆盖文件](compose.build.yaml)将当前目录构建为 `ferry:local`，不会拉取应用镜像，即使设置了 `FERRY_IMAGE` 也一样。默认的 `compose.yaml` 保留发布包使用的正式镜像部署方式。用 `-f` 指定文件时，应把自己的覆盖配置列在最后；启动和备份须使用同一组文件。更新源码部署前先备份，再更新源码并重新构建。也可以[不用 Docker，直接用 Go 运行服务端](docs/user-guide.zh-Hans.md#其他运行方式)。

### 第一次在两台设备间传送

1. 只在服务器电脑上使用时，打开 **<http://127.0.0.1:42817>** 即可。要连接手机，请把 `.env` 中的 `FERRY_HOST_IP` 设为电脑的**局域网私有 IP**（如 `192.168.1.20`），重新运行刚才的 Compose `up` 命令。查找地址可用：Linux 的 `hostname -I`、多数 Mac 的 Wi-Fi 命令 `ipconfig getifaddr en0`，或 Windows 的 `ipconfig`。
2. 在电脑上打开**局域网地址**（如 `http://192.168.1.20:42817`），进入 **Devices → Connect another device**。用同一 Wi-Fi 下的手机扫码，或在手机浏览器中输入该地址。未设置共享加入密码时可直接加入。
3. 从手机发送一行文字，在电脑上选择 **Copy**。当前 Web 版请右击或长按消息打开操作菜单；在 v1.0.5 中，复制按钮位于消息下方。再从电脑发回照片或文件，在手机上打开或下载。

要一次删除多条消息，在聊天的 **More options（⋮）** 菜单中选择 **Select messages**，选中这些消息后确认一次。失败的消息会保持选中，可以重试；其余消息已被删除。Web v1.0.6 和 Android 1.0.2 (4) 已发布批量删除；当前源码使用此处描述的菜单。详见[消息撤回](docs/message-recall.zh-Hans.md#批量撤回当前源码)。

向上滚动查看较早的消息时，输入区上方的 ↓ 可带你回到最新消息，不会发送草稿。在你返回之前，其他设备发来的新消息和本机发出的消息都不会把你拉回底部。v1.0.6 的[发布记录](docs/releases/1.0.6.zh-Hans.md)说明了已发布 Web 和 Android 的行为，以及单独分发的 iOS 应用。

### 让你的 agent 帮你部署

希望有人协助安装时，可以把下面这段提示发给能够在服务器电脑上执行命令的 agent：

> 请从 https://github.com/max1874/ferry/releases/latest 获取 Ferry 最新稳定版，用它的 Compose 部署包和配套发布镜像安装。先检查 Docker、Compose v2、CPU 架构、端口和已有数据。安装依赖或在多个私网中选择之前先问我；升级已有部署之前先备份。只允许可信局域网访问，不要暴露到公网或关闭防火墙。核验容器、日志和 HTTP 响应，告诉我版本、目录、访问地址和备份命令，再指导我实际完成一次手机与电脑之间的传送。区分你已核验的结果和仍需我在手机上完成的步骤。

## 升级与备份

更换镜像或让新版服务端打开现有数据**之前**先备份。从原部署目录操作，使用原来的 `.env`、覆盖配置、Compose 项目名和数据卷。先停止写入，选一个**未使用过**的备份文件名，并妥善保管。如果平时用 `-f` 指定覆盖文件，请先导出等效的 `COMPOSE_FILE`，让备份脚本也使用相同配置：

```sh
docker compose stop ferry
scripts/ferry-data.sh backup ../ferry-before-upgrade.tar.gz
```

- **更新发布镜像：**备份成功后，把发布包 `.env` 中的 `FERRY_IMAGE` 设为新版发布说明列出的确切镜像，再运行 `docker compose pull`、`docker compose up -d` 和 `docker compose logs --tail=50 ferry`。
- **切换到源码构建或更新源码部署：**沿用同一个数据卷。时间线迁移会把原记录保存在 Default。请按[迁移与还原指南](docs/user-guide.zh-Hans.md#更新与备份)操作；**不要用旧版程序打开已迁移的数据库**。需要回退时，恢复匹配的升级前备份，不要用导出文件或 ZIP 代替。要保留数据时切勿运行 `docker compose down -v`。

## 排错

| 现象 | 检查项 |
| --- | --- |
| 手机连不上，或 Devices 不显示二维码 | `127.0.0.1` 只指当前设备。将 `FERRY_HOST_IP` 设为服务器私有 IP，重建容器，在电脑上打开局域网地址。检查访客 Wi-Fi 隔离和局域网防火墙规则。 |
| 提示端口已占用 | 在 `.env` 中更改 `FERRY_PORT`，重建容器，使用新端口访问。 |
| 提示容器有多个 IP，或代理返回 `421 invalid_host` | 多网络容器需设置 `FERRY_LISTEN_HOST`。私网 TLS 代理需配置完全匹配的 `FERRY_TRUSTED_ORIGIN` 并保留 `Host`。详见 [Docker 网络与代理配置](docs/docker-deployment.zh-Hans.md#监听地址选项)。 |
| `docker compose pull` 提示没有匹配的镜像清单 | 发布镜像适用于 64 位 `amd64` 和 `arm64`。请检查主机架构；如需源码构建，要使用源码目录而非发布包。 |
| Web 版能看到大附件，但 v1.0.5 客户端看不到 | Default 的旧版消息接口会略过超过 64 MiB 的文件，让旧客户端仍能收到后续消息。要下载原文件，请打开当前 Web 版。 |

## 原生 App

手机通过浏览器就能使用 Ferry。适用于 iOS 26+ 的 [FerryDrop App Store 版本](https://apps.apple.com/us/app/ferrydrop/id6810960820) 和适用于 Android 8+ 的[Android 1.0.2 (4) 签名 APK](https://github.com/max1874/ferry/releases/download/v1.0.6/FerryDrop-1.0.2-4.apk) 均为已发布的客户端。要试用在相应版本发布后才加入的功能，需要更新的构建。自行构建 [Android 应用](android/) 或 [iOS 应用](ios/Ferry/Ferry.xcodeproj)时，请参阅[原生构建说明](docs/user-guide.zh-Hans.md#其他运行方式)。未发布功能的构建和运行证据记录在对应 PR 中；源码功能并不代表已安装的发布版具备该功能。

## 开发

提交改动前请阅读[贡献指南](CONTRIBUTING.zh-Hans.md)和[产品边界](docs/product-core.zh-Hans.md)。[CI 工作流](.github/workflows/ci.yml)手动启动，不会在每个 PR 上自动运行。[发布流程](docs/release-process.zh-Hans.md)说明如何将已验证的候选产物发布为镜像和部署包。

## 安全

Ferry 在**可信私网**中使用明文 HTTP，不要将服务暴露到公网。加入的设备互相信任：任何一台都能删除消息，或让时间线自动清理旧消息，但已下载的副本和备份不受影响。链接预览在整个服务器上默认关闭。启用后，服务器可能访问任何设备发送的链接，包括一次性登录链接。参见[安全说明](SECURITY.zh-Hans.md)与[隐私政策](PRIVACY.zh-Hans.md)。

## 许可证

Ferry 采用 [MIT 许可证](LICENSE)。Web 应用使用的 [Tabler Icons](internal/webui/assets/tabler-icons-LICENSE.txt) 和[二维码生成库](internal/webui/assets/qrcodegen-LICENSE.txt)同样采用 MIT 许可证。
