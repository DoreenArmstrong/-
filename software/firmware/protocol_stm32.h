/*
 * protocol_stm32.h —— 协议 v1.2 的 STM32 参考实现（C）
 *
 * 和 software/tools/framing.py、Android 端 FrameParser.java 逻辑完全一致。
 * 直接拷进工程用，不依赖 HAL/LL，只用 <stdint.h>。
 */
#ifndef PROTOCOL_STM32_H
#define PROTOCOL_STM32_H

#include <stdint.h>

#define PROTO_HEADER_C2S   0xA5   /* 手机 → 车 */
#define PROTO_HEADER_S2C   0x5A   /* 车 → 手机 */
#define PROTO_FRAME_LEN    8

/* ---- 控制帧 flags (byte4) ---- */
#define PROTO_FLAG_ARM     0x01   /* 解锁位：必须每帧为 1 才允许出力 */
#define PROTO_FLAG_ESTOP   0x02   /* 急停：优先级最高 */
#define PROTO_FLAG_CRAWL   0x04   /* 蠕行：油门额外 ×0.3 */

/* ---- 遥测帧 status (byte5) ---- */
#define PROTO_ST_LINK_LOST   0x01
#define PROTO_ST_MOTOR_FAULT 0x02
#define PROTO_ST_LOW_BAT     0x04
#define PROTO_ST_IMU_OK      0x08

typedef struct {
    uint8_t seq;
    int8_t  throttle;   /* -100..+100，0=停 */
    int8_t  steer;      /* -100..+100，0=直行，正=右 */
    uint8_t flags;
} ProtoControl;


/* 复位解析状态机（上电或重新连接时调用） */
void proto_parser_reset(void);

/*
 * 串口每收到一个字节就调用一次。
 * 返回 1 = 凑齐一帧合法控制帧，结果写在 *out 里。
 * 返回 0 = 还没凑齐 / 这帧作废。
 *
 * ⚠ 蓝牙是字节流：一次串口中断可能只给 1 个字节，
 *   也可能一次给 12 个（3 帧粘一起）。必须逐字节喂给这个函数。
 */
int proto_feed_byte(uint8_t b, ProtoControl *out);

uint8_t proto_xor(const uint8_t *data, uint16_t len);

/*
 * 组一帧遥测（8 字节），返回 8。
 *   speed_01ms  : 速度，单位 0.1 m/s，负数=倒车
 *   battery_01v : 电压，单位 0.1 V（7.9V → 79）
 *   yaw_deg     : 朝向角，单位 度（没有 IMU 就填 0，status 不置 IMU_OK）
 */
uint8_t proto_build_telemetry(uint8_t *buf, uint8_t seq,
                              int8_t speed_01ms, uint8_t battery_01v,
                              int8_t yaw_deg, uint8_t status);

/*
 * 差速混控：手机只给油门和转向，左右轮在这里算。
 *   throttle=0 且 steer≠0  → 左右轮一正一反，原地转向（窄道脱困用）
 * 输出范围 -100..+100。
 */
void proto_mix(int8_t throttle, int8_t steer, int8_t *left, int8_t *right);

#endif /* PROTOCOL_STM32_H */
