# iOS 与 Android 应用的图片粘贴

> [English](native-image-paste.md) | 简体中文

> **版本区别：**v1.0.5 已支持主动粘贴图片，输入区一次只容纳一个附件。下文的测试是最初实现时的记录。当前源码中，粘贴只准备文件，不生成时间线消息。iOS 可把图片追加到队列，Android 只在队列为空时接收一份图片快照。只有点发送才会发布。Android 可粘贴最大 16 MiB 的图片；iOS 源码设定的粘贴上限为 64 MiB（仅做过源码审查）。更大的图片请从文件选择器添加，每个文件最大 512 MiB。

## 问题

- **Observed（Max，2026-10-11，FerryDrop build 4）**：在 iPhone 上复制的截图粘贴不进 FerryDrop 的消息框。图片粘贴此前只有 Web 端做了（2026-09-01，`web-attachment-picker.md`），那次任务的范围排除了原生应用；这是一次任务的边界，不是产品决定。
- **Decided（Max，2026-10-11）**：粘贴图片是基本能力，iOS、Android、Web 都要支持。
- 当时的验收标准（使用可预览的测试图片）：系统剪贴板里只有一张图片时，在消息框里用系统的「粘贴」，它会成为输入区唯一的附件；发送后得到一条各端都能预览的图片消息；粘贴文字仍然是文字。

## 旧输入框为什么做不到

- iOS：SwiftUI `TextField` 绑定的是 `String`。剪贴板里只有图片时，粘贴什么也不会插入（2026-10-11 在模拟器上用 build 4 复现）。
- Android：Compose 的 `contentReceiver` 只对 `TextFieldState` 版输入框生效，按值绑定的 `OutlinedTextField` 收不到非文本内容。
- iOS 上传一律写 `Content-Type: application/octet-stream`。服务端使用该部分规范化后的媒体类型，旧的通用类型使照片也显示为文件卡片。现在选取的文档在扩展名已知时使用对应的 MIME 类型；`image/*` 是预览的必要而非充分条件。当前三端的内联图片预览上限都是 8 MiB，保存原文件不要求能预览。

## 机制

- iOS：消息框改为 `UITextView`（`MessageInput.swift`）。`paste(_:)` 从剪贴板取第一张图片；PNG、JPEG、GIF、WebP 保留原字节，其他格式（HEIC、TIFF）有透明通道时重新编码为 PNG，否则为 JPEG。字节放在选择项里（`SelectedFile.Contents.pasted`），因为没有文件承载它们。`canPerformAction` 用 `hasImages` 判断是否提供「粘贴」；图片字节在 `paste(_:)` 内读取，不做定时轮询。64 MiB 上限针对最终编码的数据，不代表解码或转码时的峰值内存。
- Android：`86ded73` 使用带 `contentReceiver` 的 `TextFieldState` 输入框。当前 `MessageInput.kt` 在 Compose 中嵌入原生 `EditText`（`PasteEditor`）。粘贴和接收剪贴内容的处理优先取第一个 `content://` 图片 URI，忽略附带文字。`FerryViewModel.pasteContent` 在准备阶段、授权仍可用时调用 `ContentStore.snapshot`，检查报告的大小并逐块统计实际字节，将快照保存在 `SelectedContent` 中，发送时无需重新打开剪贴板 URI。有文件排队时输入框不可编辑。
- 两端最初沿用单个 64 MiB 附件位。现在都通过普通文件队列发送，粘贴不会发布消息，也不会清掉已有文字草稿。

## 验证中遇到的坑

- Xcode 27 的 Device Hub 在使用其粘贴菜单时会把 Mac 剪贴板复制进模拟器，覆盖用 `simctl` 放进去的内容。图片必须在按下「粘贴」前一刻放进模拟器剪贴板。
- Android 模拟器里的 Chrome 对注入的触摸不弹长按菜单，系统分享面板也没有「复制」，所以 Android 的验证用一个一次性的辅助应用，通过它自己的 ContentProvider 把 `content://` 图片放进剪贴板，与截图工具的做法相同。

## 原始验收记录（`86ded73`，2026-10-11 至 10-12）

- iOS 模拟器，iOS 26.5，本地 Server：剪贴板里只有 `public.png` 时，「粘贴」得到附件 `image.png 438 KB`；发送后存为 `file|image.png|image/png|438423`（与原图字节数一致），时间线和 Web 端都显示为图片预览。同样步骤下 build 4 什么也没有得到。粘贴六行文字后输入框长到五行，之后滚动。
- Android 模拟器（API 37）：在图片剪贴内容上「粘贴」得到 `Screenshot_20261011.png 428.1 KB`；随后把剪贴板换成文字，发送仍存为 `image/png`、438423 字节，并在时间线中预览。粘贴文字并发送后，文字已存储，输入框清空。
- 按审查意见修正后（2026-10-12）两个应用重新构建，再走一遍图片粘贴 → 发送：iOS 存为第 2 条消息，Android 存为第 3 条，都是 `image/png`、438423 字节。当时的 iOS 构建在移除或发送附件前禁用输入框；当前 iOS 源码不会仅因队列非空而禁用输入框。
- 这里没有验证：剪贴板里只有图片时，iOS Safari 是否会在 Web 应用的 `<textarea>` 里提供「粘贴」。上述模拟器结果不能回答这个问题。
