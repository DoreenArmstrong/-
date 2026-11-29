# -*- coding: utf-8 -*-
"""
fake_car.py —— 模拟小车端（"假车"）

按 software/protocol.md v1.0 实现，用来在没有真实小车、没有 Android 环境的情况下，
先把通信协议和操作手感调通。

用法：
    python fake_car.py                # 控制台实时仪表盘
    python fake_car.py --gui          # 图形界面，能看到车在跑
    python fake_car.py --loss 10      # 模拟 10% 丢包（测你的丢包统计对不对）
    python fake_car.py --delay 80     # 模拟回包延迟 80ms（测你的延迟显示对不对）
    python fake_car.py --port 9001    # 换端口

配套测试客户端：python test_client.py
"""

import argparse
import math
import queue
import random
import socket
import struct
import sys
import threading
import time

# ---------------------------------------------------------------- 协议常量

HEADER_C2S = 0xA5          # 手机 → 车
HEADER_S2C = 0x5A          # 车 → 手机
FRAME_LEN = 8

FLAG_ARM = 0x01
FLAG_ESTOP = 0x02
FLAG_CRAWL = 0x04

ST_LINK_LOST = 0x01
ST_MOTOR_FAULT = 0x02
ST_LOW_BAT = 0x04
ST_IMU_OK = 0x08

WATCHDOG_S = 0.200         # 200ms 收不到合法帧就停车
TELEM_HZ = 20              # 遥测回包频率
LOW_BAT_V = 7.00


def xor_sum(data: bytes) -> int:
    r = 0
    for b in data:
        r ^= b
    return r


def parse_control(data: bytes):
    """解析控制帧。合法返回 dict，否则返回 None。"""
    if len(data) != FRAME_LEN:
        return None
    if data[0] != HEADER_C2S:
        return None
    if xor_sum(data[:7]) != data[7]:
        return None
    return {
        "seq": data[1],
        "throttle": struct.unpack("b", data[2:3])[0],
        "steer": struct.unpack("b", data[3:4])[0],
        "flags": data[4],
    }


def build_telemetry(seq: int, left: int, right: int, flags: int) -> bytes:
    """组遥测帧，8 字节。

    和 protocol.md v1.3 一致：byte2/3 是混控后的左右轮输出（-100..100），
    不是速度/电压 —— 真车上没有编码器和 ADC，报不出来。
    """
    l = max(-100, min(100, int(round(left))))
    r = max(-100, min(100, int(round(right))))

    b = bytearray(8)
    b[0] = HEADER_S2C
    b[1] = seq & 0xFF
    b[2] = struct.pack("b", l)[0]
    b[3] = struct.pack("b", r)[0]
    b[4] = flags & 0xFF
    b[5] = 0
    b[6] = 0
    b[7] = xor_sum(bytes(b[:7]))
    return bytes(b)


# ---------------------------------------------------------------- 车辆模型

class CarSim:
    """很粗略的车辆模型：只为了界面好看、延迟手感真实，不追求物理准确。"""

    def __init__(self, max_speed=3.0):
        self.max_fwd = max_speed
        self.max_rev = max_speed * 0.5
        self.tau = 0.25            # 加减速时间常数（秒）
        self.turn_gain = 55.0      # 满舵、1m/s 时的角速度 (deg/s)

        self.speed = 0.0           # m/s，正=前进
        self.yaw = 0.0             # deg，0=向上，顺时针为正
        self.battery = 8.40        # V（2S 满电）
        self.x = 0.5
        self.y = 0.5

    def step(self, dt: float, throttle: float, steer: float, crawl: bool):
        """throttle / steer 已经是 -100..100 的浮点值。"""
        t = throttle / 100.0
        s = steer / 100.0

        target = t * (self.max_fwd if t >= 0 else self.max_rev)
        if crawl:
            target *= 0.30

        self.speed += (target - self.speed) * min(1.0, dt / self.tau)

        # 角速度与速度成正比：车不动就转不了向，符合真实车辆
        yaw_rate = s * self.turn_gain * self.speed
        self.yaw = (self.yaw + yaw_rate * dt + 180.0) % 360.0 - 180.0

        rad = math.radians(self.yaw)
        self.x += self.speed * math.sin(rad) * dt
        self.y -= self.speed * math.cos(rad) * dt

        # 撞到画布边界就停在边上（否则车会跑出屏幕，看起来像死机了）
        self.x = min(0.95, max(0.05, self.x))
        self.y = min(0.95, max(0.05, self.y))

        # 耗电
        self.battery -= (0.0008 + 0.006 * abs(t)) * dt
        self.battery = max(6.0, self.battery)


# ---------------------------------------------------------------- 主程序

class FakeCar:
    def __init__(self, args):
        self.args = args
        self.lock = threading.Lock()

        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind((args.host, args.port))
        self.sock.settimeout(0.2)

        self.car = CarSim(args.max_speed)

        # 最近一帧控制指令
        self.throttle = 0.0
        self.steer = 0.0
        self.flags = 0
        self.last_seq = 0
        self.last_rx = 0.0          # 上次收到合法帧的时间
        self.running = False        # 是否允许输出动力
        self.peer = None            # 回包目标地址

        # 统计
        self.rx_total = 0
        self.rx_ok = 0
        self.rx_bad = 0
        self.seq_seen = set()
        self.seq_expected = None
        self.lost = 0
        self.unexplained = 0
        self.hist = []              # 最近 1 秒的内核时间戳，用来算收包频率

        # 模拟网络
        self.outbox = queue.Queue()     # (due_time, data, addr)

        self.status = ST_IMU_OK
        self.stop_flag = False

    # ---------------------------------------------------------- 收包线程
    def rx_loop(self):
        while not self.stop_flag:
            try:
                data, addr = self.sock.recvfrom(2048)
            except socket.timeout:
                continue
            except OSError:
                break

            now = time.monotonic()

            # 模拟丢包：直接在"网络"层丢掉，跟真丢包效果一样
            if self.args.loss > 0 and random.random() * 100 < self.args.loss:
                continue

            with self.lock:
                self.rx_total += 1
                self.hist.append(now)
                self.hist = [t for t in self.hist if now - t <= 1.0]

                f = parse_control(data)
                if f is None:
                    self.rx_bad += 1
                    continue

                self.rx_ok += 1
                self.peer = addr
                self.last_rx = now

                # 丢包统计（按 seq 连续性）
                if self.seq_expected is None:
                    self.seq_expected = (f["seq"] + 1) & 0xFF
                else:
                    if f["seq"] == self.seq_expected:
                        self.seq_expected = (f["seq"] + 1) & 0xFF
                    else:
                        gap = (f["seq"] - self.seq_expected) & 0xFF
                        if 0 < gap < 128:
                            self.lost += gap
                        elif gap >= 128:
                            self.unexplained += 1      # 大概率是手机重启了
                        self.seq_expected = (f["seq"] + 1) & 0xFF

                self.last_seq = f["seq"]
                self.throttle = float(f["throttle"])
                self.steer = float(f["steer"])
                self.flags = f["flags"]
                self.running = bool(f["flags"] & FLAG_ARM) and not (f["flags"] & FLAG_ESTOP)

                # 收到一帧就立刻回一帧（协议要求"收到就回"）。
                # 如果用 20Hz 定时器回包，回显的 seq 可能是上一帧的，
                # 手机算出来的 RTT 会凭空多出 0~50ms，把好链路看成烂链路。
                #
                # 遥测内容按 protocol.md v1.3：报混控后的左右轮输出，和真车一致。
                thr_v = self.throttle if self.running else 0.0
                st_v = self.steer if self.running else 0.0
                left = thr_v + st_v
                right = thr_v - st_v
                tflags = 0x02 if (self.status & ST_LINK_LOST) else 0x01

                due = now + self.args.delay / 1000.0
                self.outbox.put((due, build_telemetry(f["seq"], left, right, tflags), addr))

    # ---------------------------------------------------------- 主循环
    def engine_loop(self, tick_cb=None):
        last = time.monotonic()

        while not self.stop_flag:
            now = time.monotonic()
            dt = min(0.05, now - last)      # 卡顿时限幅，别让积分炸掉
            last = now

            with self.lock:
                # 看门狗：失联立即停，不需要手机再发任何东西
                if self.running and (now - self.last_rx) > WATCHDOG_S:
                    self.running = False
                    self.throttle = 0.0
                    self.steer = 0.0
                    self.status |= ST_LINK_LOST
                elif self.running:
                    self.status &= ~ST_LINK_LOST

                thr = self.throttle if self.running else 0.0
                st = self.steer if self.running else 0.0
                crawl = bool(self.flags & FLAG_CRAWL) and self.running
                if (now - self.last_rx) > WATCHDOG_S:
                    self.status |= ST_LINK_LOST

                self.car.step(dt, thr, st, crawl)

                if self.car.battery < LOW_BAT_V:
                    self.status |= ST_LOW_BAT
                else:
                    self.status &= ~ST_LOW_BAT

            # 发出到期的回包
            while True:
                try:
                    due, pkt, addr = self.outbox.get_nowait()
                except queue.Empty:
                    break
                if due > time.monotonic():
                    deadline = due - time.monotonic()
                    if deadline > 0:
                        time.sleep(min(deadline, 0.01))
                try:
                    self.sock.sendto(pkt, addr)
                except OSError:
                    pass

            if tick_cb:
                tick_cb()

            time.sleep(0.002)

    # ---------------------------------------------------------- 数据快照
    def snapshot(self):
        with self.lock:
            now = time.monotonic()
            rate = len([t for t in self.hist if now - t <= 1.0])
            total = self.rx_ok + self.lost
            loss_pct = (self.lost / total * 100.0) if total else 0.0
            thr_v = self.throttle if self.running else 0.0
            st_v = self.steer if self.running else 0.0
            return {
                "left": int(round(thr_v + st_v)),
                "right": int(round(thr_v - st_v)),
                "rx_total": self.rx_total,
                "rx_ok": self.rx_ok,
                "rx_bad": self.rx_bad,
                "rate": rate,
                "loss_pct": loss_pct,
                "seq": self.last_seq,
                "throttle": self.throttle,
                "steer": self.steer,
                "running": self.running,
                "arm": bool(self.flags & FLAG_ARM),
                "crawl": bool(self.flags & FLAG_CRAWL),
                "speed": self.car.speed,
                "battery": self.car.battery,
                "yaw": self.car.yaw,
                "x": self.car.x,
                "y": self.car.y,
                "link_lost": bool(self.status & ST_LINK_LOST),
            }


# ---------------------------------------------------------------- 控制台界面

def bar(v, width=20):
    """把 -100..100 画成一根中间为零的条。"""
    n = int(round(abs(v) / 100.0 * (width / 2)))
    half = width // 2
    cells = ["-"] * width
    if v >= 0:
        for i in range(half, min(width, half + n)):
            cells[i] = "#"
    else:
        for i in range(max(0, half - n), half):
            cells[i] = "#"
    cells[half - 1] = "|"
    return "".join(cells)


def console_ui(car: FakeCar):
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

    print()
    print("  假车已启动  端口 %d  |  等待手机发包（Ctrl+C 退出）" % car.args.port)
    if car.args.loss:
        print("  * 模拟丢包 %d%%" % car.args.loss)
    if car.args.delay:
        print("  * 模拟回包延迟 %d ms" % car.args.delay)
    print()

    last = 0.0
    first = True
    while not car.stop_flag:
        now = time.monotonic()
        if now - last < 0.05:
            time.sleep(0.005)
            continue
        last = now

        d = car.snapshot()
        state = "RUNNING" if d["running"] else ("IDLE   " if d["arm"] else "IDLE(未解锁)")
        if d["link_lost"]:
            state = "失联停车"

        lines = [
            "  ┌────────────────────────────────────────────────────────────┐",
            "  │ 收包 %5d 帧   有效 %5d   校验错 %4d   速率 %2d Hz      │"
            % (d["rx_total"], d["rx_ok"], d["rx_bad"], d["rate"]),
            "  │ 丢包 %5.1f%%     回显 seq %3d     状态 %-16s  │"
            % (d["loss_pct"], d["seq"], state),
            "  ├────────────────────────────────────────────────────────────┤",
            "  │ 油门 %s %+4d %s│"
            % (bar(d["throttle"]), int(d["throttle"]), " ARM " if d["arm"] else " --- "),
            "  │ 转向 %s %+4d %s│"
            % (bar(d["steer"]), int(d["steer"]), " 蠕行 " if d["crawl"] else "      "),
            "  ├────────────────────────────────────────────────────────────┤",
            "  │ 速度 %5.2f m/s  左%+4d 右%+4d  偏航 %+6.1f°     │"
            % (d["speed"], d["left"], d["right"], d["yaw"]),
            "  └────────────────────────────────────────────────────────────┘",
        ]
        sys.stdout.write("\x1b[%dA" % len(lines) if last > 0 else "")
        sys.stdout.write("\n".join(l + "\n" for l in lines))
        sys.stdout.flush()


# ---------------------------------------------------------------- 图形界面

def gui_ui(car: FakeCar):
    import tkinter as tk

    W, H = 700, 470
    root = tk.Tk()
    root.title("假车 - 模拟小车端 (UDP %d)" % car.args.port)
    root.configure(bg="#14161a")
    root.resizable(False, False)

    canvas = tk.Canvas(root, width=W, height=H, bg="#14161a", highlightthickness=0)
    canvas.pack()

    def draw():
        d = car.snapshot()
        canvas.delete("all")

        # 网格背景
        for gx in range(0, W, 40):
            canvas.create_line(gx, 0, gx, H, fill="#1d2026")
        for gy in range(0, H, 40):
            canvas.create_line(0, gy, W, gy, fill="#1d2026")

        # 车
        cx, cy = d["x"] * W, d["y"] * H
        L, Wd = 34, 18
        rad = math.radians(d["yaw"])
        pts = []
        for dx, dy in ((-Wd, -L), (Wd, -L), (Wd, L), (-Wd, L)):
            pts += [cx + dx * math.cos(rad) - dy * math.sin(rad),
                    cy + dx * math.sin(rad) + dy * math.cos(rad)]
        color = "#3ddc84" if d["running"] else "#5a6270"
        canvas.create_polygon(pts, fill=color, outline="#ffffff", width=1)
        # 车头方向指示
        canvas.create_line(cx, cy,
                           cx + 26 * math.sin(rad), cy - 26 * math.cos(rad),
                           fill="#ff6b6b", width=3)

        # HUD
        st = "运行中" if d["running"] else ("未解锁" if not d["arm"] else "空闲")
        if d["link_lost"]:
            st = "失联停车"
        hud = [
            ("状态", st),
            ("收包速率", "%d Hz" % d["rate"]),
            ("丢包率", "%.1f %%" % d["loss_pct"]),
            ("回显 seq", str(d["seq"])),
            ("速度", "%.2f m/s" % d["speed"]),
            ("电压", "%.2f V" % d["battery"]),
            ("偏航", "%+.1f°" % d["yaw"]),
        ]
        for i, (k, v) in enumerate(hud):
            y = 18 + i * 22
            canvas.create_text(18, y, text=k, anchor="w", fill="#7a8391", font=("Consolas", 10))
            canvas.create_text(110, y, text=v, anchor="w", fill="#e6edf3", font=("Consolas", 10, "bold"))

        # 两根条
        def draw_bar(y, label, val, base_color):
            x0, w = 190, 480
            canvas.create_text(x0 - 12, y + 9, text=label, anchor="e",
                               fill="#7a8391", font=("Consolas", 10))
            canvas.create_rectangle(x0, y, x0 + w, y + 18, outline="#2a2f38", fill="#1a1d23")
            mid = x0 + w / 2
            canvas.create_line(mid, y, mid, y + 18, fill="#3a4150")
            if val >= 0:
                x1, x2 = mid, mid + val / 100.0 * (w / 2)
            else:
                x1, x2 = mid + val / 100.0 * (w / 2), mid
            canvas.create_rectangle(x1, y + 2, x2, y + 16, outline="", fill=base_color)
            canvas.create_text(x0 + w + 34, y + 9, text="%+4d" % int(val),
                               anchor="w", fill="#e6edf3", font=("Consolas", 10, "bold"))

        draw_bar(200, "油门", d["throttle"], "#3ddc84")
        draw_bar(230, "转向", d["steer"], "#4da3ff")

        canvas.create_text(18, 275, anchor="w", fill="#5a6270", font=("Consolas", 9),
                           text="按 protocol.md v1.3  |  帧里传左右轮输出（速度/电压是模拟值）")

        root.after(33, draw)

    def on_close():
        car.stop_flag = True
        root.destroy()

    root.protocol("WM_DELETE_WINDOW", on_close)
    root.after(33, draw)
    root.mainloop()


# ---------------------------------------------------------------- 入口

def main():
    ap = argparse.ArgumentParser(description="模拟小车端（假的，用来联调）")
    ap.add_argument("--host", default="0.0.0.0", help="监听地址")
    ap.add_argument("--port", type=int, default=9000, help="UDP 端口")
    ap.add_argument("--gui", action="store_true", help="显示图形界面")
    ap.add_argument("--loss", type=float, default=0.0, help="模拟丢包百分比 0-100")
    ap.add_argument("--delay", type=float, default=0.0, help="模拟回包延迟（毫秒）")
    ap.add_argument("--max-speed", type=float, default=3.0, help="最高速度 m/s")
    args = ap.parse_args()

    car = FakeCar(args)
    threading.Thread(target=car.rx_loop, daemon=True).start()

    if args.gui:
        threading.Thread(target=car.engine_loop, daemon=True).start()
        try:
            gui_ui(car)
        finally:
            car.stop_flag = True
    else:
        threading.Thread(target=car.engine_loop, daemon=True).start()
        try:
            console_ui(car)
        except KeyboardInterrupt:
            pass
        finally:
            car.stop_flag = True

    time.sleep(0.05)
    print("\n假车已退出。")


if __name__ == "__main__":
    main()
