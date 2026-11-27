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

在当前设备上，本机发出的消息在右侧，其他设备发来的消息在左侧；成组发送的附件也遵循这一规则。默认开启分组，仅合并同一次发送的文件。粘贴超过 **65,536 个 UTF-8 字节**时，默认询问是否转为待发 `.txt`；可以改为直接排队或关闭提示。粘贴不会发送。搜索匹配消息正文和附件**名称**，不索引文件内容。超过 **8 MiB** 的图片仅供下载。Web 可选 Enter 或 Ctrl/⌘+Enter 发送。

**Export** 要选择父目录。复用同一导出工具、目录和浏览器配置以更新 `Ferry-<archive_id>/conversation.txt` 和 `files/`。文字记录含发送者、时间、当前消息、相对路径和共享星标（`[★]`）。请保留进度记录和文件。**这是可读副本，不是能还原服务端的备份。**

Android 使用系统目录选择器。Web 的增量目录导出需要浏览器支持目录写入；不支持时，请选择 **Download all (.zip)** 以一次浏览器下载保存所有文件，局域网明文 HTTP 下也可使用。服务器把 `conversation.txt` 及其引用的 `files/` 条目以标准 ZIP 的 **Store** 模式直接流式发送，不进行压缩，不创建临时归档，也不保留 ZIP 文件。只有内存里的短期下载凭据会过期：浏览器需在两分钟内**开始**下载，不是必须在两分钟内下载完毕。若取消，Ferry 会停止写入响应；浏览器中若有部分下载，请自行清理。每次生成的 ZIP 都是完整快照，并非增量更新。如果导出期间内容有变，请重新下载，不要使用不完整的文件。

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
