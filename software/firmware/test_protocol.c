#include <stdio.h>
#include <string.h>
#include "protocol_stm32.h"

static int fails = 0;

static void check(const char *name, int ok)
{
    printf("  [%s] %s\n", ok ? "OK" : "FAIL", name);
    if (!ok) fails++;
}

static void dump(const char *tag, const uint8_t *b, int n)
{
    printf("      %s:", tag);
    for (int i = 0; i < n; i++) printf(" %02X", b[i]);
    printf("\n");
}

int main(void)
{
    uint8_t f[8], ref[8];
    int32_t i;

    printf("\n1) 遥测帧编码（对照协议文档的十六进制示例）\n");
    proto_build_telemetry(f, 42, 12, 78, 15, 0x08);
    dump("生成", f, 8);
    ref[0]=0x5A; ref[1]=0x2A; ref[2]=0x0C; ref[3]=0x4E;
    ref[4]=0x0F; ref[5]=0x08; ref[6]=0x00; ref[7]=0x35;
    check("等于 5A 2A 0C 4E 0F 08 00 35", memcmp(f, ref, 8) == 0);

    printf("\n2) 校验和必须是纯异或，不能取反\n");
    check("buf[7] == 0x35 (不是 0xCA)", f[7] == 0x35);

    printf("\n3) 解析队友截图里那种帧（速度 5.0m/s 那帧的校验应该是 69）\n");
    {
        uint8_t t[8] = {0x5A,0x01,0x32,0x00,0x00,0x00,0x00,0x00};
        printf("      前 7 字节异或 = 0x%02X（截图里是 0x96，正好取反）\n",
               proto_xor(t, 7));
        check("0x69", proto_xor(t, 7) == 0x69);
    }

    printf("\n4) 解一帧控制帧：前进 60% 右转 30% 已解锁\n");
    {
        uint8_t raw[8] = {0xA5,0x2A,0x3C,0x1E,0x01,0x00,0x00,0xAC};
        ProtoControl c;
        proto_parser_reset();
        int got = 0;
        for (i = 0; i < 8; i++) got = proto_feed_byte(raw[i], &c);
        check("凑出 1 帧", got == 1);
        check("seq=42", c.seq == 42);
        check("throttle=60", c.throttle == 60);
        check("steer=30", c.steer == 30);
        check("flags=ARM", c.flags == PROTO_FLAG_ARM);
    }

    printf("\n5) 一帧被拆成 8 次喂入\n");
    {
        uint8_t raw[8] = {0xA5,0x01,0x00,0x00,0x01,0x00,0x00,0x00};
        raw[7] = proto_xor(raw, 7);
        ProtoControl c;
        proto_parser_reset();
        int got = 0, cnt = 0;
        for (i = 0; i < 8; i++) { got = proto_feed_byte(raw[i], &c); if (got) cnt++; }
        check("只产出 1 帧", cnt == 1 && got == 1);
    }

    printf("\n6) 3 帧粘连一次喂完\n");
    {
        ProtoControl c;
        proto_parser_reset();
        int cnt = 0;
        for (uint8_t k = 1; k <= 3; k++) {
            uint8_t raw[8] = {0xA5, k, 10*k, 0x00, 0x01, 0x00, 0x00, 0x00};
            raw[7] = proto_xor(raw, 7);
            for (i = 0; i < 8; i++) if (proto_feed_byte(raw[i], &c)) cnt++;
        }
        check("产出 3 帧", cnt == 3);
    }

    printf("\n7) 前面有垃圾字节\n");
    {
        uint8_t junk[6] = {0x00,0x11,0x22,0xFF,0xA4,0x5A};
        uint8_t raw[8] = {0xA5,0x07,0x05,0x00,0x01,0x00,0x00,0x00};
        raw[7] = proto_xor(raw, 7);
        ProtoControl c;
        proto_parser_reset();
        int cnt = 0;
        for (i = 0; i < 6; i++) proto_feed_byte(junk[i], &c);
        for (i = 0; i < 8; i++) if (proto_feed_byte(raw[i], &c)) cnt++;
        check("跳过垃圾后解出 1 帧", cnt == 1);
    }

    printf("\n8) 坏校验帧后面紧跟好帧 —— 必须只丢 1 字节并找回好帧\n");
    {
        uint8_t bad[8] = {0xA5,0x01,0x02,0x03,0x01,0x00,0x00,0x00};  /* 校验故意错 */
        uint8_t good[8] = {0xA5,0x09,0x0A,0x00,0x01,0x00,0x00,0x00};
        good[7] = proto_xor(good, 7);
        ProtoControl c;
        proto_parser_reset();
        int cnt = 0;
        for (i = 0; i < 8; i++) if (proto_feed_byte(bad[i], &c)) cnt++;
        for (i = 0; i < 8; i++) if (proto_feed_byte(good[i], &c)) cnt++;
        check("坏帧被丢、好帧找回", cnt == 1 && c.seq == 0x09);
    }

    printf("\n9) 差速混控\n");
    {
        int8_t L, R;
        proto_mix(60, 30, &L, &R);
        check("油门60 右转30 -> 左90 右30", L == 90 && R == 30);

        proto_mix(0, 50, &L, &R);
        check("油门0 右转50 -> 原地转 左50 右-50", L == 50 && R == -50);

        proto_mix(100, 100, &L, &R);
        check("限幅：不超 100", L == 100 && R == 0);
    }

    printf("\n%s\n", fails == 0 ? "全部通过 ✅" : "有失败项 ❌");
    return fails == 0 ? 0 : 1;
}
