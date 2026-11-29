/*
 * protocol_stm32.c —— 协议 v1.2 的 STM32 参考实现
 */
#include "protocol_stm32.h"

static uint8_t s_buf[PROTO_FRAME_LEN];
static uint8_t s_cnt = 0;

void proto_parser_reset(void)
{
    s_cnt = 0;
}

uint8_t proto_xor(const uint8_t *data, uint16_t len)
{
    uint8_t r = 0;
    while (len--) {
        r ^= *data++;
    }
    return r;
}

int proto_feed_byte(uint8_t b, ProtoControl *out)
{
    /* 1. 还没开始找帧头：不是 0xA5 就直接丢 */
    if (s_cnt == 0) {
        if (b != PROTO_HEADER_C2S) {
            return 0;
        }
        s_buf[s_cnt++] = b;
        return 0;
    }

    /* 2. 攒字节 */
    s_buf[s_cnt++] = b;
    if (s_cnt < PROTO_FRAME_LEN) {
        return 0;
    }

    /* 3. 校验：前 7 字节异或，和 byte7 比 */
    if (proto_xor(s_buf, PROTO_FRAME_LEN - 1) == s_buf[PROTO_FRAME_LEN - 1]) {
        out->seq      = s_buf[1];
        out->throttle = (int8_t)s_buf[2];
        out->steer    = (int8_t)s_buf[3];
        out->flags    = s_buf[4];
        s_cnt = 0;
        return 1;
    }

    /*
     * 4. 校验失败：只丢掉【第一个字节】，从下一个字节重新找帧头。
     *
     * ⚠ 千万不要整段丢弃！
     *   假设收到 [A5 坏数据 A5 好帧...]，整段丢会把后面那帧的开头也吃掉，
     *   表现为"偶尔连续丢好几帧"。这是分帧最常见的 bug。
     */
    for (uint8_t i = 1; i < PROTO_FRAME_LEN; i++) {
        s_buf[i - 1] = s_buf[i];
    }
    s_cnt--;

    /* 重新对齐到下一个可能的帧头 */
    while (s_cnt > 0 && s_buf[0] != PROTO_HEADER_C2S) {
        for (uint8_t i = 1; i < s_cnt; i++) {
            s_buf[i - 1] = s_buf[i];
        }
        s_cnt--;
    }

    return 0;
}

uint8_t proto_build_telemetry(uint8_t *buf, uint8_t seq,
                              int8_t speed_01ms, uint8_t battery_01v,
                              int8_t yaw_deg, uint8_t status)
{
    buf[0] = PROTO_HEADER_S2C;      /* 0x5A */
    buf[1] = seq;
    buf[2] = (uint8_t)speed_01ms;
    buf[3] = battery_01v;
    buf[4] = (uint8_t)yaw_deg;
    buf[5] = status;
    buf[6] = 0x00;

    /*
     * ⚠ 校验就是【纯异或】，不要再取反！
     *
     *     buf[7] = proto_xor(buf, 7);      // 对
     *     buf[7] = ~proto_xor(buf, 7);     // 错，手机端会全部丢弃
     *
     * 举例：5A 01 32 00 00 00 00
     *   5A^01=5B, 5B^32=69, 再异或 4 个 0 = 0x69  → 最后字节必须是 69
     */
    buf[7] = proto_xor(buf, 7);

    return PROTO_FRAME_LEN;
}

void proto_mix(int8_t throttle, int8_t steer, int8_t *left, int8_t *right)
{
    int16_t l = (int16_t)throttle + (int16_t)steer;
    int16_t r = (int16_t)throttle - (int16_t)steer;

    if (l >  100) l =  100;
    if (l < -100) l = -100;
    if (r >  100) r =  100;
    if (r < -100) r = -100;

    *left  = (int8_t)l;
    *right = (int8_t)r;
}
