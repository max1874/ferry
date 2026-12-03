# 视频测试样本

[English](README.md) | 简体中文

这些合成彩条不包含录制内容或外部媒体。体积很小的样本为 160 × 90、
每秒 8 帧、长 20 秒，用于验证 H.264/MP4 和 VP8/WebM 原生解码、跳转
以及原始文件下载。MKV 样本验证仅提供下载的行为。
播放断言检查媒体时钟和实际解码帧。

浏览器测试直接读取仓库中的样本。只有重新生成样本时才需要 FFmpeg：

~~~sh
python3 scripts/web-video-fixtures.py scripts/fixtures/video
~~~

测试在临时目录中创建截断的 MP4 和 PCM 音频。
