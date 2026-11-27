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

[![本分支的 Web 聊天：已编辑的消息、分组文件和两个待发附件](docs/images/fork/overview.png)](docs/images/fork/overview.png)

| 操作 | 相比[上游 Ferry](https://github.com/max1874/ferry) |
| --- | --- |
| 发送 | [拖入或选择文件](docs/images/fork/queue.png)，**单个最大 512 MiB**。只有点 **Send** 才发送；重试会跳过已确认的文件。同一次发送的文件显示在[默认展开的消息气泡](docs/images/fork/batch.png)中，照片以网格排列。[粘贴长文本](docs/images/fork/paste-options.png)可转为待发 `.txt`，不必截断。 |
| 整理 | [右键单击或长按](docs/images/fork/context-menu.png)可[编辑单条消息](docs/images/fork/edit.png)。[批量删除](docs/images/fork/recall.png)需先点 **Select messages**，再勾选并确认。按正文、网址或文件名[搜索全部历史](docs/images/fork/search.png)并跳回原消息。[收藏](docs/images/fork/favorites.png)在设备间同步。 |
| 导出 | [增量导出](docs/images/fork/export.png)更新一份聊天记录文本，并跳过已保存的附件。不能选择目录时，可通过[浏览器下载](docs/images/fork/export-browser.png)分别保存 `conversation.txt` 和附件。不打 ZIP 包。 |
| 个性化 | 在[设置](docs/images/fork/settings.png)中更改本机名称、照片、[外观](docs/images/fork/appearance-preview.png)和预览。启动密码与加入服务器的密码互相独立，都不加密文件。[链接卡片](docs/images/fork/card.png)在本地生成；只在主动请求时加载 YouTube 缩略图。 |

**原生应用：**[Android](android/)（8+）和 [iOS 工程](ios/Ferry/Ferry.xcodeproj)（26+）。使用本分支的功能需从此处源码构建。iOS 移植**仅经源码审阅**，未经编译或运行测试。

[命令行导出与原生构建](docs/fork-guide.zh-Hans.md) · [安全](SECURITY.zh-Hans.md) · [隐私](PRIVACY.zh-Hans.md) · [贡献指南](CONTRIBUTING.zh-Hans.md)。Ferry 采用 [MIT 许可证](LICENSE)。
