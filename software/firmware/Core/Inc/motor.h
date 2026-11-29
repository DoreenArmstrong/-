#ifndef MOTOR_H
#define MOTOR_H

#include "main.h"

/*
 * 死区补偿（单位：%）。d = 轮子刚开始转的那个占空比。
 *
 *   输出 = sign(v) * (d + |v| * (100 - d) / 100)
 *
 * v=0 → 0；v=1 → 约等于 d（刚好能转）；v=100 → 100（满占空比）。
 * 这样 App 端保持线性语义，摇杆小幅度也有效。
 *
 * 默认 0 = 不补偿（输出 = |v|，和原来完全一样）。
 * 标定后把数字填进来，前进/后退可以不一样。
 */
#define MOTOR_DEADZONE_FWD   0
#define MOTOR_DEADZONE_REV   0

/* 硬件初始化：补配 PA7(TIM3_CH2) 和 PB10/PB11，并启动 CH2 PWM
 * （在 MX_TIM3_Init 之后调用；这样不用回 CubeMX 里加引脚） */
void Motor_HwInit(void);

/* 初始化：先把电机停住 */
void Motor_Init(void);

/*
 * 差速混控输出
 *   left / right：-100 ~ 100
 *   正数 = 前进，负数 = 后退，0 = 滑行（两路方向脚都拉低）
 *
 * 硬件对应（TB6612）：
 *   左轮：PWMA = PA6 (TIM3_CH1)，AIN1 = PB0，AIN2 = PB1
 *   右轮：PWMB = PA7 (TIM3_CH2)，BIN1 = PB10，BIN2 = PB11
 *   STBY 必须接 3.3V，否则电机不转
 */
void Motor_SetSpeed(int16_t left, int16_t right);

/* 停车（滑行） */
void Motor_Stop(void);

/* 旧的字母命令接口，保留兼容 */
void Motor_Forward(void);
void Motor_Backward(void);

#endif /* MOTOR_H */
