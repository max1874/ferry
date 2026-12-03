# Video test fixtures

English | [简体中文](README.zh-Hans.md)

These synthetic color bars contain no recordings or external media. The tiny
160 × 90, 8 fps, 20-second clips exercise native H.264/MP4 and VP8/WebM decoding,
seeking and exact original downloads. The MKV clip verifies download-only behavior.
Playback assertions observe the media clock and decoded frames.

Browser tests read the checked-in clips. FFmpeg is only needed to regenerate them:

~~~sh
python3 scripts/web-video-fixtures.py scripts/fixtures/video
~~~

The test creates its truncated MP4 and PCM audio in a temporary directory.
