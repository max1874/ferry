# 隐私政策

> [English](PRIVACY.md) | 简体中文

本源码版本生效日期：2026-11-26

本政策适用于 Ferry Server、它提供的 Web 应用、Ferry iOS App（上架名 FerryDrop）和 Ferry Android App。

## 简要说明

Ferry 项目不运营服务器，没有账号系统，也不收集任何数据。消息和文件发送到你自己（或你信任的人）在自己网络里运行的 Ferry Server。收到链接时不会连接外部网站。

## App 在你的设备上保存什么

- 你填写的**服务器地址**，用于重新连接。Android 还会保存你填写的设备名。iOS 不保存设备名：加入界面会预先填好你在 iOS 设置里给这台 iPhone 起的名字，你可以在那里修改，设备加入时发给你的 Server。
- 设备加入时由你的 Ferry Server 签发的**设备 token**。iOS 把它存在钥匙串里；Android 用 Android Keystore 中的密钥加密保存。Android 的应用数据不参与系统备份。
- 你主动保存的文件会离开 Ferry，存到你选择的位置：iOS 上是你在「文件」里选的位置，Android 上是下载目录等位置。

App 不在后台读取剪贴板，也不包含统计、广告或崩溃上报 SDK。Web 和 Android 在本地生成 YouTube 和 GitHub 链接卡片。只有主动选择加载 YouTube 缩略图时，客户端才会连接 Google 的 `i.ytimg.com`，对方会看到视频 ID 和你的网络 IP。浏览器还可能在跨域请求中发送 Ferry 页面的来源（origin）。Ferry 不会发送消息正文、密码或设备 token。打开卡片中的外部链接后，适用目标网站的隐私政策。Ferry Server 不会抓取链接。

## Ferry Server 保存什么

Server 只保存显示共享时间线所需的数据：

- 每条消息的当前文本和按上传原样保存的文件，包括文件名、类型和大小。消息保留原始发送时间及发送设备的名称、类型和 ID。已编辑的文本还记录最后编辑设备的名称和用于同步的编辑序号。Ferry 不提供修订历史；编辑不能更改此前的副本和备份；
- 消息被收藏或取消收藏后的共享状态及其同步版本。收藏对所有已加入设备可见，而非仅对设置星标的设备可见；
- 每台已加入设备的名称、类型、加入时间，以及它的 token 的 hash；
- 可选共享访问密码的校验值。

这些数据存放在运行 Server 的机器上的数据目录里。Server 日志只记录启动配置和错误，不记录消息内容。数据由运行 Server 的人掌控，包括备份和删除。在 Web 应用里撤销一台设备，它的 token 就会失效。

## 网络安全

Ferry 为可信的私有网络设计，除非部署者自己在前面加一层 TLS 反向代理，否则使用未加密的 HTTP。同一网络里的其他人可能观察到流量。详见 [SECURITY.zh-Hans.md](SECURITY.zh-Hans.md)。

## 儿童

Ferry 是通用工具，不面向儿童。

## 变更与联系

本政策的变更会发布在 Ferry 仓库的这个文件里，并更新生效日期。有问题可以在 [GitHub issues](https://github.com/max1874/ferry/issues) 里提出。
