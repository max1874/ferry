# Ferry 新功能图解

[English](whats-new.md) · [README](../README.zh-Hans.md) · [安装与备份](user-guide.zh-Hans.md)

下面用十组图介绍最新稳定版 [v1.0.5](releases/1.0.5.zh-Hans.md) 之后 Ferry 源码中尚未发布的改动。要在合并前体验这些改动，请检出该 PR 的提交并从源码构建。点图可看原图。截图来自英文 Web 版，消息和文件都是示例。Docker 和 API 部分是参考图，不是安装截图。

## 1. 发送文件

单个文件的上限从 64 MiB 提高到了 **512 MiB**。可一次选择或拖入多项，移除不需要的文件，最后再点 **Send**。下图模拟了传输中断：第一个文件已经到达另一个浏览器。重试时，只发送队列中剩下的文件。

[![传输中断后，尚未送达的文件留在待发队列中](images/features/retry-queue.png)](images/features/retry-queue.png)

[发送前核对队列](images/features/queue.png)。Android 支持取消准备，也可以让队列在当前文件传完后停止。iOS 源码还支持从“照片”中多选以及取消单个下载；此处没有使用 iOS 真机截图。

## 2. 撰写和修改消息

两台设备可以修改同一条文本。如果另一方先保存了修改，你可以将对方的版本与未发送的草稿对照，再决定保留什么。原发送者、时间和消息位置都不变。

[![尚未保存的修改与最新已发布文本并列显示](images/features/edit-conflict.png)](images/features/edit-conflict.png)

[修改已发送的文本](images/features/edit.png) · [设置长文本粘贴及实体键盘的行为](images/features/paste-options.png)。将长文本粘贴为 `.txt` 只会把它加入队列，不会自动发送。

## 3. 整理消息和文件

右击或长按整个文件组，可以一起操作其中的文件；外框表示当前操作对象。打开单个文件的菜单则只操作该文件。选择待删除项时，组复选框中的横线表示只选中了部分成员。

[![整个文件组带有外框，下方是组操作菜单](images/features/group-actions.png)](images/features/group-actions.png)

[照片网格和附带文档](images/features/batch.png) · [单条消息操作](images/features/context-menu.png) · [批量选择](images/features/recall.png)

## 4. 搜索记录和保存收藏

示例中将类型设为 **Images** 并留空关键词，就能找到同一次发送里的两张照片，不会混入文档。每项结果都有 **Go to message**，可跳回原消息。搜索范围是当前时间线的所有记录，而不只是已显示的消息。

[![关键词为空的图片搜索和两个搜索结果](images/features/search-by-type.png)](images/features/search-by-type.png)

[按文件名搜索](images/features/search.png) · [查看另一浏览器添加的收藏](images/features/favorites.png)。取消收藏不会删除消息。

## 5. 浏览照片

在聊天、搜索或收藏夹里打开可预览的图片。用左右箭头浏览，或直接选择缩略图；当前图片始终位于缩略图栏中间。**Save** 下载原文件，而非缩略图。超过 **8 MiB** 的图片只提供下载。

[![图片浏览器及其导航箭头、缩略图栏和保存按钮](images/features/image-gallery.png)](images/features/image-gallery.png)

## 6. 预览链接和观看视频

点视频**标题**会打开 YouTube；若发布者允许嵌入，点**缩略图**可以直接在聊天里播放。有简介时最多显示两行。示例使用受控的预览数据和配图，没有连接真实的发布者账户。

[![同一条消息中的视频预览和网站预览](images/features/card.png)](images/features/card.png)

[预览设置](images/features/timeline-content.png)：可单独关闭 YouTube 预览，也可以选择 **Address only**，仅显示所有链接的地址。

## 7. 导出对话和下载文件

可单独下载一个原文件、只下载 `conversation.txt`，或把整条时间线下载成一个 ZIP。文件组菜单里的 **Save group** 只打包当前视图中属于该组的文件（最多 200 个），不含聊天文本。两种 ZIP 都不会临时存放在服务器上。

[![Web 导出页面中的整包 ZIP 和单独下载选项](images/features/export-browser.png)](images/features/export-browser.png)

**Individual downloads**（单项下载）列表直接显示每个文件的类型和大小。把指针移到支持预览的图片上即可预览；仅用键盘聚焦不会加载预览。选择文件即可下载原件。

[文件夹增量导出](images/features/export.png) · [对同一文件夹运行两次命令行导出](images/features/cli-incremental-export.png)。CLI 示例列出了核验后复用的文件；命令行只读取 **Default** 时间线。

## 8. 个性化聊天界面

给本浏览器设置昵称和图片，不会改变其他设备上显示的消息发送者。更换照片时，变暗区域不在裁剪范围内；只有点 **Save** 才会替换旧头像。

[![本机头像编辑器中的裁剪、缩放和旋转控件](images/features/profile-crop.png)](images/features/profile-crop.png)

[本机资料](images/features/settings.png) · [预览深色主题、字号和间距](images/features/appearance-preview.png) · [侧栏与底部输入框](screenshot-web.png) · [Local 的提示](images/features/server-notice.png)

## 9. 保护访问

**Local app lock** 控制能否在本浏览器打开 Ferry；**Shared access password** 控制新设备能否加入服务器。两者都不会加密文件。密码框留空不会关闭保护。

[![分开的本机解锁密码和共享加入密码控件](images/features/passwords.png)](images/features/passwords.png)

## 10. 从源码构建并连接其他工具

在源码目录中，Compose 用该目录里的文件构建服务端和 Web 应用；在 v1.0.5 发布包中，Compose 运行固定版本的发布镜像。下图说明源码构建方式，不代表已实际部署。升级前请先停止写入，备份整个数据卷。

[![从检出的源码到本机 Docker 镜像和持久化卷](images/features/checkout-compose.png)](images/features/checkout-compose.png)

[API 速查图](images/features/api-field-guide.png) · [OpenAPI 规范](../api/openapi.yaml)。对于单个下载，`sent` 表示服务器已写完响应，**不代表**浏览器已将文件保存到磁盘。

**连接工具有两种方式：**在 **Settings → Integrations** 中，通过 **Manage API tokens** 为工具签发只读或读写 API 令牌。要让可信连接器领取共享 AI 时间线中的任务，请勾选默认关闭的 [**AI compatibility**（AI 兼容）](user-guide.zh-Hans.md#ai-兼容)，点 **Generate AI token**。任何实现 [Ferry 协议](ai-connector-protocol.zh-Hans.md)的连接器均可使用此受限令牌，pi-ferry 只是其中一例。需要更换或撤销时，请在签发设备上使用 **Manage AI token**。

**Web 侧栏还可以：**[切换时间线](images/features/timeline-picker.png)，或[查看清空记录的确认框](images/features/clear-history.png)。清空历史须输入 `Delete all`，移除普通命名时间线本身须输入 `Delete timeline`。Default 和托管的 AI 时间线可以清空，但不能移除或重命名。
