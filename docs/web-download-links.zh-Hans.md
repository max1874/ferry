# Web 下载链接

> [English](web-download-links.md) | 简体中文

> **当前源码：**v1.0.5 已能签发五分钟内有效的单文件链接。保存文件时，使用已加入设备的 Bearer 令牌在文件所属时间线申请链接，再打开返回的 URL。普通集成权限 `read`、`read_write` 均可直接下载文件字节，但都不能签发链接或查询状态；AI 令牌也不是设备凭据。五分钟是开始下载的时限，不是完成下载的时限。新增的 `GET /api/v1/downloads/{ticket}/status` 接口要求提供申请链接的设备的 Bearer token。状态分 `pending`、`streaming`、`failed`、`sent`。只有非播放且不带 Range 头的完整 GET 才计入下载尝试。`sent` 表示服务器已写出完整响应，且检查过文件和签发设备仍然有效，不代表浏览器已保存文件。完整时间线 ZIP 快照和仅含指定分组成员的 ZIP 使用另行签发的导出票据，详见 [API](../api/openapi.yaml)。
>
> **播放与保存是两个操作。** 列出音视频附件时不会申请播放票据。只有点播放，当前客户端才会申请单文件链接，并附上 `?play=1` 以便内嵌播放和分段跳转。播放请求不算已完成的下载。能否解码取决于播放器，Ferry 不转码。服务端虽能识别 Matroska 播放请求，Web、Android 和 iOS 界面都只提供 MKV/Matroska 原文件下载；即使上传时标成 `video/mp4`，`.mkv` 文件也不显示播放器。

## 问题

- **Observed（Max，2026-10-11）**：在一台安卓手机上，用某个 App 的内置浏览器打开 Ferry Web，文件列表能显示，但点文件只弹出系统提示「没有应用可执行此操作。」，什么也没存下来。
- **Observed**：Web 原来的下载方式是带 Bearer 头取回文件，把字节包成 `blob:` URL，再点一个指向它的 `<a download>`。`blob:` URL 引用的是页面中的字节，并非独立的系统下载器能从 Ferry 请求的文件。这条路径还会在保存前把整个文件（最大 64 MiB）放在页面内存里。
- **Inferred**：报告里的内置浏览器就是这类 WebView；没有在那台手机上复现，结论来自提示文字和代码路径。

## 机制

最初只用于默认时间线的单文件下载链接随 [v1.0.2](releases/1.0.2.zh-Hans.md) 发布。

1. Web 在 Default 中仍使用 `POST /api/v1/files/{message_id}/link`；在命名时间线中则请求 `POST /api/v1/timelines/{timeline_id}/files/{message_id}/link`。
2. Server 返回同源路径 `/api/v1/downloads/{ticket}`：32 字节随机数，内存里只存它的 SHA-256，连同消息 ID、签发设备和过期时间。当前记录还绑定时间线 ID，不绑定整条时间线的版本。
3. Web 用普通的 `<a download>` 跳到这个路径。这样浏览器可用自带下载器处理，WebView 也可把 URL 交给其他浏览器，无需转交设备凭据。能否交接并保存仍取决于浏览器。
4. `GET /api/v1/downloads/{ticket}` 不需要 Bearer 头。格式不对、不存在、已过期，或签发设备已被吊销的 ticket，一律返回同样的 `404 not_found`。

原生应用保存文件时在 Default 上对 `/api/v1/files/{message_id}` 发起带 Bearer 的 GET：Android 写入文档 URI，iOS 暂存文件供导出。当前 Web 图片预览使用所选时间线的鉴权接口，不申请播放或下载票据。

## 取舍

URL 本身就是凭证：五分钟内，能访问到 Server 所在网络、又拿到这个 URL 的人，可以下载这一个文件。它不给其他文件、时间线或任何写权限。服务端的票据表只保存在内存中。服务器重启、签发设备被撤销、该文件被撤回或其时间线被移除后，都不能用它发起新下载。Ferry 在下载响应中发送 `Referrer-Policy: no-referrer`。它可能出现在那个浏览器的下载记录里。

## 否决的方案

- **用 Cookie 会话下载**：原设计保留 Bearer 鉴权，因为 Cookie 不按端口隔离，同一台主机上的其他服务也会收到（见 `docs/lan-auth.zh-Hans.md`）。
- **用 Service Worker 给下载跳转加 Bearer 头**：Service Worker 只在安全上下文里存在，而 Ferry 在局域网里走明文 HTTP。
- **一次性 ticket**：WebView 可能先请求一次 URL，再交给系统浏览器重新请求；第一次请求就作废的 ticket 恰好会弄坏这次要修的场景。

## 验收

- Go 测试源码 `TestDownloadLinkGrantsOneFileWithoutBearerUntilExpiryOrRevocation` 规定：签发需要 Bearer；文本消息返回 404；链接不带 Bearer 也能以附件形式下载到原始字节，有效期内可重复使用；到期、签发设备被吊销、ticket 格式不对或不存在时返回 404。
- 桌面 Chrome（2026-10-13），用 `8371f22` 构建的镜像、只监听 loopback：发送一个 3 MiB 随机文件后点它的卡片，页面只发出一次 `POST …/link`，浏览器的下载器保存下来的文件 SHA-256 与原文件一致。
- 未验证：用安卓内置浏览器和手机系统浏览器各真实下载一次。Max 在 1.0.2 发布时免除了这项检查（2026-10-13）。
