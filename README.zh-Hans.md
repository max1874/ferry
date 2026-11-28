# Ferry

[English](README.md) · [Xalalau/ferry](https://github.com/Xalalau/ferry) · [部署与备份指南](docs/fork-guide.zh-Hans.md)

自己设备之间的聊天：在手机上发送文字、链接或文件，在电脑上接着用。历史记录保存在你**可信局域网**内的服务器上。有浏览器就够了；Ferry 不会监视剪贴板。

[![在电脑浏览器和手机浏览器之间用 Ferry Web 共享示例文件](docs/images/fork/showcase.zh-Hans.png)](docs/demo.zh.gif)

[观看 Web 演示](docs/demo.zh.gif) · [浏览功能图解](docs/whats-new.zh-Hans.md)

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

这里对比的是[上游 Ferry](https://github.com/max1874/ferry) 的 `b19c349` 版本。局域网聊天、扫码加入、发送原文件、查看单张照片、撤回单条消息和备份服务器，都是上游已有的功能。下列截图使用示例内容，展示的是 **Web**（浏览器版）应用。原生应用的控件有所不同；iOS 移植仅经源码审阅。

[查看聊天界面原图](docs/images/fork/overview.png) · [本分支的新功能：十类用法图解](docs/whats-new.zh-Hans.md)

### 使用 Web 侧栏

- 点个人资料名称右侧的按钮可收起侧栏。收起后，按钮取代头像，点它即可再次展开。在桌面布局下，Ferry 会在当前浏览器记住你的选择。窗口宽度不超过 640 像素时，展开的侧栏只会临时覆盖在页面上，不会改变桌面偏好。
- **Settings**（设置）仍在导航区，与下方的服务器状态之间留有间距。将指针悬停在 **Local** 上、用键盘将焦点移到它上面，或轻点它，就能看到[服务器提示](docs/images/fork/server-notice.png)：「Your data stays on this Ferry server.」（数据保存在这台 Ferry 服务器上）。侧栏收起时请对服务器图标做同样的操作。平时不显示这条提示。

### 选择共享时间线（Web）

- 展开侧栏时，直接使用头像下方的下拉框。只有收起侧栏后，展开按钮正下方才会出现 **Choose timeline**（选择时间线）图标；点它可打开对话框，里面有相同的下拉框和按钮。聊天标题栏不放这些控件。选中名称只会切换当前标签页的时间线。
- 如果浏览器支持自定义下拉框，[展开的时间线列表](docs/images/fork/timeline-picker.png)会跟随 Ferry 的主题。收起时，长名称可能以省略号结尾；展开列表后会换行显示。其他浏览器使用系统自带的选择器。
- 名称旁有两个上下排列的小按钮。点上方的 **+** 可为新时间线命名并打开；点下方的 **−** 可在移除当前时间线前核对详情。选中 **Default** 时，**−** 仍然可见，但不可用。
- **Timeline**（聊天）、**Search**（搜索）、**Favorites**（收藏）和 **Export**（导出）都对应当前打开的时间线。**Devices**（设备）和共享加入密码对整个服务端生效。本机资料和显示偏好不会随时间线切换而改变。
- 时间线不是私密房间：只要加入了这台服务器，就可以在 Web 版打开其中任意一条。要和旧客户端或原生应用共享内容，请用 **Default**（默认时间线）；命令行工具也只能导出 Default。

### 发送文件

- 单个文件的发送上限从 64 MiB 提高到 **512 MiB**。
- [一次选择多张照片、多个视频或多份文档](docs/images/fork/queue.png)，也可以把文件拖进聊天窗口。
- 点 **Send** 之前，可以先查看待发队列，移除不想发送的文件。
- 如果传输失败，只需[重试剩下的文件](docs/images/fork/retry-queue.png)，已确认发送成功的不用重发。
- 在 Android 应用中，可以在准备文件时取消，也可以等当前文件发完就停止。iOS 源码中也有这些控件，以及从「照片」中多选和取消文件下载的按钮。

### 撰写和编辑消息

- 粘贴的文本超过文字消息的 64 KiB 上限时，可以让 Ferry 在转成待发 `.txt` 文件前先询问、直接加入待发队列，或保留为文本。粘贴不会触发发送。
- **Web**：打开 [Settings → Writing and sending](docs/images/fork/paste-options.png)（设置 → 撰写与发送）。**Physical keyboard**（实体键盘）默认用 Enter 发送、Shift+Enter 换行。如果想用 Enter 换行，可改用 Ctrl/⌘+Enter 发送。
- [改正已经发出的文字消息](docs/images/fork/edit.png)，也可以在另一台已加入的设备上改。消息仍在原来的位置，发送者和发送时间也不变。
- 可以查看谁最后编辑了消息。如果两台设备同时编辑，可以先[对照自己的草稿和较新的文本](docs/images/fork/edit-conflict.png)，再决定如何保存。

### 整理消息和文件

- [一起发送的文件会显示为一组](docs/images/fork/batch.png)。可以折叠、展开，也可以关闭分组。照片按网格排列，每个文件仍是独立的。
- 右击或长按消息即可[打开操作菜单](docs/images/fork/context-menu.png)。Web 版也可以用键盘打开；边框会标出当前操作的对象。
- [一次撤回多条消息](docs/images/fork/recall.png)。选择时聊天内容不会挪动，核对数量后再确认撤回。如果只有部分消息撤回失败，只需重试那几条。
- **Web**：[整组收藏、取消收藏或删除](docs/images/fork/group-actions.png)。如果打开的是单个文件的菜单，操作仍只对那个文件生效。
- **Web**：用一个复选框就能选中整组或取消整组的选择，折叠后也一样。框内的横线表示只选中了部分文件。

### 清空一条时间线（Web）

- 想清空内容但保留时间线，请点 **Select messages** 旁的 **Clear history**。这会为所有设备撤回该时间线中的**全部**消息、附件和星标，不限于当前屏幕。若要连同内容一起移除这条命名时间线，请改用名称旁的 **−**。Default 可以清空，但不能移除。
- 无论清空还是移除，都要先[核对时间线名称和消息数](docs/images/fork/clear-history.png)，再原样输入 `Delete all` 并确认。如果内容已变化，请关闭对话框，重新核对时间线后再操作。其他时间线、已下载的副本和备份不受影响。

### 查找以前的消息和文件

- [搜索当前时间线的全部记录](docs/images/fork/search.png)中的文字、链接或文件名，不限于屏幕上已有的消息。Ferry 不搜索附件内容。
- 按文字、链接、图片或其他文件筛选。[不输入关键词也可以只浏览其中一类](docs/images/fork/search-by-type.png)。
- 不管消息是多久以前发的，都可以从搜索结果直接跳到原消息。
- [收藏消息和文件](docs/images/fork/favorites.png)后，在另一台设备上打开同一条时间线，也能从收藏夹找到它们。取消收藏不会删除消息；Web 版会先询问是否取消收藏。
- 在搜索结果和收藏夹里也能直接看到照片、链接预览和文件组。如果一组里只有两个文件符合条件，就只显示这两个，整组操作也只对它们生效。

### 浏览照片

- 可以让图片自动在聊天中显示预览，也可以设为点按才预览。超过 **8 MiB** 的图片只供下载。
- **Web**：用两侧箭头或键盘[浏览当前聊天、搜索结果或收藏夹里的照片](docs/images/fork/image-gallery.png)。到了最后一张，再按向右箭头就会回到第一张。
- **Web**：可以从底部的缩略图栏选照片。当前照片的缩略图始终居中，第一张和最后一张也一样。
- **Web**：按原文件名和原画质保存正在查看的照片，也可以直接从消息菜单保存单个附件。

### 预览链接和播放视频

- 可以直接打开文字消息里的链接；复制消息时得到的仍是原文。
- 如果网站提供了相关信息，就能[看到它的标题、简介和图片](docs/images/fork/card.png)，GitHub 仓库也一样。找不到有用的信息时，就只显示链接。
- YouTube 的常规链接、Shorts 短视频和 `youtu.be` 短链接都能显示视频发布者提供的标题和缩略图。可以单独关闭视频预览，也可以选 **Address only** 关闭所有链接预览。
- **Web**：点视频标题会打开原来的 YouTube 页面，点缩略图才会在聊天中播放。视频不会自动播放，有些视频也不允许嵌入播放。
- **Web**：缩略图或播放器下方最多显示两行发布者提供的视频简介。[隐私政策](PRIVACY.zh-Hans.md)说明了预览何时会访问外部网站。

### 导出和下载

- 将聊天记录导出为可直接阅读的 `conversation.txt`，其中包含日期、发送者、当前正文、最后编辑者、收藏标记，以及指向 `files/` 中原附件的链接。
- [更新已有的导出文件夹](docs/images/fork/export.png)。即使重新打开 Ferry，也会跳过已核验的副本，保留无关文件和以前导出的 `conversa.txt`。可使用支持写入本地文件夹的浏览器，或 Android 的目录选择器。iOS 源码中也有文件夹导出功能。
- **Web**：可以只下载聊天记录文本，不下载附件。
- **Web**：在下载列表中按文件名选择原文件，图标表示文件类型。列表直接显示文件大小。将指针悬停在支持预览的图片上即可查看缩略图。
- **Web**：[把整个聊天下载为一个 ZIP 文件](docs/images/fork/export-browser.png)，即使浏览器没有文件夹选择器也可以。里面有聊天记录和所有尚未撤回的附件。
- **Web**：也可以只下载一组文件的 ZIP，最多包含该组在当前视图中显示的 200 个原文件，不含聊天记录或其他文件。
- 两种 ZIP 都只打包、不压缩，也不会在服务器上保存，哪怕只是临时存放。这些副本供人阅读，不能用来恢复 Ferry。
- 用[命令行导出工具](cmd/ferry-export/)更新导出文件夹，不用打开浏览器。在局域网中使用普通 HTTP 连接也可以。命令行只导出 Default；要导出命名时间线，请用 Web 版的 Export。

### 自定义聊天界面

- 给本机的 Ferry 设置[本地昵称和头像](docs/images/fork/settings.png)，不会改变这台设备在别人聊天里显示的名称。在 Web 版，可先展开侧栏再点头像，也可直接进入 **Settings → Local profile**（设置 → 本机资料）。
- **Web**：可以放大查看已保存的头像。更换头像时可以[移动、缩放或旋转照片](docs/images/fork/profile-crop.png)，裁剪框外的部分仍然可见，只是颜色变暗。点 **Save** 才会更改头像，不会上传任何图片。
- 不想跟随系统时，可以自己选择浅色或深色主题。
- 消息字号和间距可以分开设置，间距可选紧凑或宽松。
- 用示例消息预览[外观](docs/images/fork/appearance-preview.png)和[时间线设置](docs/images/fork/timeline-content.png)的效果，不影响自己的聊天。
- **Web**：消息输入框靠近页面底部。时间戳旁仍能查看发送者和编辑者的信息。

### 设置访问密码

- 设置[本机解锁密码](docs/images/fork/passwords.png)，别人即使在这台设备上打开 Ferry，也不能直接看到聊天。它与加入服务器用的共享密码相互独立，两种密码都不会加密文件。
- 在 Android 应用中启用本机锁后，最近使用的应用列表里不会显示聊天内容。
- 可以在 Android 或 Web 版的设置里管理共享加入密码。把输入框留空不会再意外取消保护：移除共享密码前需要确认；更改或移除本机密码则需要输入当前密码。

### 运行本分支或接入其他工具

- 默认的 Docker 配置从**你本地检出的源码**构建，而不是使用原项目的发布版本。[迁移指南](docs/fork-guide.zh-Hans.md#更新与备份)介绍了切换时如何保留已有的聊天记录。
- 其他客户端可以通过 [API](api/openapi.yaml) 搜索历史记录、跟踪编辑和收藏变更、请求预览，并导出一份内容一致的副本。设备还可以查看自己每个下载链接的传输状态，但传输完成不代表浏览器已经保存了文件。

**原生应用：**[Android](android/)（8+）和 [iOS 工程](ios/Ferry/Ferry.xcodeproj)（26+）。本分支的原生客户端需从此处源码构建，操作方式与 Web 应用不同。iOS 移植**仅经源码审阅**，未经编译或运行测试。

[命令行导出与原生构建](docs/fork-guide.zh-Hans.md) · [安全](SECURITY.zh-Hans.md) · [隐私](PRIVACY.zh-Hans.md) · [贡献指南](CONTRIBUTING.zh-Hans.md)。Ferry 采用 [MIT 许可证](LICENSE)。
