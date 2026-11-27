# Ferry 分支使用指南

[English](fork-guide.md) · [快速开始](../README.zh-Hans.md)

## 更新与备份

**在现有分支源码目录里**运行以下命令，保留 `.env`、Compose 项目名、覆盖配置和 `ferry-data` 卷。备份会短暂停服，将数据库和附件一起复制。每次使用新文件名；不要公开备份。

```sh
scripts/ferry-data.sh backup ../ferry-before-upgrade.tar.gz
git remote -v                     # origin: https://github.com/Xalalau/ferry
git pull --ff-only
docker compose up -d --build
docker compose logs --tail=50 ferry
```

- **从上游发布包迁移？** 先在旧目录备份。用 `docker compose down` 停止并移除旧容器（**不要加 `-v`**）。克隆本分支，把 `COMPOSE_PROJECT_NAME` 设为原项目名，沿用数据卷和局域网配置，不要复制上游镜像覆盖项。先升级服务端再升级应用；回退时应恢复匹配的备份，不要只换回旧程序。
- **仅在需要恢复时使用：**`scripts/ferry-data.sh restore ../ferry-before-upgrade.tar.gz ../safety-before-restore.tar.gz` 会验证归档、备份现有卷，再替换其中的数据。平时停启用 `docker compose stop ferry` / `docker compose start ferry`。
- **看不到新功能？** 远端应指向 `Xalalau/ferry`，`docker compose config --images` 应输出 `xalalau/ferry:local`。确认后从本分支重新构建。`docker compose pull` 不会更新分支源码。迁移后时间线变空，往往是选错了卷：先核对项目名，暂勿写入。

## 网络与访问

- `127.0.0.1` 只指向当前设备。连接手机时，在 `.env` 中把 `FERRY_HOST_IP` 设为服务器的局域网私有 IP，再重新创建服务。局域网地址打不开时，请检查 Wi-Fi 客户端隔离、防火墙和 `FERRY_PORT`（默认 `42817`）。
- 若容器连到多个网络，在**容器内**设 `FERRY_LISTEN_HOST=0.0.0.0`，宿主机端口仍只绑定私网地址。使用私网 TLS 代理时，设置 `FERRY_TRUSTED_ORIGIN`，保留 `Host`，请求体上限需能容纳 **512 MiB 加上 multipart 封装**。详见[网络配置](docker-deployment.zh-Hans.md)。
**Settings → Authentication（身份验证）** 下面有两项彼此独立的密码设置：

- **Local app lock（本机启动锁）** 只控制在本机打开 Ferry。未设置密码时，唯一的输入框为空。设置后，同一个输入框会显示固定占位符 `********`，旁边出现 **Remove**。修改时先输入新密码，再在同一个框中输入当前密码；移除启动锁也需要当前密码。取消不会更改原来的锁。启动锁不加密文件或导出内容；在 Web 端清除该来源的站点数据会移除启动锁。
- **Shared access password（共享访问密码）** 只控制新设备加入。已设置时，唯一的输入框显示 `********`，而非真实密码。留空不会更改设置；要允许新设备免密加入，请点 **Remove** 并确认。已加入的设备在 **Devices** 中撤销前仍可使用，也可编辑、收藏或撤回共享项目，但无法撤回已保存的外部副本。

## 聊天与导出

本机发出的消息在右侧，其他设备发来的消息在左侧。同一次发送的文件可显示为一个默认展开的气泡（分组默认开启），但每个文件仍是独立消息。粘贴超过 **65,536 个 UTF-8 字节**时，默认询问是否转为待发 `.txt`；可以改为直接排队或关闭提示。粘贴不会发送。搜索匹配消息正文和附件**名称**，不索引文件内容。Web 可选 Enter 或 Ctrl/⌘+Enter 发送。

### 操作一组文件（Web）

在分组的标题或背景上右击、长按，或聚焦标题后按 **Shift+F10**。请看高亮范围：在分组上打开菜单会选中整组，在文件上打开则只针对该文件。普通点击标题只会展开或收起分组。

- 分组操作的范围是**打开菜单时，该组在当前页面里所代表的文件**，即使分组已收起也一样。例如，同批发送了五个文件，但搜索结果中只有两个，操作就只涉及这两个。收藏页同理，不会连带操作未收藏的成员。之后新增的成员不会自动加入本次操作。
- **Save group** 仅将这些原文件（最多 200 个）以流式 ZIP 一次下载，不含 `conversation.txt`、其他分组或不匹配的文件。失败时也不会转为 **Download all (.zip)**。若要导出整个会话，请用下文的完整导出。
- **Favorite group** 只补上尚未设置的共享星标；全组已收藏时则显示 **Unfavorite group**。**Unfavorite group** 和 **Delete group** 都只询问一次，并显示受影响的文件数。取消收藏不会删除文件；删除会在各设备上撤回原消息，但无法移除此前下载的副本。如有删除失败，先查看结果，再重试失败项。
- 要删除自己挑选的文件，可在聊天中打开 **Select messages**。气泡不会移位；分组复选框可区分未选、部分选中（横杠）和全选。可整组勾选，再逐项调整，核对数量后确认删除。取消不会作任何更改。

### 浏览图片与设置头像（Web）

打开消息中的图片，即可按显示顺序浏览当前聊天、搜索结果或收藏页面里已经列出的可预览附件。图库不会检索全部历史、展开已收起的分组，或补入搜索未匹配的同组文件。点两侧箭头或按 ←/→ 键可循环切换，到最后一张可回到第一张，反向亦然；只有一张时不能翻页。也可点底部缩略图栏切换：当前图片始终居中，两侧各最多显示两张相邻图片，超出首尾的部分留空。图库不会一次读取全部原图。若设置为点按预览，则选择哪张才会加载哪张，不会顺带请求尚未查看的相邻文件。超过 **8 MiB** 的图片只供下载，不加入图库。**Save** 按原文件名下载当前原图，而非缩略图。如果图片载入失败，可点 **Retry** 重试；按 **Esc** 关闭。

要更换 Web 头像，请打开 **Settings → Local profile → Choose photo**。可选不超过 2 MiB、每边不超过 4096 像素的 PNG 或 JPEG。拖动（或按方向键），再调整 **Zoom** 和 **Angle** 让主体落在框内。周边变暗，方便预览取景效果；**Reset** 可重置调整。**Save** 仅为当前浏览器和 Ferry 来源保存 128 × 128 像素的裁剪结果；点 **Cancel** 或锁定 Ferry 都会放弃草稿。原图和裁剪结果都不会上传。查看已保存的头像不进入附件图库。

### 打开视频链接或在聊天中播放（Web）

启用卡片和 YouTube 预览后，对于可见且受支持的链接，Ferry 可代为查询发布的标题和可选简介，浏览器则直接向 YouTube 请求缩略图。点标题会打开原视频；点缩略图才会在卡片内加载隐私增强模式的播放器。滚动到播放器完全离开可视范围、离开当前视图、锁定 Ferry 或关闭预览时，都会移除播放器；返回不会自动续播。若有简介，会显示在媒体下方，最多两行。没有可播放的缩略图时，仍可打开原始网址。即使视频能在 YouTube 打开，也未必能在局域网的 Ferry 内嵌播放。发布者的限制、来源与 referrer 校验、浏览器设置和网络条件都可能影响播放。测试使用受控播放器，未连接真实的 YouTube 服务。选择 **Address only** 可关闭所有链接预览。谁能看到你的 IP、播放器何时可能得知 Ferry 的来源，详见[隐私策略](../PRIVACY.zh-Hans.md)。

### 导出整个会话

**Export** 要选择父目录。复用同一导出工具、目录和浏览器配置以更新 `Ferry-<archive_id>/conversation.txt` 和 `files/`。文字记录含发送者、时间、当前消息、相对路径和共享星标（`[★]`）。请保留进度记录和文件。**这是可读副本，不是能还原服务端的备份。**

Android 使用系统目录选择器。Web 的增量目录导出需要浏览器支持目录写入；不支持时，请选择 **Download all (.zip)** 以一次浏览器下载保存所有文件，局域网明文 HTTP 下也可使用。服务器把 `conversation.txt` 及其引用的 `files/` 条目以标准 ZIP 的 **Store** 模式直接流式发送，不进行压缩，不创建临时归档，也不保留 ZIP 文件。只有内存里的短期下载凭据会过期：浏览器需在两分钟内**开始**下载，不是必须在两分钟内下载完毕。若取消，Ferry 会停止写入响应；浏览器中若有部分下载，请自行清理。每次完整导出生成的 ZIP 都是全量快照，并非增量更新。如果导出期间内容有变，请重新下载，不要使用不完整的文件。

只需要一个文件时，请打开单项下载列表。鼠标悬停在文件上或用键盘聚焦即可查看详情；符合条件的图片还可预览。点击下载按钮会保存原件。需要全部文件时请使用 ZIP，不用逐一启动下载。Ferry 无法确认浏览器实际保存了哪些文件。32 MiB 的大小限制仅适用于单独准备的浏览器聊天记录文本，不适用于流式 ZIP。如果附件超过 100,000 个，或传输需要超过 40 分钟，请使用增量目录导出或命令行工具。局域网明文 HTTP 下需要增量导出时，可在保存文件的电脑上使用命令行工具（Go 1.26.3+，文件系统需支持硬链接）：

```sh
go build -o ferry-export ./cmd/ferry-export
./ferry-export -server http://192.168.1.20:42817 -dest ./MyExports
```

工具以 **Ferry Export** 加入，token 存放在用户配置目录。若需要加入密码，通过 `FERRY_ACCESS_PASSWORD` 环境变量提供，不要放在命令行参数中。

## 其他运行方式

| 平台 | 从本分支源码运行 |
| --- | --- |
| 不用 Docker 的服务端 | 用 Go 1.26.3+ 运行 `go run ./cmd/ferry -listen 127.0.0.1:42817`；局域网访问另加 `-lan` 并改用私有 IP。数据默认存放在 `./ferry-data`；复制前应停服。Compose 备份脚本只适用于 Docker 数据卷。 |
| Android 8+ | 使用 JDK 17、SDK 37 和 Build Tools 37.0.0，运行 `cd android && ./gradlew :app:assembleDebug`，产物为 `app/build/outputs/apk/debug/app-debug.apk`。签名不同的 APK 不能原地覆盖已有安装。 |
| iOS 26+ | 在 Xcode 中打开 [Ferry.xcodeproj](../ios/Ferry/Ferry.xcodeproj)，选择 `Ferry` scheme；在设备上运行需选择自己的开发团队。本次移植仅审阅源码；上游 App Store/TestFlight 不分发此移植。 |

[产品行为](product-core.zh-Hans.md) · [API](../api/openapi.yaml) · [Tabler Icons](../internal/webui/assets/tabler-icons-LICENSE.txt) · [QR Code generator](../internal/webui/assets/qrcodegen-LICENSE.txt)
