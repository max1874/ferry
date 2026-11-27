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

**本机**发出的消息在**右侧**，**其他设备**发来的消息在**左侧**。一组附件也按发送设备靠左或靠右显示。

| 操作 | 相比[上游 Ferry](https://github.com/max1874/ferry) |
| --- | --- |
| 发送 | [拖入或选择文件](docs/images/fork/queue.png)，**单个最大 512 MiB**。只有点 **Send** 才发送；重试会跳过已确认的文件。同一次发送的文件显示在[默认展开的消息气泡](docs/images/fork/batch.png)中，照片以网格排列。[粘贴长文本](docs/images/fork/paste-options.png)可转为待发 `.txt`，不必截断。 |
| 整理 | [右键单击或长按](docs/images/fork/context-menu.png)可[编辑单条消息](docs/images/fork/edit.png)。[批量删除](docs/images/fork/recall.png)需先点 **Select messages**，再勾选并确认。按正文、网址或文件名[搜索全部历史](docs/images/fork/search.png)并跳回原消息。[收藏](docs/images/fork/favorites.png)在设备间同步。Web 会在移除星标前询问，并在上下文菜单打开时高亮目标消息。搜索结果和收藏都沿用聊天的消息布局和预览设置。 |
| 导出 | [增量导出](docs/images/fork/export.png)更新一份聊天记录文本，并跳过已保存的附件。浏览器不能选择目录时，可用 [Download all (.zip)](docs/images/fork/export-browser.png) 一次下载 `conversation.txt` 和所有原始附件。Ferry 以流式方式发送 ZIP，**不压缩，也不在服务器上存放 ZIP**。只需单个文件时，可在下载列表中悬停或用键盘聚焦以查看预览，再决定是否保存。 |
| 个性化 | 点头像即可打开[设置中的本机资料](docs/images/fork/settings.png)，查看较大的头像预览、更换或移除照片。返回聊天前即可预览[外观](docs/images/fork/appearance-preview.png)和[时间线设置](docs/images/fork/timeline-content.png)的效果。[本机启动密码与共享加入密码](docs/images/fork/passwords.png)互相独立，都不加密文件。[链接预览](docs/images/fork/card.png)自动显示可用的标题、描述或图片；YouTube 视频可显示发布的标题和缩略图。没有可用信息时只保留可点击的原始链接。选择 **Address only** 可关闭这些请求。 |

**原生应用：**[Android](android/)（8+）和 [iOS 工程](ios/Ferry/Ferry.xcodeproj)（26+）。使用本分支的功能需从此处源码构建。iOS 移植**仅经源码审阅**，未经编译或运行测试。

[命令行导出与原生构建](docs/fork-guide.zh-Hans.md) · [安全](SECURITY.zh-Hans.md) · [隐私](PRIVACY.zh-Hans.md) · [贡献指南](CONTRIBUTING.zh-Hans.md)。Ferry 采用 [MIT 许可证](LICENSE)。
