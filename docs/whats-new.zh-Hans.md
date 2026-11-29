# Ferry 新功能图解

[English](whats-new.md) · [README](../README.zh-Hans.md) · [安装与备份](user-guide.zh-Hans.md)

下面分十一节介绍 Ferry 当前源码相较于[已发布的 v1.0.5 版本](releases/1.0.5.zh-Hans.md)新增的功能。点图可看原图。截图来自英文 Web 版，消息和文件都是示例；Docker 和 API 部分是参考图，不是安装截图。

## 1. 发送文件

普通文件发送的单文件上限从 v1.0.5 的 64 MiB 提高到了 **512 MiB**。可一次选择或拖入多个文件，移除不需要的文件，最后再点 **Send**。若已有文字草稿且文件队列为空，用 **+** 添加第一个文件，不要直接拖入。下图模拟了传输中断：第一个文件已经到达另一个浏览器。重试时，只发送队列中剩下的文件。Web 端上传文件时会显示整个队列的进度条，点 **Cancel**（取消）可停止发送：已确认的文件保持已发送，其余留在队列中。

[![传输中断后，尚未送达的文件留在待发队列中](images/features/retry-queue.png)](images/features/retry-queue.png)

[发送前核对队列](images/features/queue.png)。在普通 Web 时间线中，发送队列中的文件不会顺带发送文字草稿。麦克风也用于准备文件：**Stop** 保留录音，**Send** 才会分享。通过局域网明文 HTTP 访问时，浏览器会改用音频选择器，不能直接在页面内录音。

[![Web 输入区内的录音计时、停止和丢弃控件](images/features/voice-recording.png)](images/features/voice-recording.png)

上图为真实的 Web 录音界面；演示使用模拟麦克风输入，没有采集真人声音。

原生应用中，麦克风旁的相机可在 **Default** 中拍照或录像并加入待发队列；在相机中确认不等于发送。Android 支持取消准备，也可以让队列在当前文件传完后停止；iOS 源码还支持从“照片”中多选和取消单个下载。此处并非原生应用的真机截图。

## 2. 撰写和修改消息

两台设备可以修改同一条文本。如果另一方先保存了修改，你可以将对方的版本与未发送的草稿对照，再决定保留什么。原发送者、时间和消息位置都不变。

[![尚未保存的修改与最新已发布文本并列显示](images/features/edit-conflict.png)](images/features/edit-conflict.png)

[修改已发送的文本](images/features/edit.png) · [设置长文本粘贴及实体键盘的行为](images/features/paste-options.png)。将长文本粘贴为 `.txt` 只会把它加入队列，不会自动发送。

在 Web 上，消息菜单中的 **Reply** 会把它引用在你的回复上方；点击引用即可跳到原消息。

## 3. 整理消息和文件

右击或长按整个文件组，可以一起操作其中的文件；外框表示当前操作对象。打开文件格的菜单则只操作该原件。在搜索或收藏页操作一组文件，不会连带操作未在该组显示的成员。要另选若干项，请用 **Select messages**；组复选框中的横线表示只选中了部分成员。Ferry 的删除对话框会说明操作对象，默认焦点在 **Cancel**；确认后会为所有人撤回原件，但无法收回外部副本。

[![整个文件组带有外框，下方是组操作菜单](images/features/group-actions.png)](images/features/group-actions.png)

[照片网格和附带文档](images/features/batch.png) · [单条消息操作](images/features/context-menu.png) · [批量选择](images/features/recall.png)

## 4. 搜索记录和保存收藏

在侧栏 **Search** 中选 **Images** 并留空关键词，就能找到同一次发送里的两张照片，不会混入文档。要查文字，可输入部分正文、网址或文件名（最多 256 个 UTF-8 字节）。Ferry 搜索当前时间线，不检索文件内容；每页最多返回 50 个匹配项。

[![关键词为空的图片搜索和两个搜索结果](images/features/search-by-type.png)](images/features/search-by-type.png)

[按文件名搜索](images/features/search.png) · [查看另一浏览器添加的收藏](images/features/favorites.png)。取消共享收藏不会删除消息。

不想输入关键词时，可以用**时间线顶部的漏斗**浏览。结果逐条列出，涵盖整条时间线，包括比已加载聊天更早的消息。类型可多选，也可用旁边的标签按钮按一个或多个标签缩小范围。**Go to message** 定位到对应原消息；清空筛选即恢复阅读位置和草稿。筛选视图不能批量选择或清空历史。回到聊天后，输入区上方的向下箭头可跳到最新消息，不会发送草稿。

[![Web 聊天工具栏中用于按类型浏览消息的时间线筛选器](images/features/timeline-filter.png)](images/features/timeline-filter.png)

## 5. 浏览照片

在聊天、筛选后的时间线、搜索或收藏夹里打开可预览的图片。用左右箭头浏览，或直接选择缩略图；当前图片始终位于缩略图栏中间。**Save** 下载原文件，而非缩略图。超过 **8 MiB** 的图片只提供下载。

[![图片浏览器及其导航箭头、缩略图栏和保存按钮](images/features/image-gallery.png)](images/features/image-gallery.png)

## 6. 预览链接和观看视频

点视频**标题**会打开 YouTube；若发布者允许嵌入，点**缩略图**可以直接在聊天里播放。有简介时最多显示两行。示例使用受控的预览数据和配图，没有连接真实的发布者账户。

[![同一条消息中的视频预览和网站预览](images/features/card.png)](images/features/card.png)

[预览设置](images/features/timeline-content.png)：可单独关闭 YouTube 预览，也可选 **Address only** 来避免链接预览请求。在当前 Web 版中，托管 Agent 时间线的链接一律只显示地址。

**视频附件**和视频链接不同：点 **Play** 从你的 Ferry 服务器播放附件，点文件标题则下载原件。受支持的音频也是点播放才加载。不同设备支持的编码不同；MKV 在 Web、Android 和 iOS 上均只提供下载，Ferry 不会转码。

## 7. 导出对话和下载文件

可单独下载一个原文件、只下载 `conversation.txt`，或把整条时间线下载成一个 ZIP。文件组菜单里的 **Save group** 只打包当前视图中属于该组的文件（最多 200 个），不含聊天文本。两种 ZIP 都不会临时存放在服务器上。

[![Web 导出页面中的整包 ZIP 和单独下载选项](images/features/export-browser.png)](images/features/export-browser.png)

**Individual downloads**（单项下载）每页列出 25 个附件，`conversation.txt` 单独列出。每项按文件名显示类型标签，并显示记录的大小。把指针移到不超过 8 MiB 的 PNG 或 JPEG 上，会读取原件以生成缩略图（扩展名须与文件头一致，每边不超过 4096 像素）。仅用键盘聚焦不会读取。选择文件即可下载原件。

[文件夹增量导出](images/features/export.png) · [对同一文件夹运行两次命令行导出](images/features/cli-incremental-export.png)。CLI 示例列出了核验后复用的文件；命令行只读取 **Default** 时间线。

## 8. 个性化聊天界面

在 **Settings** 中，**Profile**、**Timeline** 和 **Access** 都是页内跳转入口。在 **Profile & appearance** 下为本浏览器设置名称和图片，不会更改设备名或消息记录的发送者。头像周围变暗的区域不在裁剪范围内；只有点 **Save** 才会替换旧头像。名称和头像都会分享给这台服务器上的其他设备。在聊天中，同一发送者的每组连续消息以其共享名称（没有时为设备名称）和头像开头，显示在气泡之外。

[![本机头像编辑器中的裁剪、缩放和旋转控件](images/features/profile-crop.png)](images/features/profile-crop.png)

[本机资料](images/features/settings.png) · [预览深色主题、字号和间距](images/features/appearance-preview.png) · [侧栏与底部输入框](screenshot-web.png) · [Local 的提示](images/features/server-notice.png)

服务器图标周围的默认圆环会随服务器附件卷占用率升高而填充；它不是手机或电脑的本机容量，也不代表这条时间线的大小。50% 及以下为蓝色，约 70% 为琥珀色，从 80% 到 95% 由黄逐渐变红。悬停、聚焦或轻点可查看可用空间、总容量和占用百分比。可在 **Appearance** 中隐藏指示器或切换样式，只对本机生效。

[![示例服务器卷已用 70%：琥珀色圆环的提示显示总容量 1 TB，剩余 300 GB](images/features/server-storage.png)](images/features/server-storage.png)

## 9. 保护访问

**Local app lock** 控制能否在本浏览器打开 Ferry；**Shared access password** 控制新设备能否加入服务器。两者都不会加密文件。密码框留空不会关闭保护。

[![分开的本机解锁密码和共享加入密码控件](images/features/passwords.png)](images/features/passwords.png)

## 10. 从源码构建并连接其他工具

从本仓库的 **Code** 菜单复制克隆地址，用 Git 克隆后检出要运行的提交。按照[从源码构建镜像](../README.zh-Hans.md#从源码构建镜像)的步骤运行 `docker compose up -d --build`，即可一起构建服务端和内嵌 Web 应用。已发布的 v1.0.5 Compose 部署包默认使用 `ghcr.io/max1874/ferry:1.0.5`。切换版本前请[先停服并备份整个数据卷](user-guide.zh-Hans.md#更新与备份)。

[![从检出的源码到本机 Docker 镜像和持久化卷](images/features/checkout-compose.png)](images/features/checkout-compose.png)

[API 速查图](images/features/api-field-guide.png) · [OpenAPI 规范](../api/openapi.yaml)。对于单个下载，`sent` 表示服务器已写完响应，**不代表**浏览器已将文件保存到磁盘。

**连接工具有两种方式：**在 **Settings → Integrations** 中，通过 **Manage API tokens** 为工具签发只读或读写 API 令牌。要让可信连接器领取共享 AI 时间线中的任务，请勾选默认关闭的 [**AI compatibility**（AI 兼容）](user-guide.zh-Hans.md#ai-兼容)，点 **Generate AI token**。仅开启 AI 不会签发受限令牌，也不会发送历史。[兼容的连接器](ai-connector-protocol.zh-Hans.md)（例如 pi-ferry）会收到用户主动提交的内容，也可能将其转发给自己的后端。提示词、回复和返回的文件对其他读者可见。关闭 AI 会隐藏托管时间线，不会抹去历史。请在签发设备上管理或撤销令牌。

[![Web 托管 Agent 时间线中的媒体轮次及连接器返回的文件](images/features/agent-media.png)](images/features/agent-media.png)

在托管时间线中，当支持媒体的连接器在线时，一次 **Send** 将所选原件和可选说明作为一个轮次提交。结果文件由本地演示连接器返回，不是真实模型的输出。

**管理历史：**在侧栏[切换时间线](images/features/timeline-picker.png)。在未筛选的聊天中，[核对时间线名称和消息总数](images/features/clear-history.png)并输入 `Delete all` 才会清空该时间线的记录。若要移除普通命名时间线本身，请在管理窗口选 **Remove timeline** 并输入 `Delete timeline`。Default 和托管的 AI 时间线可以清空，但不能移除或重命名。

## 11. 消息过期、自动清理、标签和通知

这四项新增功能暂无截图；Web、Android 和 iOS 的详细说明见[用户指南](user-guide.zh-Hans.md#发送会过期的消息)。

- **会过期的消息：**输入区 **+** 旁的计时器可为下一次发送设置过期时间，范围为 1 分钟至 365 天。到期后，服务器会为所有设备删除该消息及其文件。
- **自动清理：**在时间线的 ⋮ 菜单中选择时长，并确认所显示的数量。此后该时间线中达到该时长的每条消息，服务器都会为所有设备删除，包括已加星标或标签的消息。
- **标签：**在消息和文件分组的菜单中加标签，之后可通过筛选器或搜索找到。标签要么由所有时间线共享，要么只属于一条时间线；**Copy tags…** 可把名称和颜色带到另一条时间线。删除标签不会删除消息。
- **通知：**除 **Agent replies** 外默认关闭，且在你授予权限之前不会显示。Ferry 不使用推送服务：浏览器只在开着 Ferry 标签页时通知，手机在后台的检查频率取决于 Android 和 iOS。消息预览默认关闭。
