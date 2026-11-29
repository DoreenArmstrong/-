package com.team.carcontrol;

import java.util.ArrayList;
import java.util.List;

/**
 * 字节流分帧器 —— 蓝牙 SPP 是一条字节流，一次 read() 不等于一帧。
 *
 * 逻辑与 software/tools/framing.py 完全一致（那份带自测，喂随机切分 300 轮全通过）：
 *   1. 找帧头
 *   2. 攒够 8 字节
 *   3. 校验失败时【只丢 1 个字节】重新对齐，不能整段丢弃
 */
public class FrameParser {

    private final byte header;
    private final int len;
    private final byte[] buf = new byte[512];
    private int count = 0;
    private int badChecksum = 0;

    public FrameParser(int header, int len) {
        this.header = (byte) header;
        this.len = len;
    }

    public int getBadChecksum() {
        return badChecksum;
    }

    /** 喂入 n 个字节，返回本次能凑齐的所有完整帧。 */
    public List<byte[]> feed(byte[] data, int n) {
        List<byte[]> out = new ArrayList<>();
        int off = 0;
        while (off < n) {
            if (count == buf.length) {
                // 缓冲区满了还没凑出一帧，丢掉最前面 1 个字节腾空间
                System.arraycopy(buf, 1, buf, 0, count - 1);
                count--;
            }
            int space = buf.length - count;
            int chunk = Math.min(space, n - off);
            System.arraycopy(data, off, buf, count, chunk);
            count += chunk;
            off += chunk;
            drain(out);
        }
        return out;
    }

    private void drain(List<byte[]> out) {
        while (true) {
            // 1. 找帧头
            int idx = -1;
            for (int k = 0; k < count; k++) {
                if (buf[k] == header) {
                    idx = k;
                    break;
                }
            }
            if (idx < 0) {
                count = 0;      // 全是垃圾，丢掉
                return;
            }
            if (idx > 0) {
                System.arraycopy(buf, idx, buf, 0, count - idx);
                count -= idx;
            }

            // 2. 够不够一帧
            if (count < len) {
                return;
            }

            // 3. 校验
            int x = 0;
            for (int k = 0; k < len - 1; k++) {
                x ^= (buf[k] & 0xFF);
            }
            if (x == (buf[len - 1] & 0xFF)) {
                byte[] frame = new byte[len];
                System.arraycopy(buf, 0, frame, 0, len);
                out.add(frame);
                System.arraycopy(buf, len, buf, 0, count - len);
                count -= len;
            } else {
                // 关键：只丢这一个帧头字节，从下一个字节重新找
                badChecksum++;
                System.arraycopy(buf, 1, buf, 0, count - 1);
                count--;
            }
        }
    }
}
