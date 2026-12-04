"""Regenerate the tiny checked-in video fixtures without external data.

Uses the installed FFmpeg CLI and Python's standard library only. The color-bar
test pattern is deterministic; every encoded clip is 160x90, 8 fps and 20 s.
Normal browser tests use these checked-in files and need no encoder.
"""
import os
import subprocess
import sys
from pathlib import Path


WIDTH, HEIGHT, RATE, SECONDS = 160, 90, 8, 20
FFMPEG = os.environ.get("FERRY_FFMPEG", "ffmpeg")


def clip(file, codec, container):
    # Bound both the filter graph and the encoder. In a small PID cgroup, the
    # host's advertised CPU count must not create an implicit worker pool.
    command = [
        FFMPEG, "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
        "-cpucount", "1", "-filter_threads", "1", "-filter_complex_threads", "1",
        "-threads", "1",
        "-f", "lavfi", "-i", f"smptebars=size={WIDTH}x{HEIGHT}:rate={RATE}",
        "-map", "0:v:0", "-an", "-frames:v", str(RATE * SECONDS),
        "-c:v", codec, "-threads:v", "1", "-pix_fmt", "yuv420p", "-g", str(RATE),
        "-fflags", "+bitexact", "-flags:v", "+bitexact", "-map_metadata", "-1",
    ]
    if codec == "libx264":
        command += ["-preset", "ultrafast", "-tune", "zerolatency", "-crf", "24"]
    elif codec == "libvpx":
        command += [
            "-deadline", "realtime", "-cpu-used", "8", "-b:v", "120k",
            "-lag-in-frames", "0", "-auto-alt-ref", "0",
        ]
    else:
        raise ValueError(f"Unexpected fixture codec: {codec}")
    if container == "mp4":
        command += ["-movflags", "+faststart"]
    command += ["-f", container, str(file)]
    try:
        subprocess.run(command, check=True, capture_output=True, text=True, timeout=8)
    except FileNotFoundError as error:
        raise RuntimeError(f"FFmpeg executable is unavailable: {FFMPEG}") from error
    except subprocess.CalledProcessError as error:
        raise RuntimeError(f"{file.name}: FFmpeg {codec} failed: {error.stderr.strip()}") from error
    except subprocess.TimeoutExpired as error:
        raise RuntimeError(f"{file.name}: FFmpeg exceeded the fixture deadline") from error
    print(f"{file.name}: {codec}, {WIDTH}x{HEIGHT}, {RATE} fps, {SECONDS} s, {file.stat().st_size} bytes")


def main():
    if len(sys.argv) != 2:
        raise SystemExit("Usage: python3 web-video-fixtures.py OUTPUT_DIRECTORY")
    dest = Path(sys.argv[1])
    dest.mkdir(parents=True, exist_ok=True)
    # All three encoders/containers are required. Do not replace VP8 or silently skip it.
    clip(dest / "Signal.mp4", "libx264", "mp4")
    clip(dest / "Signal.webm", "libvpx", "webm")
    clip(dest / "Signal.mkv", "libx264", "matroska")



if __name__ == "__main__":
    main()
