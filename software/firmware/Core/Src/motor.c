/**
 * motor.c —— TB6612 双电机驱动
 *
 * 左轮：PWMA = PA6 (TIM3_CH1)，AIN1 = PB0，AIN2 = PB1
 * 右轮：PWMB = PA7 (TIM3_CH2)，BIN1 = PB10，BIN2 = PB11
 *
 * 速度用 -100 ~ 100 表示，内部换算成 0 ~ 1000 的 PWM 比较值
 * （TIM3: 72MHz / (71+1) = 1MHz，周期 1000 → 1kHz PWM）
 */
#include "motor.h"

extern TIM_HandleTypeDef htim3;

#define PWM_PERIOD   1000u

#define M_LEFT_IN1   GPIO_PIN_0    /* PB0  */
#define M_LEFT_IN2   GPIO_PIN_1    /* PB1  */
#define M_RIGHT_IN1  GPIO_PIN_10   /* PB10 */
#define M_RIGHT_IN2  GPIO_PIN_11   /* PB11 */

static int16_t clamp100(int16_t v)
{
    if (v > 100)
    {
        return 100;
    }
    if (v < -100)
    {
        return -100;
    }
    return v;
}

/* 单个电机：方向脚 + 占空比 */
static void drive_one(uint32_t channel, uint16_t in1, uint16_t in2, int16_t speed)
{
    uint16_t duty;
    int16_t  mag;
    uint8_t  dz;

    speed = clamp100(speed);
    mag   = (speed < 0) ? (int16_t)(-speed) : speed;

    if (speed > 0)
    {
        HAL_GPIO_WritePin(GPIOB, in1, GPIO_PIN_SET);
        HAL_GPIO_WritePin(GPIOB, in2, GPIO_PIN_RESET);
    }
    else if (speed < 0)
    {
        HAL_GPIO_WritePin(GPIOB, in1, GPIO_PIN_RESET);
        HAL_GPIO_WritePin(GPIOB, in2, GPIO_PIN_SET);
    }
    else
    {
        /* 滑行：两个方向脚都拉低，TB6612 进入短路刹车以外的自由状态 */
        HAL_GPIO_WritePin(GPIOB, in1, GPIO_PIN_RESET);
        HAL_GPIO_WritePin(GPIOB, in2, GPIO_PIN_RESET);
    }

    if (mag == 0)
    {
        duty = 0u;
    }
    else
    {
        /* 死区补偿：out = d + |v| * (100 - d) / 100，四舍五入 */
        dz = (speed > 0) ? (uint8_t)MOTOR_DEADZONE_FWD : (uint8_t)MOTOR_DEADZONE_REV;
        if (dz > 100u)
        {
            dz = 100u;
        }
        duty = (uint16_t)(((uint32_t)dz +
                           (((uint32_t)mag * (100u - dz) + 50u) / 100u)) * PWM_PERIOD / 100u);
        if (duty > PWM_PERIOD)
        {
            duty = PWM_PERIOD;
        }
    }

    __HAL_TIM_SET_COMPARE(&htim3, channel, duty);
}

/**
 * 硬件补齐：MX 里只配了 PB0/PB1 和 TIM3_CH1(PA6)，
 * 这里把右轮要用的 PA7(TIM3_CH2)、PB10/PB11 一起配好，
 * 这样不用回 CubeMX 改 .ioc 重新生成。
 */
void Motor_HwInit(void)
{
    GPIO_InitTypeDef   gpio = {0};
    TIM_OC_InitTypeDef oc   = {0};

    /* 四个方向脚 */
    __HAL_RCC_GPIOB_CLK_ENABLE();
    gpio.Pin   = M_LEFT_IN1 | M_LEFT_IN2 | M_RIGHT_IN1 | M_RIGHT_IN2;
    gpio.Mode  = GPIO_MODE_OUTPUT_PP;
    gpio.Pull  = GPIO_NOPULL;
    gpio.Speed = GPIO_SPEED_FREQ_LOW;
    HAL_GPIO_Init(GPIOB, &gpio);
    HAL_GPIO_WritePin(GPIOB, gpio.Pin, GPIO_PIN_RESET);

    /* PA7 = TIM3_CH2，复用推挽 */
    __HAL_RCC_GPIOA_CLK_ENABLE();
    gpio.Pin   = GPIO_PIN_7;
    gpio.Mode  = GPIO_MODE_AF_PP;
    gpio.Pull  = GPIO_NOPULL;
    gpio.Speed = GPIO_SPEED_FREQ_HIGH;
    HAL_GPIO_Init(GPIOA, &gpio);

    /* 配置并启动 CH2 */
    oc.OCMode       = TIM_OCMODE_PWM1;
    oc.Pulse        = 0;
    oc.OCPolarity   = TIM_OCPOLARITY_HIGH;
    oc.OCFastMode   = TIM_OCFAST_DISABLE;
    (void)HAL_TIM_PWM_ConfigChannel(&htim3, &oc, TIM_CHANNEL_2);
    (void)HAL_TIM_PWM_Start(&htim3, TIM_CHANNEL_2);
}

void Motor_Init(void)
{
    HAL_GPIO_WritePin(GPIOB, M_LEFT_IN1 | M_LEFT_IN2 | M_RIGHT_IN1 | M_RIGHT_IN2, GPIO_PIN_RESET);
    __HAL_TIM_SET_COMPARE(&htim3, TIM_CHANNEL_1, 0);
    __HAL_TIM_SET_COMPARE(&htim3, TIM_CHANNEL_2, 0);
}

void Motor_SetSpeed(int16_t left, int16_t right)
{
    drive_one(TIM_CHANNEL_1, M_LEFT_IN1,  M_LEFT_IN2,  left);
    drive_one(TIM_CHANNEL_2, M_RIGHT_IN1, M_RIGHT_IN2, right);
}

void Motor_Stop(void)
{
    Motor_SetSpeed(0, 0);
}

/* ---------------- 旧接口（兼容原来的字母命令） ---------------- */

void Motor_Forward(void)
{
    Motor_SetSpeed(100, 100);
}

void Motor_Backward(void)
{
    Motor_SetSpeed(-100, -100);
}
