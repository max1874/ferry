# Ferry

[English](README.md) · [Xalalau/ferry](https://github.com/Xalalau/ferry) · [部署与备份指南](docs/fork-guide.zh-Hans.md)

自己设备之间的聊天：在手机上发送文字、链接或文件，在电脑上接着用。历史记录保存在你**可信局域网**内的服务器上。有浏览器就够了；Ferry 不会监视剪贴板。

## 用 Docker 运行

全新安装（需要 Git 和 Docker Compose v2）：

```sh
git clone https://github.com/Xalalau/ferry.git
cd ferry
docker compose up -d --build
```

打开 **<http://127.0.0.1:42817>**。[Compose 配置](compose.yaml) 从**本分支源码**构建服务端和 Web 应用，不使用上游发布镜像。已有部署？[先备份，再更新](docs/fork-guide.zh-Hans.md#更新与备份)。

**连接手机：**把 [`.env.example`](.env.example) 复制为 `.env`，将 `FERRY_HOST_IP` 设为电脑的**局域网私有 IP**，再运行最后一条命令。在电脑上打开该地址（如 `http://192.168.1.20:42817`），用同一 Wi-Fi 下的手机扫描 **Devices → Connect another device** 中的二维码。不要将 Ferry 暴露到公网。

## 本分支的改进

[![Web 聊天中，本机发送的一组文件在右侧，另一台设备的回复在左侧](docs/images/fork/overview.png)](docs/images/fork/overview.png)

**本机**发出的消息在**右侧**，**其他设备**发来的消息在**左侧**。一组附件也按发送设备靠左或靠右显示。**Ferry Server** 下方以较小字号显示「Your data stays on this Ferry server.」（在紧凑侧栏里点服务器图标可查看）。这指的是聊天记录存放的位置；[链接预览](PRIVACY.zh-Hans.md)仍可能访问外部网站。

| 操作 | 相比[上游 Ferry](https://github.com/max1874/ferry) |
| --- | --- |
| 发送 | [拖入或选择文件](docs/images/fork/queue.png)，**单个最大 512 MiB**。只有点 **Send** 才发送；重试会跳过已确认的文件。同一次发送的文件显示在[默认展开的消息气泡](docs/images/fork/batch.png)中，照片以网格排列。[粘贴长文本](docs/images/fork/paste-options.png)可转为待发 `.txt`，不必截断。 |
| 整理 | [右键单击或长按消息](docs/images/fork/context-menu.png)可[编辑单条消息](docs/images/fork/edit.png)。在[分组标题或背景](docs/images/fork/group-actions.png)上打开菜单，可一起保存、收藏、取消收藏或删除该组显示的文件；在单个文件上打开菜单则只操作该文件。[Select messages](docs/images/fork/recall.png) 中的分组复选框会区分未选、部分选中和全选。对分组取消收藏或删除时，需先确认受影响的文件数。 |
| 查找与浏览 | 按正文、网址或文件名[搜索全部历史](docs/images/fork/search.png)，也可以打开各设备共享的[收藏](docs/images/fork/favorites.png)。在这些页面操作分组不会连带处理未匹配或未收藏的成员。打开一张照片，用方向键、两侧箭头或[缩略图栏](docs/images/fork/image-gallery.png)浏览本页面内可预览的图片附件；点 **Save** 下载当前原图。 |
| 导出 | **Save group** 只将该组在当前页面显示的原文件打成流式 ZIP，不含聊天记录。[增量导出](docs/images/fork/export.png)更新一份聊天记录文本，并跳过已保存的附件。浏览器不能选择目录时，可用 [Download all (.zip)](docs/images/fork/export-browser.png) 一次下载 `conversation.txt` 和所有原始附件。Ferry 以流式方式发送 ZIP，**不压缩，也不在服务器上存放 ZIP**。只需单个文件时，可在下载列表中悬停或用键盘聚焦以查看预览，再决定是否保存。 |
| 个性化 | 点头像打开[本机资料](docs/images/fork/settings.png)。选好照片后可[平移、缩放或旋转](docs/images/fork/profile-crop.png)，用 **Save** 把裁剪后的头像保存到当前浏览器，或用 **Cancel** 保留原头像。照片不会上传。也可预览[外观](docs/images/fork/appearance-preview.png)和[时间线设置](docs/images/fork/timeline-content.png)。[本机启动密码与共享加入密码](docs/images/fork/passwords.png)互相独立，都不加密文件。 |
| 预览链接 | [链接卡片](docs/images/fork/card.png)可自动获取预览信息。对于支持的 YouTube 链接，点发布者的标题会打开原视频，点缩略图才会**在聊天中**加载 YouTube 隐私增强模式的播放器。如果有简介，会显示在媒体下方。选 **Address only** 可关闭链接预览。 |

以上是 **Web 应用**的操作。截图使用示例内容，并非从发布网站实时获取的媒体。能否嵌入播放取决于视频、浏览器和网络；原始链接仍可使用。

**原生应用：**[Android](android/)（8+）和 [iOS 工程](ios/Ferry/Ferry.xcodeproj)（26+）。本分支的原生客户端需从此处源码构建，操作方式与 Web 应用不同。iOS 移植**仅经源码审阅**，未经编译或运行测试。

[命令行导出与原生构建](docs/fork-guide.zh-Hans.md) · [安全](SECURITY.zh-Hans.md) · [隐私](PRIVACY.zh-Hans.md) · [贡献指南](CONTRIBUTING.zh-Hans.md)。Ferry 采用 [MIT 许可证](LICENSE)。
