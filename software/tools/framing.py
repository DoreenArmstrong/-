# -*- coding: utf-8 -*-
"""
framing.py —— 蓝牙字节流分帧器（参考实现）

蓝牙 SPP 是"字节流"，不是"数据包"。你发的 3 帧可能被合并成一次收到，
也可能一帧被切成两半。所以接收方必须用状态机把流重新切成一帧一帧。

这个文件就是那个状态机。手机端（Kotlin）和车端（C 语言）都要照着写一份。

自测：
    python framing.py
"""

HEADER_C2S = 0xA5
HEADER_S2C = 0x5A
FRAME_LEN = 8


def xor_sum(data) -> int:
    r = 0
    for b in data:
        r ^= b
    return r


class FrameParser:
    """把连续字节流切成 8 字节帧。线程不安全，每个方向各用一个实例。"""

    def __init__(self, header: int, length: int = FRAME_LEN, max_buffer: int = 512):
        self.header_bytes = bytes([header])
        self.length = length
        self.max_buffer = max_buffer
        self.buf = bytearray()
        self.bad_checksum = 0      # 校验失败次数，用来现场排查

    def feed(self, data: bytes) -> list:
        """喂入任意长度的字节，返回本次能凑齐的所有完整帧。"""
        self.buf.extend(data)
        out = []

        while True:
            # 1. 定位帧头。找不到说明这些字节全是垃圾，整个丢掉
            idx = self.buf.find(self.header_bytes)
            if idx < 0:
                del self.buf[:]
                break
            if idx > 0:
                del self.buf[:idx]

            # 2. 字节还不够一帧，等下次
            if len(self.buf) < self.length:
                break

            # 3. 校验
            frame = bytes(self.buf[: self.length])
            if xor_sum(frame[:7]) == frame[7]:
                out.append(frame)
                del self.buf[: self.length]
            else:
                # 关键：只丢掉这一个 0xA5，不能整段丢弃。
                # 整段丢弃会连带吃掉后面一帧的开头，导致连续丢帧。
                self.bad_checksum += 1
                del self.buf[:1]

        # 防止缓冲区无限增长（一直收到垃圾数据时）
        if len(self.buf) > self.max_buffer:
            del self.buf[: len(self.buf) - self.length]

        return out


# ---------------------------------------------------------------- 自测

def make_frame(header, seq, a, b, flags, reserved=0):
    body = bytearray(8)
    body[0] = header
    body[1] = seq & 0xFF
    body[2] = a & 0xFF
    body[3] = b & 0xFF
    body[4] = flags & 0xFF
    body[5] = reserved
    body[6] = 0
    body[7] = xor_sum(bytes(body[:7]))
    return bytes(body)


def selftest():
    import random

    fails = []

    def check(name, cond):
        print(("  [OK]   " if cond else "  [FAIL] ") + name)
        if not cond:
            fails.append(name)

    print("\n1) 一次性收到一帧")
    p = FrameParser(HEADER_C2S)
    f = make_frame(HEADER_C2S, 1, 60, 30, 1)
    check("解析出 1 帧", p.feed(f) == [f])

    print("\n2) 一帧被拆成 8 次，每次 1 字节")
    p = FrameParser(HEADER_C2S)
    got = []
    for byte in f:
        got += p.feed(bytes([byte]))
    check("拆开后仍能拼出原帧", got == [f])

    print("\n3) 3 帧粘连在一起")
    p = FrameParser(HEADER_C2S)
    frames = [make_frame(HEADER_C2S, i, 10 * i, -10 * i, 1) for i in range(1, 4)]
    check("一次拆出 3 帧", p.feed(b"".join(frames)) == frames)

    print("\n4) 前面有垃圾字节")
    p = FrameParser(HEADER_C2S)
    check("能跳过垃圾找到帧", p.feed(b"\x00\x01\x02abc" + f) == [f])

    print("\n5) 校验和错误 → 必须只丢 1 个字节并重新对齐")
    p = FrameParser(HEADER_C2S)
    bad = bytearray(f)
    bad[7] ^= 0xFF                      # 破坏校验
    stream = bytes(bad) + f             # 坏帧后面紧跟一个正确帧
    got = p.feed(stream)
    check("坏帧被丢弃、好帧被找回", got == [f])
    check("记录了 1 次校验失败", p.bad_checksum == 1)

    print("\n6) 帧数据里恰好含有 0xA5（假帧头）")
    p = FrameParser(HEADER_C2S)
    tricky = make_frame(HEADER_C2S, 7, 0xA5, 0xA5, 1)   # 数据区里塞了两个 0xA5
    check("不把数据区当帧头", p.feed(tricky) == [tricky])

    print("\n7) 随机切分 + 随机垃圾，模糊测试 300 轮")
    rng = random.Random(20261122)
    ok = True
    for _ in range(300):
        n = rng.randint(1, 8)
        payload = [make_frame(HEADER_C2S, rng.randint(0, 255),
                              rng.randint(-100, 100), rng.randint(-100, 100), 1)
                   for _ in range(n)]
        stream = b"".join(payload)
        # 随机在前后插入垃圾
        stream = bytes(rng.randint(0, 255) for _ in range(rng.randint(0, 5))) + stream
        # 随机切分喂入
        p = FrameParser(HEADER_C2S)
        got = []
        i = 0
        while i < len(stream):
            step = rng.randint(1, 6)
            got += p.feed(stream[i:i + step])
            i += step
        if got != payload:
            ok = False
            print("     第 %d 轮失败：期望 %d 帧，实际 %d 帧" % (_, n, len(got)))
            break
    check("300 轮随机切分全部还原正确", ok)

    print("\n" + ("全部通过 ✅" if not fails else "有 %d 项失败 ❌" % len(fails)))
    return not fails


if __name__ == "__main__":
    import sys
    sys.exit(0 if selftest() else 1)
