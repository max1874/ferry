# iOS 与 Android 应用的图片粘贴

> [English](native-image-paste.md) | 简体中文

## 问题

- **Observed（Max，2026-10-11，FerryDrop build 4）**：在 iPhone 上复制的截图粘贴不进 FerryDrop 的消息框。图片粘贴此前只有 Web 端做了（2026-09-01，`web-attachment-picker.md`），那次任务的范围排除了原生应用；这是一次任务的边界，不是产品决定。
- **Decided（Max，2026-10-11）**：粘贴图片是基本能力，iOS、Android、Web 都要支持。
- 完成的标准：系统剪贴板里只有一张图片时，在消息框里用系统的「粘贴」，它会成为输入区唯一的附件；发送后得到一条各端都能预览的图片消息；粘贴文字仍然是文字。
- **Decided（Max，2026-12-08）**：超过 [Maximum image size](image-size.zh-Hans.md) 的粘贴照片和其他照片一样，以文件卡片送达，保留原始字节。

## 旧输入框为什么做不到

- iOS：SwiftUI `TextField` 绑定的是 `String`。剪贴板里只有图片时，粘贴什么也不会插入（2026-10-11 在模拟器上用 build 4 复现）。
- Android：Compose 的 `contentReceiver` 只对 `TextFieldState` 版输入框生效，按值绑定的 `OutlinedTextField` 收不到非文本内容。
- iOS 上传一律写 `Content-Type: application/octet-stream`。Server 把这一段的 Content-Type 原样存为消息的媒体类型，各端只预览 `image/*`，所以连 iOS 选取的照片到了别的设备上也只是文件卡片。现在选取的文件按文件扩展名发送对应类型。

## 当前机制

- iOS 使用 UITextView（MessageInput.swift），只在用户明确执行「粘贴」时读取图片内容。优先请求图片项目提供者的文件表示，在提供者回调结束前复制到自己持有的私有磁盘文件。PNG、JPEG、GIF、WebP、HEIC 和 HEIF 保留所提供的字节和 MIME（与「照片」一样，HEIC 和 HEIF 由 Server 为浏览器渲染）；如果只提供这类编码数据，就暂存到磁盘。TIFF 或应用私有类型等其他格式重新编码，有透明通道用 PNG，否则用 JPEG，保证各端都能预览。若来源只有 UIImage，则不存在可保留的原编码文件，继续使用一次 PNG/JPEG 编码回退。
- Android 使用带 contentReceiver 的 TextFieldState OutlinedTextField。第一个图片 content URI 交给 FerryViewModel.pasteContent，在临时读取授权有效期间立即创建 diskSnapshot。之后替换剪贴板不会使已排队的副本失效。与图片一起到来的文字会被丢弃，与 Web 一致。原来的 16 MiB 内存剪贴板上限不再拒绝本来可以上传的图片。
- 粘贴图片加入现有的有序文件队列；粘贴不发送，也不清空文字草稿。普通 Maximum file size 决定是否可以接收；独立的 [Maximum image size](image-size.zh-Hans.md) 按每个已确认的新上传分类为照片或普通文件，并保留字节/名称/MIME。只有超过图片阈值的照片计入批次结束提示。部分重试不会重复计算已经确认的原始选择项。
- 移除或丢弃队列项时释放私有副本；取消会废弃待完成的提供者回调及部分副本。原生传输仍仅在前台运行。iOS Photos 菜单请求系统当前表示形式；Photos 和剪贴板提供者都不保证可以读取图库的原始资产，因此 Ferry 保留实际收到的表示，而不承诺无法做到的原始字节相同。
- iOS 的 **+** 菜单通过 **Photos**（多张照片和视频）或 **Files**（多个文件）填充同一队列。见[产品核心](product-core.zh-Hans.md#产品原则)和[大文件边界](large-files.zh-Hans.md)。

## 把图片复制出去

- **Decided（Max，2026-12-26）**：图片菜单的第一项是 **Copy image**，文件组菜单的第一项是 **Copy *n* images**，复制该组当前显示的成员里的图片：最多 20 张，合计不超过 128 MiB。
- 每张图片在剪贴板里各占一项，和系统相册复制多张照片的方式相同。一次粘贴取几张由接收的 App 决定；Ferry 自己的输入框取第一张。
- PNG、JPEG 和 GIF 保留原字节，Android 上 WebP 也保留。HEIC 等很多 App 不接受的格式会转成 JPEG；在 iPhone 上，带透明通道的转成 PNG。Android 上转换后的图片长边不超过 4096 像素；Android 9 之前无法转换 HEIC。
- 先读完所有图片，再一次写入剪贴板。离开 Ferry、锁定、断开连接或切换时间线都会停止复制，剪贴板保持原样：晚到的写入可能盖掉之后在别的 App 里复制的内容。同样的原因，图片加载期间如果又复制了别的内容（在 Ferry 或其他 App 里），这次复制就不再写入；在 Android 上，焦点在另一个窗口时也不写入。
- iPhone 的剪贴板直接存放图片字节。Android 的剪贴板存放的是 `content://` 地址，所以复制的图片留在私有缓存的 `copied-images/` 里，由一个只有粘贴方可以读取的 provider 提供。它们必须在 Ferry 进程结束和锁定之后仍然可用，因此只在下一次复制时被替换，或在移除这个连接时删除。

下面带日期的验收记录描述最初的粘贴功能，不代表已验证这些后续图片策略或磁盘快照改动。

## 验证中遇到的坑

- **实测（2026-12-26）**：模拟器里的 App 复制的内容，Device Hub 也会送到 Mac 剪贴板，盖掉原来的内容。验证复制时，用一个写入具名 `UIPasteboard` 的构建。
- Xcode 27 的 Device Hub 在使用其粘贴菜单时会把 Mac 剪贴板复制进模拟器，覆盖用 `simctl` 放进去的内容。图片必须在按下「粘贴」前一刻放进模拟器剪贴板。
- Android 模拟器里的 Chrome 对注入的触摸不弹长按菜单，系统分享面板也没有「复制」，所以 Android 的验证用一个一次性的辅助应用，通过它自己的 ContentProvider 把 `content://` 图片放进剪贴板，与截图工具的做法相同。

## 验收（2026-10-11）

- iOS 模拟器，iOS 26.5，本地 Server：剪贴板里只有 `public.png` 时，「粘贴」得到附件 `image.png 438 KB`；发送后存为 `file|image.png|image/png|438423`（与原图字节数一致），时间线和 Web 端都显示为图片预览。同样步骤下 build 4 什么也没有得到。粘贴六行文字后输入框长到五行，之后滚动。
- Android 模拟器（API 37）：在图片剪贴内容上「粘贴」得到 `Screenshot_20261011.png 428.1 KB`；随后把剪贴板换成文字，发送仍存为 `image/png`、438423 字节，并在时间线中预览。粘贴文字并发送后，文字已存储，输入框清空。
- 按审查意见修正后（2026-10-12）两个应用重新构建，再走一遍图片粘贴 → 发送：iOS 存为第 2 条消息，Android 存为第 3 条，都是 `image/png`、438423 字节。iOS 在选中附件期间输入框对外报告为不可用，移除或发送后恢复可编辑。
- 这里没有验证：剪贴板里只有图片时，iOS Safari 是否会在 Web 应用的 `<textarea>` 里提供「粘贴」。由 Max 在手机上确认。
