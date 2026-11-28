"""Generate tiny local uploads for web-video.test.cjs (no camera, network or clock)."""
import sys
import wave
from pathlib import Path

import av
from PIL import Image, ImageDraw


def clip(file, codec):
    colors = ("#295271", "#39a5a1", "#ffce73", "#e47961", "#8a649d")
    with av.open(str(file), "w", options={"fflags": "+bitexact"}) as dst:
        stream = dst.add_stream(codec, rate=8)
        stream.width, stream.height, stream.pix_fmt = 160, 90, "yuv420p"
        stream.thread_count = 1
        stream.gop_size = 8
        for i in range(8 * 20):
            image = Image.new("RGB", (160, 90))
            draw = ImageDraw.Draw(image)
            for bar in range(5):
                x = bar * 32
                draw.rectangle((x, 0, x + 31, 89), fill=colors[(bar + i // 8) % 5])
            x = i * 4 % 150
            draw.ellipse((x, 40, x + 8, 48), fill="white")
            for packet in stream.encode(av.VideoFrame.from_image(image)):
                dst.mux(packet)
        for packet in stream.encode():
            dst.mux(packet)
    print(f"{file.name}: {codec}, {file.stat().st_size} bytes")


if __name__ == "__main__":
    dest = Path(sys.argv[1])
    # Fail rather than omit either container. Prefer VP8 if both encoders exist.
    vp = next((c for c in ("libvpx", "libvpx-vp9") if c in av.codecs_available), None)
    if not vp:
        sys.exit("PyAV needs a VP8 or VP9 encoder for the required WebM upload")
    clip(dest / "Signal.mp4", "libx264")
    clip(dest / "Signal.webm", vp)
    clip(dest / "Signal.mkv", "libx264")
    (dest / "Truncated.mp4").write_bytes((dest / "Signal.mp4").read_bytes()[:64])
    with wave.open(str(dest / "Tone.wav"), "wb") as wav:
        wav.setparams((1, 1, 8000, 0, "NONE", "not compressed"))
        wav.writeframes((b"\x90" * 10 + b"\x70" * 10) * 8000)
