package com.team.carcontrol;

/**
 * 协议编解码 —— 对应 software/protocol.md v1.3
 *
 * 控制帧 8 字节：A5 seq throttle steer flags rsv rsv xor
 * 遥测帧 8 字节：5A seq left right flags rsv rsv xor
 *
 * 遥测的 [2][3] 是车端混控后的左右轮实际输出（-100..100），
 * 不是速度/电压 —— 因为车上没有编码器、没有电压采样，报不出真实速度和电压，
 * 报假数字不如报这个，至少能看出混控和死区对不对。
 */
public final class Protocol {

    public static final int HEADER_C2S = 0xA5;
    public static final int HEADER_S2C = 0x5A;
    public static final int FRAME_LEN = 8;

    public static final int FLAG_ARM = 0x01;
    public static final int FLAG_ESTOP = 0x02;
    public static final int FLAG_CRAWL = 0x04;

    private Protocol() {
    }

    public static int xor(byte[] d, int len) {
        int r = 0;
        for (int i = 0; i < len; i++) {
            r ^= (d[i] & 0xFF);
        }
        return r;
    }

    /** 组控制帧。throttle / steer 取值 -100..100。 */
    public static byte[] encodeControl(int seq, int throttle, int steer, int flags) {
        byte[] b = new byte[FRAME_LEN];
        b[0] = (byte) HEADER_C2S;
        b[1] = (byte) (seq & 0xFF);
        b[2] = (byte) clamp(throttle, -100, 100);
        b[3] = (byte) clamp(steer, -100, 100);
        b[4] = (byte) (flags & 0xFF);
        b[5] = 0;
        b[6] = 0;
        b[7] = (byte) xor(b, 7);
        return b;
    }

    /** 解析遥测帧。不合法返回 null。 */
    public static Telemetry decodeTelemetry(byte[] f) {
        if (f == null || f.length < FRAME_LEN) {
            return null;
        }
        if ((f[0] & 0xFF) != HEADER_S2C) {
            return null;
        }
        if ((f[7] & 0xFF) != xor(f, 7)) {
            return null;
        }
        Telemetry t = new Telemetry();
        t.seq = f[1] & 0xFF;
        t.left = f[2];              // int8，混控后的左轮输出
        t.right = f[3];             // int8，混控后的右轮输出
        t.flags = f[4] & 0xFF;
        return t;
    }

    private static int clamp(int v, int lo, int hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }

    /** 转成 "A5 2A 3C 1E 01 00 00 AC" 这种形式，用于诊断面板 */
    public static String hex(byte[] d) {
        if (d == null || d.length == 0) {
            return "--";
        }
        StringBuilder sb = new StringBuilder(d.length * 3);
        for (int i = 0; i < d.length; i++) {
            if (i > 0) sb.append(' ');
            int v = d[i] & 0xFF;
            if (v < 0x10) sb.append('0');
            sb.append(Integer.toHexString(v).toUpperCase());
        }
        return sb.toString();
    }

    public static class Telemetry {
        public int seq;
        /** 左轮实际输出，-100..100 */
        public int left;
        /** 右轮实际输出，-100..100 */
        public int right;
        /** bit0 = 收到过合法帧；bit1 = 失联保护已触发 */
        public int flags;

        public boolean linkOk() {
            return (flags & 0x01) != 0;
        }

        public boolean linkLost() {
            return (flags & 0x02) != 0;
        }
    }
}
