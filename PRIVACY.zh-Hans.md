# 隐私政策

> [English](PRIVACY.md) | 简体中文

生效日期：2026-12-03

本政策适用于 Ferry Server、它提供的 Web 应用、Ferry iOS App（上架名 FerryDrop）和 Ferry Android App。

## 简要说明

Ferry 不要求云端账号，项目不会收集你的共享消息和文件。这些内容保存在你自己（或你信任的人）运行的 Ferry Server 上。可选链接预览默认关闭；开启后可能把链接 URL 发送给对应网站，具体见下文。

## App 在你的设备上保存什么

- 你填写的**服务器地址**，用于重新连接。Android 还会保存你填写的设备名。iOS 不保存设备名：加入界面会预先填好你在 iOS 设置里给这台 iPhone 起的名字，你可以在那里修改，设备加入时发给你的 Server。
- 设备加入时由你的 Ferry Server 签发的**设备 token**。iOS 把它存在钥匙串里；Android 用 Android Keystore 中的密钥加密保存。Android 的应用数据不参与系统备份。
- 你主动保存的文件会离开 Ferry，存到你选择的位置：iOS 上是你在「文件」里选的位置，Android 上是下载目录等位置。

普通消息和文件传输使用你填写的服务器地址。Ferry 不在后台读取剪贴板，不包含统计、广告或崩溃上报 SDK。可选的网站请求在下文单独说明。

## Ferry Server 保存什么

Server 只保存显示共享时间线所需的数据：

- 按发送原样保存的消息和上传的文件，包括每个文件的文件名、类型和大小，以及每条消息的发送时间和发送设备的名称、类型（如 iPhone、Android）和 ID；
- 每台已加入设备的名称、类型、加入时间，以及它的 token 的 hash；
- 当前消息的共享收藏状态；
- 可选共享访问密码的校验值。

这些数据存放在运行 Server 的机器上的数据目录里。Server 日志只记录启动配置和错误，不记录消息内容。数据由运行 Server 的人掌控，包括备份和删除。在 Web 应用里撤销一台设备，它的 token 就会失效。

## 可选链接预览

每次安装的链接预览默认**关闭 / Address only**。开启后，Ferry Server 可以为可见消息里的链接请求元数据。网站可以看到服务器的 IP 地址、请求的 URL 路径和查询参数。Ferry 不随请求发送设备 token、共享密码、浏览器 Cookie 或消息正文；不会跟随重定向，也不保留预览缓存。只能请求当前文本中实际存在的准确链接。

YouTube 视频预览也默认关闭。开启后，Ferry 可以用视频 ID 获取公开标题和描述，客户端可以直接从 YouTube 请求缩略图。缩略图服务会看到观看者的 IP 地址和视频 ID。在 Web 应用中，点击缩略图才会加载 youtube-nocookie.com 播放器；播放器随后连接 YouTube，并可能按照其请求和 referrer 策略发送 Ferry 的 origin。点击标题或原始地址会在浏览器中打开网站。

关闭预览会停止预览请求，并移除当前卡片或播放器。设置仅影响本设备，其他设备独立选择。打开原始链接或保存到外部位置仍由你主动决定。详见[功能指南](docs/features.zh-Hans.md#可选链接预览)。


## 网络安全

Ferry 为可信的私有网络设计，除非部署者自己在前面加一层 TLS 反向代理，否则使用未加密的 HTTP。同一网络里的其他人可能观察到流量。详见 [SECURITY.zh-Hans.md](SECURITY.zh-Hans.md)。

## 儿童

Ferry 是通用工具，不面向儿童。

## 变更与联系

本政策的变更会发布在 Ferry 仓库的这个文件里，并更新生效日期。有问题可以在 [GitHub issues](https://github.com/max1874/ferry/issues) 里提出。
