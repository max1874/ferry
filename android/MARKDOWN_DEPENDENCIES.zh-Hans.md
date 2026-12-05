# Android Markdown 依赖

> [English](MARKDOWN_DEPENDENCIES.md) | 简体中文

**Decided（Xalalau，2026-12-05）**：已发布消息采用 CommonMark，并支持 GitHub 风格的表格、删除线、任务列表和自动链接。Android 使用 [commonmark-java 0.33.0](https://github.com/commonmark/commonmark-java/tree/commonmark-parent-0.33.0) 解析语法，再通过现有 Compose 界面呈现语法树。Android 和 Compose 没有内置 CommonMark/GFM 解析器；使用按规范维护的解析器可以避免另创正则表达式方言，也不需要 WebView。

直接依赖为 `org.commonmark:commonmark`、`commonmark-ext-autolink`、`commonmark-ext-gfm-strikethrough`、`commonmark-ext-gfm-tables` 和 `commonmark-ext-task-list-items`，版本均固定为 `0.33.0`。自动链接扩展还依赖 `org.nibor.autolink:autolink:0.12.0`。CommonMark 的 Android 最低版本为 API 24；Ferry 仍使用 API 26。这些库仅在本地解析，不联网、不加载图片，也不提供 HTML 执行环境。

原生渲染器控制可打开的 HTTP(S) 目标，并保留 Ferry 现有的预览准入规则。编辑、复制、转发、字面搜索和紧凑引用仍使用原始消息。跨平台显示约定及边界属于功能文档，不依赖这些库的 HTML 渲染器。

## 许可证分发

完整许可证通过 raw 资源包含在 APK 中：

- commonmark-java 及其扩展：BSD 2-Clause，[commonmark_java_license.txt](app/src/main/res/raw/commonmark_java_license.txt)。
- autolink-java：MIT，[autolink_java_license.txt](app/src/main/res/raw/autolink_java_license.txt)。

Ferry 不复制第三方解析器源码；Gradle 获取版本固定的 Maven 构件。
