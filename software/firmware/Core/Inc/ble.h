#ifndef BLE_H
#define BLE_H

#include "main.h"
#include <stdint.h>

/*
 * 8 字节帧协议（和 framing.py 完全一致）
 *
 *   [0] 帧头   0xA5 = 手机→车，0x5A = 车→手机
 *   [1] seq    序号，原样回传
 *   [2] throttle  油门  -100 ~ 100（有符号）
 *   [3] steer     转向  -100 ~ 100（有符号）
 *   [4] flags  标志位
 *   [5] reserved
 *   [6] 0
 *   [7] 校验 = 前 7 字节异或
 *
 * 差速混控：left = throttle + steer，right = throttle - steer（限幅 ±100）
 * 200ms 收不到合法帧 → 电机立刻停
 */

void Ble_Init(void);      /* 初始化，替代原来的 HAL_UART_Receive_IT */
void Ble_Poll(void);      /* 主循环里反复调用：超时停车 + 发送续传 */

uint16_t Ble_BadChecksum(void);   /* 校验失败次数 */
uint16_t Ble_FramesOk(void);      /* 收到的合法帧数 */
uint16_t Ble_UartErrors(void);    /* 串口错误次数（溢出/噪声/帧错） */

#endif /* BLE_H */
