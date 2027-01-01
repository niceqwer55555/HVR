#!/usr/bin/env python3
"""PULSAR Home VR（华为 VR 框架版）局域网投屏发送端示例。

把本机桌面抓成 H.264 Annex-B 流，按下面的简单协议推给 VR 端的 CastService：
    TCP 连接 -> 16 字节头（"HVRC" + uint32 width + uint32 height + uint32 reserved）
             -> 连续的 Annex-B H.264 数据（SPS/PPS 随每个关键帧重复）
同一连接上反向到达的文本行是 VR 端回传的射线控制指令：
    DOWN u v / MOVE u v / UP u v / SCROLL 0 dy      （u、v 为 0..1 归一化坐标）

依赖：本机 PATH 中有 ffmpeg（带 libx264）。

示例：
    python3 pulsar_cast_sender.py --host 192.168.1.20 --port 8765
    python3 pulsar_cast_sender.py --host 192.168.1.20 --width 1920 --height 1080 --fps 30 --bitrate 12M
    python3 pulsar_cast_sender.py --host 192.168.1.20 --input demo.mp4   # 用视频文件联调
"""

import argparse
import platform
import socket
import struct
import subprocess
import sys
import threading

MAGIC = b"HVRC"


def build_ffmpeg_cmd(args):
    system = platform.system()
    if args.input:
        source = ["-re", "-stream_loop", "-1", "-i", args.input]
    elif system == "Windows":
        source = ["-f", "gdigrab", "-framerate", str(args.fps), "-i", "desktop"]
    elif system == "Darwin":
        source = ["-f", "avfoundation", "-framerate", str(args.fps),
                  "-i", f"{args.display}:none"]
    else:
        source = ["-f", "x11grab", "-framerate", str(args.fps), "-i", args.display]

    scale = (
        f"scale={args.width}:{args.height}:force_original_aspect_ratio=decrease,"
        f"pad={args.width}:{args.height}:(ow-iw)/2:(oh-ih)/2"
    )
    return [
        "ffmpeg", "-loglevel", "error", "-nostdin",
        *source,
        "-vf", scale,
        "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
        "-profile:v", "baseline", "-pix_fmt", "yuv420p", "-bf", "0",
        "-g", str(args.fps), "-keyint_min", str(args.fps), "-sc_threshold", "0",
        "-b:v", args.bitrate, "-maxrate", args.bitrate, "-bufsize", args.bitrate,
        "-x264-params", "repeat-headers=1",
        "-f", "h264", "pipe:1",
    ]


def control_reader(sock, stop_event):
    """打印 VR 端回传的控制指令（可选实现鼠标/触控注入）。"""
    try:
        stream = sock.makefile("rb")
        while not stop_event.is_set():
            line = stream.readline()
            if not line:
                break
            sys.stdout.write(f"[control] {line.decode('utf-8', 'replace').rstrip()}\n")
            sys.stdout.flush()
    except OSError:
        pass


def main():
    parser = argparse.ArgumentParser(description="PULSAR Home VR（华为 VR 框架版）局域网投屏发送端")
    parser.add_argument("--host", required=True, help="VR 手机 IP")
    parser.add_argument("--port", type=int, default=8765, help="VR 端监听端口（默认 8765）")
    parser.add_argument("--width", type=int, default=1920, help="发送分辨率宽")
    parser.add_argument("--height", type=int, default=1080, help="发送分辨率高")
    parser.add_argument("--fps", type=int, default=30, help="采集帧率")
    parser.add_argument("--bitrate", default="12M", help="目标码率，如 12M")
    parser.add_argument("--input", help="用视频文件代替桌面抓取（联调用）")
    parser.add_argument("--display", default=None,
                        help="抓屏源：Linux 为 X display（:0.0），macOS 为屏幕序号（1）")
    args = parser.parse_args()
    if args.display is None:
        args.display = "1" if platform.system() == "Darwin" else ":0.0"

    if args.width <= 0 or args.height <= 0 or args.width > 4096 or args.height > 4096:
        parser.error("分辨率需在 1..4096 之间")

    cmd = build_ffmpeg_cmd(args)
    print("ffmpeg:", " ".join(cmd))

    sock = socket.create_connection((args.host, args.port), timeout=10)
    sock.settimeout(None)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    header = MAGIC + struct.pack(">III", args.width, args.height, 0)
    sock.sendall(header)
    print(f"已连接 {args.host}:{args.port}，发送 {args.width}x{args.height}@{args.fps} H.264")

    stop_event = threading.Event()
    reader = threading.Thread(target=control_reader, args=(sock, stop_event), daemon=True)
    reader.start()

    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE)
    total = 0
    try:
        while True:
            chunk = proc.stdout.read(64 * 1024)
            if not chunk:
                break
            sock.sendall(chunk)
            total += len(chunk)
    except (BrokenPipeError, ConnectionResetError):
        print("连接已断开")
    except KeyboardInterrupt:
        pass
    finally:
        stop_event.set()
        try:
            proc.terminate()
        except OSError:
            pass
        try:
            sock.close()
        except OSError:
            pass
        print(f"结束，共发送 {total / (1024 * 1024):.1f} MiB")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
