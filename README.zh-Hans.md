<p align="center">
  <img alt="Go 1.26" src="https://img.shields.io/badge/Go-1.26-00ADD8?logo=go&amp;logoColor=white">
  <img alt="iOS 26+" src="https://img.shields.io/badge/iOS-26%2B-111827?logo=apple">
  <img alt="Android 8+" src="https://img.shields.io/badge/Android-8%2B-3DDC84?logo=android&amp;logoColor=white">
  <img alt="MIT 许可证" src="https://img.shields.io/badge/license-MIT-22c55e">
  <img alt="无需云账号" src="https://img.shields.io/badge/cloud%20account-none-06b6d4">
</p>

# Ferry

[English](README.md) · [快速开始](#快速开始) · [功能](#功能) · [排错](#排错)

Ferry 是自己设备之间的共享聊天工具，运行在**可信私网**中。通过浏览器发送文字、链接和文件，历史记录与原文件保存在自己的服务器上。无需云账号，也不会自动监视剪贴板。

**在一块屏幕上发送，在另一块屏幕上继续。**

[![Ferry Web 演示从浅色切换到深色：照片、文件、标签、搜索、编辑、转发与时间线通知](docs/demo.en.gif)](docs/demo.en.gif)

在浅色与深色主题中，展示照片、文件和共享时间线。

录自[集成分支 c971627](https://github.com/Xalalau/ferry/commit/c97162793159664086475c2bcf2a6167116a7b25)。部分演示功能由单独的拉取请求提出，本展示更新不包含这些功能；详见[截图范围](docs/readme-showcase.zh-Hans.md)。

**[开始使用 Web 应用](#快速开始)** · [获取原生应用](#原生-app)

<details>
<summary><strong>查看桌面、手机布局和浅色主题</strong></summary>

[![桌面上的 Ferry 深色主题](docs/images/features/showcase-desktop-dark.png)](docs/images/features/showcase-desktop-dark.png)

<p align="center">
  <a href="docs/images/features/showcase-narrow-dark.png"><img src="docs/images/features/showcase-narrow-dark.png" width="280" alt="手机尺寸屏幕上的 Ferry 深色主题"></a>
  <a href="docs/images/features/showcase-narrow-light.png"><img src="docs/images/features/showcase-narrow-light.png" width="280" alt="手机尺寸屏幕上的同一共享时间线，使用浅色主题"></a>
</p>

[![桌面上的 Ferry 浅色主题](docs/images/features/showcase-desktop-light.png)](docs/images/features/showcase-desktop-light.png)

使用示例数据的 Web 截图；窄屏布局也是 Web 应用。湖泊照片来自 Georgia Dixon 的 [“Mountains by the lake”](https://commons.wikimedia.org/wiki/File:Mountains_by_the_lake_(Unsplash).jpg)，采用 CC0 授权。

</details>

[观看 Web 演示（英文界面）](docs/demo.en.gif) · [试用交互演示](https://max1874.com/ferry/) · [浏览功能图解](docs/whats-new.zh-Hans.md)

## 功能

- **在设备之间传递。** 分享文字和链接，编辑、回复或批量删除消息。
- **发送文件。** 发送前检查照片和文件，浏览图片并播放支持的媒体；下载保留 Ferry 收到的原始字节。
- **找回所需内容。** 用搜索、收藏、标签、筛选和共享时间线整理历史。
- **按喜好调整。** 共享个人资料、本机主题、[本机显示时区](docs/time-display.zh-Hans.md)，以及可选的应用锁和通知。
- **留存副本。** 导出时间线或文件分组，同时保留原附件。
- **连接自己的工具。** 使用限定权限的 API 令牌，或为自己的连接器开启 Agent 时间线。

以上描述当前源码。[使用指南](docs/user-guide.zh-Hans.md)介绍操作和平台限制，[功能参考](docs/features.zh-Hans.md)提供详细说明；各正式版的功能范围请查看[发布说明](https://github.com/max1874/ferry/releases)。

## 快速开始

任选以下一种 Docker 安装方式。需要一台保持开机、装有 **Docker 和 Compose v2** 的电脑。全新安装从空目录开始；更新已有部署时请[先备份](#升级与备份)。

### 安装正式发布的 Docker 镜像

从[发布页](https://github.com/max1874/ferry/releases/latest)下载 **Compose 部署包**，其中包含部署和备份文件。以下以 [v1.0.18](docs/releases/1.0.18.zh-Hans.md) 为例：

```sh
curl -fLO https://github.com/max1874/ferry/releases/download/v1.0.18/ferry-1.0.18-docker-compose.tar.gz
tar -xzf ferry-1.0.18-docker-compose.tar.gz
cd ferry
cp .env.example .env
docker compose up -d
docker compose logs --tail=50 ferry
```

保留解压后的目录结构。此版本支持 64 位 `amd64` 和 `arm64`，单文件上限为 **64 MiB**。更新的源码构建提供更多功能和更高的上限。

### 从源码构建镜像

通过本仓库的 **Code** 菜单克隆源码，检出所需提交，然后在源码根目录运行：

```sh
cp .env.example .env
docker compose -f compose.yaml -f compose.build.yaml up -d --build
docker compose logs --tail=50 ferry
```

后续命令和备份应使用同一组 Compose 文件。[构建与代理选项](docs/docker-deployment.zh-Hans.md) · [不用 Docker 运行](docs/user-guide.zh-Hans.md#其他运行方式)。

### 第一次在两台设备间传送

1. 在服务器电脑上打开 **<http://127.0.0.1:42817>**。要连接手机，将 `.env` 中的 `FERRY_HOST_IP` 设为电脑的[局域网私有 IP](docs/setup-notes.zh-Hans.md#查找局域网地址)，再运行刚才的 Compose `up` 命令。
2. 在电脑上打开局域网地址，如 `http://192.168.1.20:42817`。选择 **Devices → Connect another device**，用同一 Wi-Fi 下的手机扫码；如已设置共享加入密码，请输入密码。
3. 从手机发送文字，在电脑上右击或长按消息，选择 **Copy**。再发回照片或文件，并在手机上下载。

### 让你的 agent 帮你部署

把[部署提示](docs/setup-notes.zh-Hans.md#让-agent-帮你部署)交给能在服务器电脑上执行命令的 agent。

## 升级与备份

更换版本前，停止写入，使用相同的 Compose 配置和数据卷创建新的服务端备份。按[备份与回退指南](docs/user-guide.zh-Hans.md#更新与备份)操作；对话导出无法还原服务器。发布镜像的更新步骤以目标版本的[发布说明](https://github.com/max1874/ferry/releases)为准。

**不要用旧版服务端打开已迁移的数据库；保留数据时切勿运行 `docker compose down -v`。**

## 排错

| 现象 | 检查项 |
| --- | --- |
| 手机连不上，或没有分享二维码 | 将 `FERRY_HOST_IP` 设为服务器私有 IP，重建容器并打开局域网地址；检查 Wi-Fi 隔离和防火墙规则。 |
| 端口已占用 | 在 `.env` 中更改 `FERRY_PORT`，重建容器并使用新端口。 |
| 容器有多个 IP，或代理返回 `421 invalid_host` | 按[网络指南](docs/docker-deployment.zh-Hans.md#监听地址选项)检查 `FERRY_LISTEN_HOST` 和 `FERRY_TRUSTED_ORIGIN`。 |
| 没有匹配的镜像清单 | 发布镜像支持 64 位 `amd64` 和 `arm64`；源码构建需要检出的仓库。 |
| 旧客户端看不到大附件 | 使用当前 Web 应用；v1.0.5 的消息接口略过超过 64 MiB 的文件。 |

## 原生 App

使用浏览器即可，也可以安装 FerryDrop：

- **iOS 26+：**[App Store](https://apps.apple.com/us/app/ferrydrop/id6810960820)。
- **Android 8+：**[Android 1.0.18 (16) 签名 APK](https://github.com/max1874/ferry/releases/download/v1.0.18/FerryDrop-1.0.18-16.apk)。

源码新功能可能需要更新的客户端。自行构建 [Android](android/) 或 [iOS](ios/Ferry/Ferry.xcodeproj)，请参阅[构建说明](docs/user-guide.zh-Hans.md#其他运行方式)。

## 开发

[贡献指南](CONTRIBUTING.zh-Hans.md) · [产品边界](docs/product-core.zh-Hans.md) · [设计系统](docs/design-system.zh-Hans.md) · [发布流程](docs/release-process.zh-Hans.md)。[CI](.github/workflows/ci.yml) 手动启动。

## 安全

Ferry 使用明文 HTTP，请部署在**可信私网**中。已加入设备共享访问权，也能删除共享内容。链接预览在**整个服务器上默认关闭**；启用后，服务器可能访问链接发布者，包括一次性链接。参见[安全说明](SECURITY.zh-Hans.md)和[隐私政策](PRIVACY.zh-Hans.md)。

## 许可证

Ferry 采用 [MIT 许可证](LICENSE)。Web 应用使用的 [Tabler Icons](internal/webui/assets/tabler-icons-LICENSE.txt) 和[二维码生成库](internal/webui/assets/qrcodegen-LICENSE.txt)同样采用 MIT 许可证。
