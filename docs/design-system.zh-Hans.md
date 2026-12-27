# Ferry 设计系统

> [English](design-system.md) | 简体中文

**Decided（Max，2026-12-12）**：本文是 Ferry 在 Web、Android 和 iOS 上的视觉层次、调色板及组件构建的权威参考。修改 UI 前先阅读本文，并结合[产品核心](product-core.zh-Hans.md)、[Settings 约定](settings.zh-Hans.md)、[贡献指南](../CONTRIBUTING.zh-Hans.md)和[仓库规则](../AGENTS.zh-Hans.md)。

共同目标是清晰可读的局域网分享工作区：导航、内容、卡片、编辑区和临时操作应容易区分，同时保留现有布局与身份。浅色使用柔和背景和较明亮面板；深色使用多层炭灰。各客户端通过相同的语义角色相连，原生控件、文字缩放和平台行为保持原生。

**Decided（Max，2026-12-12）**：保留现有层次，同时采用更深、更中性的炭灰色、克制的冷色强调，以及两种外观中更安静的边框。Microsoft Teams 只作为表面与强调程度平衡的参考；Ferry 保留自身颜色、布局与身份。选中的导航行使用清晰的整行填充，不添加彩色起始侧条。输入区只有一层外部表面和焦点边界，不在其中再套一个有边框的文字框。iOS 保留系统分组背景（深色下主背景为纯黑）以及开关和菜单选择器取值的系统颜色；强调色只用于操作、链接和选中状态。

## 唯一数值来源

颜色数值保存在下列生产实现中。本文及英文版本中的表格由这些文件生成，不另行维护独立色值表。使用组件时应引用语义角色，不复制十六进制值。必要的平台差异应有命名角色及明确理由。

| 平台 | 定义与使用位置 | 归属 |
| --- | --- | --- |
| Web | [theme.css](../internal/webui/assets/theme.css)、[theme-boot.js](../internal/webui/assets/theme-boot.js)、[app.css](../internal/webui/assets/app.css)、[Settings 样式](../internal/webui/assets/settings.css) | 调色板管理表面与状态，组件样式使用这些角色；启动脚本在应用代码之前解析本机外观。 |
| Android | [FerryTheme.kt](../android/app/src/main/java/com/max1874/ferry/FerryTheme.kt)、[FerryApp.kt](../android/app/src/main/java/com/max1874/ferry/FerryApp.kt)、[消息呈现](../android/app/src/main/java/com/max1874/ferry/MessagePresentation.kt) | 单一生产 provider 提供 Material3 角色及 Ferry 专用表面；预览与测试渲染也使用该 provider。 |
| iOS | [FerryTheme.swift](../ios/Ferry/Ferry/FerryTheme.swift)、[AccentColor](../ios/Ferry/Ferry/Assets.xcassets/AccentColor.colorset/Contents.json)、[消息呈现](../ios/Ferry/Ferry/MessagePresentation.swift) | 自适应 UIKit 颜色桥接到 SwiftUI；局部容器 modifier 保留原生 Form、List、控件与 Liquid Glass。 |

Web 刻意保留启动脚本缺失时的系统深色 CSS 回退，不要求浏览器支持 `light-dark()`。检查器会比较回退与显式 Dark 调色板。启动脚本和初始元数据中的小型颜色对在 CSS 可读取之前执行，必须对应主背景；这些数值也纳入检查。

## 调色板与角色对应

共同表格描述应用自有的不透明表面。iOS 原生菜单和悬停行为不会被强行赋予应用色值；其主背景、面板、内嵌面板和输入框使用系统分组背景而非这些色值，青色强调色是有意的平台差异。大多数 iOS 正文保留原生 `primary` 样式，`primaryText` 用于需要显式颜色的应用自有文字。

<!-- theme-palette:start -->

此区域由生产代码生成；请使用下方命令更新，不要手工复制颜色。

| 角色 | 用途 | 浅色 | 深色 | Web | Android | iOS |
| --- | --- | --- | --- | --- | --- | --- |
| 主背景 | 卡片后方的页面内容 | `#F5F5F7` | `#18191C` | `--base` | `canvas` | 原生／见下文 |
| 导航 | 侧栏与应用框架 | `#EBECEF` | `#131416` | `--navigation` | `navigation` | 原生／见下文 |
| 面板 | 卡片与收到的消息 | `#FFFFFF` | `#222428` | `--raised` | `panel` | 原生／见下文 |
| 内嵌面板 | 嵌套内容、代码与引用块 | `#F8F8FA` | `#1D1F23` | `--soft` | `inset` | 原生／见下文 |
| 输入框 | 应用自有文字输入区 | `#FFFFFF` | `#151619` | `--field` | `input` | 原生／见下文 |
| 浮层 | Web 菜单与 Android 浮层 | `#FFFFFF` | `#2B2D32` | `--menu` | `elevated` | 原生／见下文 |
| 悬停 | 指针悬停与 Android 最高层表面 | `#E2E4E9` | `#34363C` | `--hover` | `hover` | 原生／见下文 |
| 选中 | 配合独立状态指示的选择 | `#CDD7E8` | `#363B49` | `--selected` | `selected` | `selected` |
| 发出的消息 | 当前设备的消息气泡 | `#E9EDF5` | `#292E39` | `--outgoing` | `outgoing` | `outgoing` |
| 分隔线 | 装饰性分隔 | `#DFE1E5` | `#36383D` | `--border` | `divider` | `divider` |
| 控件轮廓 | 必要边界与输入框轮廓 | `#7B8089` | `#7B7F89` | `--control-border` | `outline` | `outline` |
| 主要文字 | 应用自有前景文字 | `#22252B` | `#F1F2F4` | `--text` | `text` | `primaryText` |
| 次要文字 | 元数据、提示与占位文字 | `#535B67` | `#B8BDC7` | `--muted` | `secondaryText` | `secondaryUIColor` |
| 蓝色强调／焦点 | Web 焦点/链接与 Android 主色 | `#0057AD` | `#9DBBEA` | `--focus` | `accent` | 原生／见下文 |
| 错误 | 错误文字与图标 | `#B42318` | `#FFB4AB` | `--error` | `error` | `errorText` |
| 警告 | 警告与离线文字 | `#805000` | `#FFD083` | `--warning` | `warning` | `warningText` |

### Web 专用角色与别名

| Token | 用途 | 浅色 | 深色 |
| --- | --- | --- | --- |
| `--contrast` | 主要填充操作 | `#0a0a0a` | `#f3f3f3` |
| `--on-contrast` | 主要操作上的标签 | `#ffffff` | `#080808` |
| `--danger-fill` | 破坏性填充操作 | `#a3342d` | `#a3342d` |
| `--on-danger` | 破坏性操作上的标签 | `#ffffff` | `#ffffff` |
| `--success` | 正向状态 | `#187745` | `#6fcf97` |
| `--tag-ground` | 标签的不透明底色 | `var(--raised)` | `var(--navigation)` |
| `--tag-tint` | 混入底色的标签语义颜色比例 | `16%` | `30%` |
| `--storage-track` | 存储指示器轨道 | `#e2e3e7` | `#3b3e45` |
| `--composer-shadow` | 输入区的层次阴影 | `rgb(0 0 0 / .08)` | `rgb(0 0 0 / .35)` |
| `--faint` | 次要文字的别名 | `var(--muted)` | `var(--muted)` |
| `--focus-border` | 控件轮廓的别名 | `var(--control-border)` | `var(--control-border)` |
| `--link` | 焦点／强调色的别名 | `var(--focus)` | `var(--focus)` |

### 原生强调色与辅助功能变体

| 角色 | 定义 | 浅色 | 深色 |
| --- | --- | --- | --- |
| Android 蓝色操作的标签 | `onAccent` | `#FFFFFF` | `#072D55` |
| iOS 青色强调色 | `AccentColor asset` | `#006F91` | `#70D8FA` |
| iOS 填充青色操作的标签 | `onAccent` | `#FFFFFF` | `#043544` |
| iOS 增强对比度：次要文字 | `secondaryUIColor` | `#394455` | `#E0E7F1` |
| iOS 增强对比度：控件轮廓 | `outline` | `#4B5B70` | `#B8C7DB` |

### Android 派生颜色

| 角色 | 生产表达式 |
| --- | --- |
| `queue` | `text.copy(alpha = .06f).compositeOver(elevated)` |
| `queueOutline` | `divider` |

### Android Material3 角色对应

| Material3 角色 | 生产表达式 |
| --- | --- |
| `primary` | `accent` |
| `onPrimary` | `onAccent` |
| `primaryContainer` | `selected` |
| `onPrimaryContainer` | `text` |
| `inversePrimary` | `inverse.accent` |
| `secondary` | `secondaryText` |
| `onSecondary` | `input` |
| `secondaryContainer` | `selected` |
| `onSecondaryContainer` | `text` |
| `tertiary` | `accent` |
| `onTertiary` | `onAccent` |
| `tertiaryContainer` | `outgoing` |
| `onTertiaryContainer` | `text` |
| `background` | `canvas` |
| `onBackground` | `text` |
| `surface` | `panel` |
| `onSurface` | `text` |
| `surfaceVariant` | `inset` |
| `onSurfaceVariant` | `secondaryText` |
| `surfaceTint` | `panel` |
| `inverseSurface` | `inverse.panel` |
| `inverseOnSurface` | `inverse.text` |
| `error` | `error` |
| `onError` | `input` |
| `errorContainer` | `error.copy(alpha = .12f).compositeOver(panel)` |
| `onErrorContainer` | `error` |
| `outline` | `outline` |
| `outlineVariant` | `divider` |
| `scrim` | `Color.Black` |
| `surfaceBright` | `elevated` |
| `surfaceDim` | `navigation` |
| `surfaceContainer` | `elevated` |
| `surfaceContainerHigh` | `elevated` |
| `surfaceContainerHighest` | `hover` |
| `surfaceContainerLow` | `inset` |
| `surfaceContainerLowest` | `input` |
| `primaryFixed` | `lightColors.outgoing` |
| `primaryFixedDim` | `lightColors.selected` |
| `onPrimaryFixed` | `lightColors.text` |
| `onPrimaryFixedVariant` | `lightColors.secondaryText` |
| `secondaryFixed` | `lightColors.inset` |
| `secondaryFixedDim` | `lightColors.hover` |
| `onSecondaryFixed` | `lightColors.text` |
| `onSecondaryFixedVariant` | `lightColors.secondaryText` |
| `tertiaryFixed` | `lightColors.outgoing` |
| `tertiaryFixedDim` | `lightColors.selected` |
| `onTertiaryFixed` | `lightColors.text` |
| `onTertiaryFixedVariant` | `lightColors.secondaryText` |

<!-- theme-palette:end -->

## 层次与状态规则

页面使用 canvas，侧栏与应用框架使用 navigation，内容卡片使用 panel，次级内容使用 inset，编辑区使用 field，应用自有临时浮层使用 overlay。发出的消息有独立底色；所属设备仍通过位置和发送者元数据表达。仅仅因为某种颜色更亮或更暗，不能把它用于职责不同的角色。

选中、悬停与焦点是不同状态。选中使用整行填充，配合勾号、强调标签或等效原生指示，并保留正确的辅助功能状态。不得添加彩色起始侧条或内嵌条纹。浅色选中填充必须与导航背景和悬停状态可区分。悬停与键盘焦点保留选中行的底色，焦点另加自己的指示。键盘焦点使用清晰且有足够对比度的指示，并在菜单、输入框、对话框和紧凑布局中保持可见。禁用控件保留原生可用性和辅助功能语义；仅降低透明度不能代替禁用操作。

装饰性边界使用 divider；当边界用于识别输入框或其他必要控件时，使用更强的 control outline。不要为了区分层次给每张卡片添加粗重边框，主要层次由表面颜色承担。避免随意给含文字的背景添加透明叠层；确需透明填充时，须针对实际叠加结果计算对比度。

浅色与深色遵守相同的边框职责：

| 职责 | 共同处理方式 |
| --- | --- |
| 卡片、菜单、分组列表、消息表面与状态/队列容器 | 使用柔和的 divider 角色。表面层级与既有间距建立层次，边框只起装饰作用。 |
| 已有文字或图标可识别的次要操作 | 组件需要边框时使用安静的轮廓，保留标签、原生点击区域和焦点处理。不要把输入框的必要轮廓用于每个按钮。 |
| 独立编辑字段与必要控件边界 | 使用中性的 control-outline 角色。文字、占位提示和可见边界应在实际周围背景上清晰可读。 |
| 焦点 | 使用强调色或原生可访问焦点处理。在现有边界上表示焦点，不移动布局；装饰性分隔线不能替代焦点指示。 |
| 输入区 | 一个消息输入框，**+** 和操作按钮都在里面，没有描边：`elevated` 填充加柔和阴影，深色下上下边缘有一点光。Web 宽布局是一层外部表面。内部编辑器透明且无边框，并保留编辑器实例、选择范围和输入行为。输入框以光标表示焦点，宽布局还在外缘显示焦点。排队的方块直接放在同一层填充上、文字上方，这一排外面没有面板或边框。 |

边框宽度、圆角和内边距仍由各个既有组件负责。弱化边框只调整语义角色或颜色，不能借此缩小点击区域或替换原生控件。错误边框及其说明仍须与焦点可区分。

Android 的队列填充和错误容器由调色板派生，不另设独立常量；不含画面的排队方块使用该填充，并加一条装饰性 divider 细线。Material3 fixed 角色有意保持文档中的浅色组合；inverse 角色使用相反调色板。高度层级采用明确的中性表面。iOS 的次要文字和必要轮廓在 Increase Contrast 下加强。填充操作（`ferryProminentAction`）和未录音时的麦克风控件各自用 `FerryTheme.accent` 着色，显式读取名为 `AccentColor` 的资源，因此全屏呈现中也能得到强调色。容器上不设 tint，开关和菜单选择器的取值保留系统颜色。青色填充操作使用明确的 on-accent 前景，其余原生按钮保留平台标签呈现。应在浅色和深色下验证实际控件；只对资源进行对比度测试，不能证明 tint 已传播或玻璃材质的最终合成效果。

## 组件与复用

共享视觉系统不代表所有元素使用同一种圆角、字号或高度。消息气泡、图标操作、输入框和模态面板职责不同；应在同一职责内保持一致，并保留平台单位：Web 的 CSS 像素、Android 的密度无关与可缩放单位，以及 iOS 配合 Dynamic Type 的点。

新增组件前，先查找已有 primitive 及其语义 class 或 modifier。复用实现，包括标签、焦点行为、禁用状态和回调。新增组件必须说明现有实现无法满足的用户可见差异。不要复制整块样式后再用后续 override 补偿。

| 元素 | Web 入口 | Android 入口 | iOS 入口 |
| --- | --- | --- | --- |
| 按钮与输入框 | [app.css](../internal/webui/assets/app.css) 的既有 primary、secondary、输入及图标控件 | [FerryTheme](../android/app/src/main/java/com/max1874/ferry/FerryTheme.kt) 与 Material3 控件 | 原生按钮/文字输入样式；应用自有编辑及填充操作使用 [ferryInput 和 ferryProminentAction](../ios/Ferry/Ferry/FerryTheme.swift) |
| 导航与选择 | [侧栏和筛选样式](../internal/webui/assets/app.css) | [NavigationMenu.kt](../android/app/src/main/java/com/max1874/ferry/NavigationMenu.kt) | [NavigationMenu.swift](../ios/Ferry/Ferry/NavigationMenu.swift)、`FerryNavigationList` |
| 消息、卡片和元数据 | [app.css](../internal/webui/assets/app.css) 的共享消息 class | [MessagePresentation.kt](../android/app/src/main/java/com/max1874/ferry/MessagePresentation.kt) | [MessagePresentation.swift](../ios/Ferry/Ferry/MessagePresentation.swift) |
| Settings 与分组列表 | [settings-layout.css](../internal/webui/assets/settings-layout.css)、[settings.css](../internal/webui/assets/settings.css) | [FerryComponents.kt](../android/app/src/main/java/com/max1874/ferry/FerryComponents.kt)、[DeviceSettings.kt](../android/app/src/main/java/com/max1874/ferry/DeviceSettings.kt) | [SettingsView.swift](../ios/Ferry/Ferry/SettingsView.swift)、`FerryForm` 与 `ferryRows` |
| 菜单和确认 | 既有消息/导航菜单 class；[确认约定](web-dialogs.zh-Hans.md) | 使用 Ferry 角色的原生 Material3 菜单/对话框 | 原生菜单/alert；应用自有 Form 使用共享容器 modifier |
| 输入区和发送队列 | [composer-layout.js](../internal/webui/assets/composer-layout.js) 与共享 CSS 角色 | [FerryApp.kt](../android/app/src/main/java/com/max1874/ferry/FerryApp.kt)、稳定的原生编辑器 | [TimelineView.swift](../ios/Ferry/Ferry/TimelineView.swift)、[MessageInput.swift](../ios/Ferry/Ferry/MessageInput.swift) |
| 标签和状态标识 | [tags.js](../internal/webui/assets/tags.js) 与语义标签 CSS | [Tags.kt](../android/app/src/main/java/com/max1874/ferry/Tags.kt) | [TagsView.swift](../ios/Ferry/Ferry/TagsView.swift) |

应用自有文字通过既有平台文字样式区分正文、标题和元数据。保留字体缩放、换行及消息字号偏好。iOS 上文字随系统字号放大，最大到辅助功能字号的第二档，约为默认的两倍（`ferryTextLimit`）；系统设得更大时仍按这一档显示。不要固定高度而截断翻译或大号文字，不要把触摸目标缩到图标绘制范围，也不要仅为跨平台像素一致而把原生选择器换成自定义列表。

在 iPhone、Android 和较窄的 Web 输入区，这一行就是一个输入框：**+**、文字，然后是麦克风或 Send。打开键盘时控件不换位置。普通的空输入框没有提示文字，Web 宽布局也一样；引用回复、Agent 时间线和文件说明才有（[输入区布局](composer-layout.zh-Hans.md#这一行)）。设了到期时间后，紧跟 **+** 用次要文字颜色显示短时长。Send 是对比色的圆形。点击背景和结束编辑会真正移除焦点，不改变草稿。Web 宽布局保留原有控件和可见 Send。

遵循已有[输入区约定](composer-layout.zh-Hans.md)：宽度或字号改变时保留同一个编辑器、草稿、焦点和选择。主题变化只重新组合或绘制现有视图，不重建输入、重置输入法组合区或替换导航状态。菜单和对话框保留动作顺序、取消/默认焦点、键盘行为及屏幕阅读器名称。

### 时间显示控件

将 **Time display** 放在 Profile & appearance 内的 Appearance 后，保留现有分组表面。本机复选框/开关开启后才显示 **Device time zone**，否则跟随当前系统时区显示。在控件旁标明浏览器或安装范围。Web 使用现有 Settings 选择器和复选框行，Android 使用共享复选框及原生对话框/列表，iOS 使用原生 Form 行、Toggle 和可搜索选择视图。两种主题均保留标准焦点、选中、禁用、错误、文字换行及触摸目标行为。

不新增时区专用调色板值、边框或字体。时间元数据保留既有角色；更改显示时区只更新文字及辅助功能描述，不替换编辑器或行。简短 UTC 提示、本机范围与回退规则见[时间显示](time-display.zh-Hans.md)。

### 结果操作与选择

收藏、搜索及标签或类型筛选复用已有的消息菜单与选择控件，包括语义颜色、尺寸、上下文手势及无障碍标签。保留 Copy、Reply、Forward、Favorite、Tags、Edit 的相对顺序，将 Select messages 放在 Delete 之前，破坏性操作放在最后。结果视图拥有自己的行身份和选择；共享组件不等于与隐藏聊天行共享操作范围。

Web 的 [message-results.js](../internal/webui/assets/message-results.js) 复用聊天操作构建器及 [selection-actions.js](../internal/webui/assets/selection-actions.js)。一个工具栏跟随当前页面标题栏，输入框隐藏时反馈仍然可见。Android 使用 [SelectionActions.kt](../android/app/src/main/java/com/max1874/ferry/SelectionActions.kt) 及已有消息组件；iOS 使用 [MessageSelection.swift](../ios/Ferry/Ferry/MessageSelection.swift) 与 [SelectionActionsMenu.swift](../ios/Ferry/Ferry/SelectionActionsMenu.swift)。所有权及结果变化规则见[已选消息操作](message-selection.zh-Hans.md#结果视图)。在窄屏及两种主题下验证菜单和选择，并保持已批准的表面角色。

### 移动端导航中的应用名称

**Decided（Max，2026-12-12）**：在原生应用中，名称 **FerryDrop** 放在已展开的导航菜单中，不再重复显示于时间线页头。Android 使用本地化的应用名称资源作为可供辅助技术识别的抽屉标题，时间线工具栏保留原有操作。iOS 保留菜单标题，并在所有宽度下移除重复的时间线标题，避免旋转手机或扩大窗口后再次出现。Settings、Search、编辑器等上下文标题，以及首次使用时的品牌信息，继续保持清晰可见。

Web 在展开的侧栏中保留现有 **Ferry** 名称。紧凑图标栏隐藏品牌，打开导航抽屉后才显示；不要在会话工具栏重复添加品牌，也不要为了匹配原生商店名称而重命名 Web 应用。保留菜单开关的辅助功能名称与展开状态；打开或关闭移动端抽屉时，不改变草稿、焦点、选择或桌面侧栏偏好。

### iPhone Duo

**建议（Claude，2026-12-24）**：界面随窗口改变大小，不为某台设备单独排版。系统留给 App 处理的两件事由 [Fold.swift](../ios/Ferry/Ferry/Fold.swift) 负责：

- 系统把工具栏竖放在侧边时，聊天页的操作除标题外还带图标；只有标题的项目会留在横向工具栏里，占用消息的高度。横向工具栏仍显示文字。
- 设备半开时，收到的消息留在竖向折痕之前，发出的消息、输入栏、表单和居中内容留在折痕之后。滚动的文字可以跨过横向折痕。

iOS 27.1 的接口放在编译器版本判断之内，因此 Xcode 26 仍能在不含这些接口的情况下编译本 App。

### 按职责划分的组件约定

下列定义负责当前尺寸；新增同类组件时使用命名 token 或 primitive。修改约定时，同时更新本节的两种语言版本。

| Web 类别 | [app.css](../internal/webui/assets/app.css) 中的约定 |
| --- | --- |
| 工具栏与次要控件 | `--control-height` 为 38 px，`--control-radius` 为 999 px；timeline 与 Manage 使用 `--control-size`（40 px）。主要操作保留独立的 48 px 高度与 24 px 圆角。 |
| 菜单面板 | 消息操作、Filters、More 与 Expiry 共享面板角色、`--menu-radius`（12 px）、`--menu-padding`（5 px）、边框及阴影。需要间隔的列表使用 `--menu-gap`（2 px）。 |
| 菜单行与状态 | 语义选择器组负责布局、`--menu-item-height`（36 px）、圆角（7 px）、纵向/横向内边距（6/10 px）、`--control-text-size`（14 px）、悬停和焦点。Filters 为选中标记保留 8 px 起始间距。Tags 复用行样式。 |
| 触摸与不可用状态 | 粗指针布局通过 `--touch-target-size`（44 px）设置控件/菜单最小值。`--disabled-opacity`（.55）必须伴随真实禁用语义。选择操作保留 44 px 目标。 |
| 有意区分的形状与文字 | Connect/Access 卡片圆角为 22 px，Settings 分组为 16 px，对话框为 18 px，照片编辑为 20 px。两行附件菜单保留独立的 18 px 形状。消息字号偏好仍为 13/15/19 px；Comfortable/Compact 间距仍属于消息呈现。 |

新增同类动作时扩展已有菜单选择器组，不要在另一张样式表复制完整规则。附件菜单与命令网格保留各自构成。导航沿用侧栏和 Settings 锚点，不增加另一种 tab primitive。

| Android primitive | [FerryComponents.kt](../android/app/src/main/java/com/max1874/ferry/FerryComponents.kt) 中的约定 |
| --- | --- |
| `CheckOption` / `RadioOption` | 至少 48 dp 高，控件与标签相隔 12 dp；单一可选择/切换行负责动作及辅助功能角色，内部控件不增加第二个回调。 |
| `FerryOutlinedButton` | 保留原生 `OutlinedButton` 的形状、尺寸、文字、涟漪及可用性；共享 1 dp 边框静止时使用 divider，键盘焦点时使用 accent。主题变化保留同一交互源。 |
| `FerryChoiceMenuItem` | 原生菜单项使用整行选中填充、一个勾号和 selected 语义。调用方保留标签及可选起始图标；装饰性勾号不增加重复朗读。 |
| `SettingsChoice` | 全宽行、带权重的标签、`FerryOutlinedButton` 及包含共享选项的原生 `DropdownMenu`。调用方提供取值、标签、可用状态及一次选择回调。 |
| `SectionCard` | 全宽原生 `OutlinedCard`，16 dp 内容内边距与 10 dp 纵向间隔。紧凑内容示例保留独立比例。 |
| `ManagementRow` | 设备/标签行共享 56 dp 最小高度、12 dp 间隔与居中对齐；标签、操作和语义由调用方负责。 |
| `FerryDialogSurface` | 原生 large 形状与 elevated 表面，配套 on-surface 内容。各编辑器负责宽度、内边距及关闭行为；标准确认仍使用 `AlertDialog`。 |
| `FerryPageDialog` | 覆盖在时间线上的整页（Settings、Devices、Tags、Search history、Change server）。画布颜色铺满窗口，包括系统栏后方；系统栏图标跟随 App 外观；内容留在安全区内。 |
| `FerryViewerDialog` | 全屏看图：黑色画布铺到系统栏后方，控件在两种外观下都用深色调色板。 |

`FerryTheme` 显式提供 Material3 文字与形状角色。菜单和对话框使用映射后的 elevated 容器角色。外观示例复用真实消息气泡的形状与颜色，同时保留刻意缩小的内容内边距。

| iOS 类别 | 共享约定 |
| --- | --- |
| 填充操作 | `ferryProminentAction()` 负责原生 `glassProminent` 及 on-accent 前景。Connect 保留 large 控件，Unlock 保留原生尺寸；输入区的 Send 见下文；其他场景沿用原生 glass、borderless 或 bordered 按钮。 |
| 应用自有编辑区 | 独立编辑器通过 `ferryInput()` 使用 12 pt 圆角与 1 pt 必要轮廓。输入区不再嵌套这层有边框的表面：透明的 `UITextView` 在玻璃输入框内保留横向 4 pt、纵向 13.5 pt 文字内边距及最多五行。原生 Form 字段保持原生。 |
| 输入框 | 输入框使用 `.regular` 玻璃和 24 pt 圆角，单行高 48 pt，**+** 在开头占 48 pt 的位置。`ComposerActionStyle` 为末端的麦克风和 Send 提供同样的 48 pt 位置；Send 在其中绘制 36 pt 的圆形，用 label 颜色，箭头用系统背景色。使用固定的 `UIColor` 角色让圆形保持实色：层级式的 `.primary` 在玻璃上会变灰。 |
| 排队方块 | `QueuedFileTile` 是 132 pt 见方、20 pt 圆角的方块，随字号增大，最大 200 pt。移除按钮在 44 pt 点击区域内绘制 24 pt 圆片；画面之上的圆片、时长和进度环都垫有深色底，在任何照片上都能看清。 |
| Form、List 与导航 | `FerryForm`、`FerryNavigationList`、`ferryRows` 和 `ferryScreen` 负责应用表面；原生 Section、行尺寸、Picker/Toggle 行为及工具栏材质仍由系统控制。 |
| 消息与输入区构成 | `MessageBubble` 保留 20 pt 圆角、发送方一侧 6 pt 圆角、14 × 9 pt 内容内边距及另一侧 44 pt 留白。Timeline/history 保留 760 pt 阅读宽度上限与 18 pt 侧边距。输入区两侧边距为 16 pt。 |
| 文字、嵌套卡片与目标 | 消息字号使用原生 subheadline/body/title3，元数据/辅助文字使用 caption 与 footnote，标签使用 caption2。文件/链接/代码/引用卡片分别保留 18/12/8/10 pt 圆角。个人资料/存储点击区域至少 44 pt。 |

这些按场景区分的 iOS 尺寸属于[消息呈现](../ios/Ferry/Ferry/MessagePresentation.swift)、[输入区](../ios/Ferry/Ferry/TimelineView.swift)和上方链接的组件源码。保留 Dynamic Type 与原生最小值，不要从此表抽取通用圆角或按钮高度。

输入框的玻璃使用 `.regular`，不用 `.interactive()`：它是表面而不是控件，附件菜单会在它上方展开。使用可交互玻璃时，启动后压在输入区上方的菜单项常常收不到第一次点击，`+` → Photos 要点好几下（Observed 2026-12-19，iOS 26 模拟器：10 次首次点击丢失 5 次，改用 `.regular` 后 0 次）。[Apple 的 Liquid Glass 指南](https://developer.apple.com/documentation/swiftui/applying-liquid-glass-to-custom-views)要求外观 modifier 放在玻璃效果之前，因为玻璃效果会捕获这些内容并交给容器渲染。切换主题后应检查整个输入区子树：玻璃输入框、透明编辑器的文字、Send 圆形，以及获得焦点时的键盘，并覆盖有待发文件／编辑器禁用的状态。除画布与 token 对比度外，也要验证这些后代的实际外观。由共享组合统一管理外观，使编辑器、操作按钮和键盘一起适应主题。

### 构建示例

Web 在既有组件规则中引用命名角色，不再声明另一套调色板：

```css
/* 放在既有应用自有输入框 class 中。 */
background: var(--field);
color: var(--text);
border-color: var(--control-border);
```

Android 使用生产主题与 Material3 组件；应用专用表面来自 `LocalFerryColors`：

```kotlin
FerryTheme(darkTheme = dark) {
    Surface(color = LocalFerryColors.current.panel) {
        Text("Example", color = MaterialTheme.colorScheme.onSurface)
    }
}
```

iOS 通过共享容器保留原生行及 Section 行为，应用自有输入区复用表面样式：

```swift
FerryForm {
    Section("Example") {
        TextField("Name", text: $name)
    }
}
TextEditor(text: $draft)
    .scrollContentBackground(.hidden)
    .ferryInput()
Button("Save", action: save)
    .ferryProminentAction()
    .disabled(isSaving)
```

以上是使用示例，不是新增组件定义或另一套数值。呈现实际消息时，应复用消息气泡，而不是从通用 panel 重新搭建。

## 有意保留的例外

图片查看器在两种主题中均保留深色媒体背景，图片像素绝不重新着色。其中的按钮是圆形。**已决定（Max，2026-12-27）**：iPhone 使用系统玻璃（`.buttonStyle(.glass)` 加圆形边框），大小 44 点；Android 没有系统玻璃，使用 40 dp 的实心圆，触摸区域 48 dp，颜色是其主题文件中的 `viewerControl` 与 `viewerControlPressed`。照片上的提示文字在两端都用同一种实心灰底（iOS 为 `viewerNote`），使文字在任何照片上都清楚。二维码保持不透明白底，播放条保持已有蓝白配色。标签颜色保留语义及原生色表；Web 和 Android 标签将颜色混入稳定的不透明底色，避免父表面悄悄改变对比度。iOS 标签在色相着色背景上保留原生 primary 文字。服务器存储、连接器与录制状态保留各自含义。

原生菜单、权限提示、系统选择器、键盘及辅助功能材质由平台负责。不要新增全局 UIKit 外观覆盖，也不要为消除这些差异而替换原生控件。应在真实内容之上检查玻璃和其他半透明表面；不透明色值表不能证明叠加后的呈现。

## 对比度与验证

以 [WCAG 2.2 文字对比度标准](https://www.w3.org/WAI/WCAG22/Understanding/contrast-minimum.html)和[非文字对比度标准](https://www.w3.org/WAI/WCAG22/Understanding/non-text-contrast.html)作为应用自定义 UI 的检查目标。普通启用文字，包括元数据和占位文字，与实际背景至少达到 **4.5:1**；符合条件的大号文字为 **3:1**。必要控件边界、状态标记和自定义焦点指示与相邻颜色至少达到 **3:1**。装饰性分隔和不可用控件要求不同，不要与必要边界混为一谈。

比较未经四舍五入的值，低于阈值不能经取整后算通过。测量前解析继承色、透明度、背景层和状态。源码层面的一个比值不能证明全部文字、原生材质或辅助功能行为合格。

视觉变更需检查 Light/Dark、手动外观覆盖相反系统设置、System 跟随系统、启动/重新打开、偏好持久化与 Web 标签页同步。覆盖典型焦点、悬停、选中、禁用及错误状态，窄屏/粗指针和大号文字。保留草稿、选择、队列与编辑器生命周期。共享 primitive 或布局机制改变时，增加或运行相应行为测试。

浏览器颜色测量须等待实际调色板及绘制完成，不能只看到 `data-theme` 属性变化。将目标标签页置于前台，先断言预期表面颜色，再测量文字、悬停、焦点或透明度叠加。

PR 的 Before/After 图集应以基础仓库中明确标识的 commit 为 Before，并用相同的合成内容、主题、视口和状态与提议的实现比较。提议中的中间版本不是 upstream 基线；内部细化比较必须另行标识。覆盖选中导航、选中菜单的悬停/焦点状态、装饰性卡片边界，以及获得焦点和未获焦点的输入区。仅在明确源代码树或未受影响的行为时复用旧证据，不能把旧运行改标成之后 commit 的测试。

使用相关实现的真实合成数据截图，明确区分浏览器、Android 测试渲染器、模拟器和真机。静态调色板、Robolectric 截图及模拟器运行均不代表真机验收。公开截图不得包含个人参考图、凭据或用户数据。

## 更新参考

1. 修改所属生产 token 或组件 primitive。优先复用语义角色，只有职责不同时才增加角色。
2. 运行 `node scripts/check-theme-palette.cjs --write`，刷新两种语言的生成表格；该命令检查共享角色对应、Web CSS 回退、启动颜色、原生变体及 Material3 映射。
3. 审查生成 diff，并为有意的语义或平台差异更新说明、组件惯例及两种译文。检查器读取刻意保持简单的源码格式；格式改变时更新读取器，不要弱化检查。
4. 运行 `node scripts/check-theme-palette.cjs` 和 `node --test scripts/theme-palette.test.cjs`。后者已被现有 Web CI 的测试 glob 包含。运行受影响平台的检查，并查看相关前后状态。
5. 保持 [README](../README.zh-Hans.md)、[贡献指南](../CONTRIBUTING.zh-Hans.md)、[AGENTS](../AGENTS.zh-Hans.md)与源定义中的引用指向本文；不要在其他文档维护竞争性调色板。

生成检查验证的是源码与文档一致性，不是视觉质量。最终证据应放在变更的验证记录及 PR 中，注明确切源码和仍需真机验证的边界。
