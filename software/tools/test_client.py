# -*- coding: utf-8 -*-
"""
test_client.py —— 手机端的"替身"，用来在写 App 之前先把假车跑通。

用法：
    python test_client.py                  # 自动演示：前进 → 右转 → 左转 → 停车
    python test_client.py --interactive    # 用方向键开（空格=停车，ESC=退出）
    python test_client.py --host 192.168.4.1 --port 9000
"""

import argparse
import socket
import struct
import sys
import time

HEADER_C2S = 0xA5
FLAG_ARM = 0x01
FLAG_ESTOP = 0x02
FLAG_CRAWL = 0x04


def xor_sum(data: bytes) -> int:
    r = 0
    for b in data:
        r ^= b
    return r


def build_control(seq, throttle, steer, flags):
    b = bytearray(8)
    b[0] = HEADER_C2S
    b[1] = seq & 0xFF
    b[2] = struct.pack("b", max(-100, min(100, int(throttle))))[0]
    b[3] = struct.pack("b", max(-100, min(100, int(steer))))[0]
    b[4] = flags
    b[5] = 0
    b[6] = 0
    b[7] = xor_sum(bytes(b[:7]))
    return bytes(b)


def parse_telemetry(data: bytes):
    if len(data) != 8 or data[0] != 0x5A:
        return None
    if xor_sum(data[:7]) != data[7]:
        return None
    return {
        "seq": data[1],
        "left": struct.unpack("b", data[2:3])[0],
        "right": struct.unpack("b", data[3:4])[0],
        "flags": data[4],
    }


class Client:
    def __init__(self, host, port, hz=20):
        self.addr = (host, port)
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.settimeout(0.0)
        self.interval = 1.0 / hz
        self.seq = 0
        self.sent_at = {}
        self.rtts = []
        self.sent = 0
        self.recv = 0
        self.last_telem = None

    def send(self, throttle, steer, flags):
        pkt = build_control(self.seq, throttle, steer, flags)
        self.sent_at[self.seq] = time.monotonic()
        self.sock.sendto(pkt, self.addr)
        self.sent += 1
        self.seq = (self.seq + 1) & 0xFF

    def poll(self):
        while True:
            try:
                data, _ = self.sock.recvfrom(2048)
            except BlockingIOError:
                return
            except OSError:
                return
            t = parse_telemetry(data)
            if not t:
                continue
            self.recv += 1
            self.last_telem = t
            t0 = self.sent_at.pop(t["seq"], None)
            if t0 is not None:
                rtt = (time.monotonic() - t0) * 1000.0
                self.rtts.append(rtt)
                self.rtts = self.rtts[-50:]

    def stats(self):
        rtt = sum(self.rtts) / len(self.rtts) if self.rtts else 0.0
        loss = 0.0 if not self.sent else max(0.0, (1 - self.recv / self.sent) * 100.0)
        return rtt, loss


def line(thr, st, flags, cli):
    rtt, loss = cli.stats()
    t = cli.last_telem or {}
    return ("油门 %+4d  转向 %+4d  %s  |  回包 %5d  延迟 %5.1fms  丢包 %4.1f%%  "
            "|  车: 左%+4d 右%+4d %s"
            % (int(thr), int(st),
               "ARM" if flags & FLAG_ARM else "---",
               cli.recv, rtt, loss,
               t.get("left", 0), t.get("right", 0),
               "失联停车" if (t.get("flags", 0) & 0x02) else ""))


def run_demo(cli, duration_each=3.0):
    """自动演示：让假车真的跑起来，你去看它界面上的数字对不对。"""
    plan = [
        ("前进 60%。", 60, 0, FLAG_ARM),
        ("右转 40%。", 60, 40, FLAG_ARM),
        ("左转 40%。", 60, -40, FLAG_ARM),
        ("加速到 100%。", 100, 0, FLAG_ARM),
        ("倒车 50%（测试倒挡）。", -50, 0, FLAG_ARM),
        ("松手停车。", 0, 0, 0),
    ]
    print("  自动演示开始（共 %d 步，每步 %.0f 秒）\n" % (len(plan), duration_each))
    for i, (desc, thr, st, flags) in enumerate(plan, 1):
        print("  [%d/%d] %s" % (i, len(plan), desc))
        t_end = time.monotonic() + duration_each
        nxt = time.monotonic()
        while time.monotonic() < t_end:
            now = time.monotonic()
            if now >= nxt:
                cli.send(thr, st, flags)
                nxt += cli.interval
            cli.poll()
            sys.stdout.write("\r    " + line(thr, st, flags, cli) + "   ")
            sys.stdout.flush()
            time.sleep(0.005)
        print()

    # 最后 1 秒持续发"停车"，保证车端收到停止指令
    t_end = time.monotonic() + 1.0
    nxt = time.monotonic()
    while time.monotonic() < t_end:
        now = time.monotonic()
        if now >= nxt:
            cli.send(0, 0, 0)
            nxt += cli.interval
        cli.poll()
        time.sleep(0.005)
    print("\n  演示结束。")


def run_interactive(cli):
    try:
        import msvcrt
    except ImportError:
        print("  交互模式只在 Windows 控制台可用。请用自动演示模式。")
        return

    print("  方向键驾驶  ↑ 前进  ↓ 倒车  ← 左转  → 右转")
    print("  空格 = 松手停车（清 ARM）    Esc = 退出")
    print("  注意：手指离开方向键，油门和转向会保持；按空格才会停。\n")

    thr, st = 0, 0
    armed = False
    nxt = time.monotonic()

    while True:
        if msvcrt.kbhit():
            ch = msvcrt.getwch()
            if ch in ("\x00", "\xe0"):
                code = msvcrt.getwch()
                if code == "H":      # ↑
                    thr = min(100, thr + 20)
                elif code == "P":    # ↓
                    thr = max(-100, thr - 20)
                elif code == "K":    # ←
                    st = max(-100, st - 25)
                elif code == "M":    # →
                    st = min(100, st + 25)
                armed = True
            elif ch == " ":
                thr, st, armed = 0, 0, False
            elif ch == "\x1b":
                break

        now = time.monotonic()
        if now >= nxt:
            cli.send(thr, st, FLAG_ARM if armed else 0)
            nxt += cli.interval

        cli.poll()
        sys.stdout.write("\r  " + line(thr, st, FLAG_ARM if armed else 0, cli) + "   ")
        sys.stdout.flush()
        time.sleep(0.005)

    # 退出前把车停下
    for _ in range(10):
        cli.send(0, 0, 0)
        time.sleep(0.05)
    print("\n  已停车，退出。")


def main():
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

    ap = argparse.ArgumentParser(description="假装自己是手机，向假车发包")
    ap.add_argument("--host", default="127.0.0.1", help="车端 IP")
    ap.add_argument("--port", type=int, default=9000, help="车端端口")
    ap.add_argument("--hz", type=float, default=20.0, help="发包频率")
    ap.add_argument("--interactive", action="store_true", help="用方向键驾驶")
    ap.add_argument("--seconds", type=float, default=3.0, help="演示每步时长")
    args = ap.parse_args()

    cli = Client(args.host, args.port, args.hz)
    print("\n  目标 %s:%d   发包频率 %.0f Hz" % (args.host, args.port, args.hz))

    try:
        if args.interactive:
            run_interactive(cli)
        else:
            run_demo(cli, args.seconds)
    except KeyboardInterrupt:
        for _ in range(10):
            cli.send(0, 0, 0)
            time.sleep(0.05)
        print("\n  已停车，退出。")


if __name__ == "__main__":
    main()
