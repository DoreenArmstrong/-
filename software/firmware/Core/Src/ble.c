/**
 * ble.c —— 蓝牙串口：8 字节分帧 + 异或校验 + 差速混控 + 200ms 安全停车
 *
 * 对照 Python 参考实现 software/tools/framing.py 的 FrameParser：
 *   - 找帧头，找不到就整段丢
 *   - 凑够 8 字节才校验
 *   - 校验失败只丢 1 字节重新对齐（不能整段丢，否则会连累后面那帧）
 *
 * 所有发送都用中断（HAL_UART_Transmit_IT），中断里绝不做阻塞发送，
 * 也不会在中断里解析帧——中断只负责搬 1 个字节进状态机。
 */
#include "ble.h"
#include "motor.h"
#include <string.h>

extern UART_HandleTypeDef huart2;

#define HEADER_C2S          0xA5u
#define HEADER_S2C          0x5Au
#define FRAME_LEN           8u
#define LINK_TIMEOUT_MS     200u
#define TX_BUF_SIZE         256u
#define TX_CHUNK            32u

#define FLAG_LINK_UP        0x01u
#define FLAG_FAILSAFE       0x02u
#define FLAG_ARM            0x01u   /* 手机→车：arm（车端不依赖它，松手时油门自会归零） */
#define FLAG_ESTOP          0x02u   /* 手机→车：急停，置 1 立刻硬停，优先于油门 */

/* 调试用字母命令：不换 App 也能试车（正式联调可设 0） */
#define LINK_DEBUG_CHARS    1

/* ---------------- 发送环形缓冲 ---------------- */

static uint8_t  s_tx_mem[TX_BUF_SIZE];
static uint16_t s_tx_head;
static uint16_t s_tx_tail;
static volatile uint8_t  s_tx_busy;
static volatile uint16_t s_tx_inflight;
static volatile uint16_t s_tx_done;

/* ---------------- 接收状态机 ---------------- */

static uint8_t s_rx_byte;
static uint8_t s_buf[FRAME_LEN];
static uint8_t s_pos;
static uint8_t s_in_frame;

/* ---------------- 运行状态 ---------------- */

static uint32_t s_last_frame_ms;
static uint8_t  s_link_up;
static uint16_t s_bad_checksum;
static uint16_t s_frames_ok;
static uint16_t s_uart_errors;
static int8_t   s_left_out;
static int8_t   s_right_out;

static uint16_t rb_used(void)
{
    return (uint16_t)(s_tx_head - s_tx_tail);
}

static uint16_t rb_free(void)
{
    return (uint16_t)(TX_BUF_SIZE - 1u - rb_used());
}

static uint8_t rb_put(uint8_t b)
{
    if (rb_free() == 0u)
    {
        return 0u;
    }
    s_tx_mem[s_tx_head % TX_BUF_SIZE] = b;
    s_tx_head = (uint16_t)(s_tx_head + 1u);
    return 1u;
}

static uint16_t rb_peek(uint8_t **p)
{
    uint16_t used = rb_used();
    uint16_t lin  = (uint16_t)(TX_BUF_SIZE - (s_tx_tail % TX_BUF_SIZE));

    if (lin > used)
    {
        lin = used;
    }
    *p = &s_tx_mem[s_tx_tail % TX_BUF_SIZE];
    return lin;
}

static void rb_consume(uint16_t n)
{
    s_tx_tail = (uint16_t)(s_tx_tail + n);
}

/* 把环形缓冲里的数据用中断发出去（不阻塞） */
static void tx_kick(void)
{
    uint8_t *p;
    uint16_t n;

    /* 防呆：万一收发计数被打乱，直接把环形缓冲清空，绝不去发未初始化的内存 */
    if (rb_used() > (uint16_t)(TX_BUF_SIZE - 1u))
    {
        s_tx_head = 0u;
        s_tx_tail = 0u;
        s_tx_done = 0u;
        s_tx_busy = 0u;
        return;
    }

    if (s_tx_done != 0u)
    {
        if (s_tx_done > rb_used())
        {
            s_tx_done = rb_used();
        }
        rb_consume(s_tx_done);
        s_tx_done = 0u;
    }

    if (s_tx_busy != 0u)
    {
        return;
    }

    n = rb_peek(&p);
    if (n == 0u)
    {
        return;
    }
    if (n > TX_CHUNK)
    {
        n = TX_CHUNK;
    }

    if (HAL_UART_Transmit_IT(&huart2, p, n) == HAL_OK)
    {
        s_tx_inflight = n;
        s_tx_busy     = 1u;
    }
}

static uint8_t xor7(const uint8_t *f)
{
    return (uint8_t)(f[0] ^ f[1] ^ f[2] ^ f[3] ^ f[4] ^ f[5] ^ f[6]);
}

/* 组一帧遥测塞进发送缓冲 */
static void queue_telemetry(uint8_t seq, int8_t left, int8_t right, uint8_t flags)
{
    uint8_t f[FRAME_LEN];

    f[0] = HEADER_S2C;
    f[1] = seq;
    f[2] = (uint8_t)left;
    f[3] = (uint8_t)right;
    f[4] = flags;
    f[5] = 0u;
    f[6] = 0u;
    f[7] = xor7(f);

    for (uint8_t i = 0; i < FRAME_LEN; i++)
    {
        (void)rb_put(f[i]);
    }
}

#if LINK_DEBUG_CHARS
static void queue_text(const char *s)
{
    while (*s != '\0')
    {
        (void)rb_put((uint8_t)*s);
        s++;
    }
}
#endif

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

/* 收到一帧合法数据 */
static void on_frame(const uint8_t *f)
{
    int16_t throttle = (int16_t)(int8_t)f[2];
    int16_t steer    = (int16_t)(int8_t)f[3];
    int16_t left;
    int16_t right;

    s_frames_ok++;
    s_last_frame_ms = HAL_GetTick();
    s_link_up       = 1u;

    /* 急停优先：不管油门多大，置位就硬停。
     * 这条路径独立于油门数值，App 算错油门时还能靠它救回来。 */
    if ((f[4] & FLAG_ESTOP) != 0u)
    {
        s_left_out  = 0;
        s_right_out = 0;
        Motor_Stop();
        queue_telemetry(f[1], 0, 0, (uint8_t)(FLAG_LINK_UP | FLAG_FAILSAFE));
        return;
    }

    /* 差速混控，先限幅再输出 */
    left  = clamp100((int16_t)(throttle + steer));
    right = clamp100((int16_t)(throttle - steer));

    s_left_out  = (int8_t)left;
    s_right_out = (int8_t)right;

    Motor_SetSpeed(left, right);

    /* 每收一帧回一帧遥测 */
    queue_telemetry(f[1], s_left_out, s_right_out, FLAG_LINK_UP);
}

/**
 * 状态机喂一个字节
 * 校验失败时不能整段丢弃：要在剩下的字节里重新找帧头，
 * 否则会把紧跟着的那一帧的开头一起吃掉（连续丢帧）。
 */
static void parser_feed(uint8_t b)
{
    uint8_t i;
    uint8_t k;

    if (s_in_frame == 0u)
    {
        if (b == HEADER_C2S)
        {
            s_in_frame  = 1u;
            s_pos       = 0u;
            s_buf[s_pos++] = b;
        }
        return;
    }

    s_buf[s_pos++] = b;
    if (s_pos < FRAME_LEN)
    {
        return;
    }

    s_in_frame = 0u;

    if (xor7(s_buf) == s_buf[FRAME_LEN - 1u])
    {
        on_frame(s_buf);
        return;
    }

    /* 校验失败：丢掉第一个字节，在剩下的 7 个字节里重新找帧头 */
    s_bad_checksum++;

    for (i = 1u; i < FRAME_LEN; i++)
    {
        if (s_buf[i] == HEADER_C2S)
        {
            break;
        }
    }

    if (i >= FRAME_LEN)
    {
        s_pos = 0u;
        return;
    }

    k = 0u;
    while (i < FRAME_LEN)
    {
        s_buf[k++] = s_buf[i++];
    }
    s_pos      = k;
    s_in_frame = 1u;
}

/* ---------------- 对外接口 ---------------- */

void Ble_Init(void)
{
    GPIO_InitTypeDef gpio = {0};

    /* PA3 = USART2_RX 加上拉：蓝牙没接或者线松了的时候，
     * 悬空的 RX 会一直收到噪声，产生大量溢出/帧错误。 */
    __HAL_RCC_GPIOA_CLK_ENABLE();
    gpio.Pin  = GPIO_PIN_3;
    gpio.Mode = GPIO_MODE_INPUT;
    gpio.Pull = GPIO_PULLUP;
    HAL_GPIO_Init(GPIOA, &gpio);

    s_tx_head       = 0u;
    s_tx_tail       = 0u;
    s_tx_busy       = 0u;
    s_tx_inflight   = 0u;
    s_tx_done       = 0u;

    s_in_frame      = 0u;
    s_pos           = 0u;

    s_last_frame_ms = 0u;
    s_link_up       = 0u;
    s_bad_checksum  = 0u;
    s_frames_ok     = 0u;
    s_uart_errors   = 0u;
    s_left_out      = 0;
    s_right_out     = 0;

    Motor_Init();

    /* 只挂一个字节的接收中断，之后在回调里一直续挂 */
    (void)HAL_UART_Receive_IT(&huart2, &s_rx_byte, 1u);
}

void Ble_Poll(void)
{
    uint32_t now = HAL_GetTick();

    /* 安全底线：200ms 没收到合法帧，立刻停车 */
    if ((s_link_up != 0u) && ((uint32_t)(now - s_last_frame_ms) > LINK_TIMEOUT_MS))
    {
        s_link_up   = 0u;
        s_left_out  = 0;
        s_right_out = 0;
        Motor_Stop();
        queue_telemetry(0u, 0, 0, FLAG_FAILSAFE);
    }

    tx_kick();
}

uint16_t Ble_BadChecksum(void) { return s_bad_checksum; }
uint16_t Ble_FramesOk(void)    { return s_frames_ok; }
uint16_t Ble_UartErrors(void)  { return s_uart_errors; }

/* ---------------- HAL 回调 ---------------- */

void HAL_UART_RxCpltCallback(UART_HandleTypeDef *huart)
{
    if (huart->Instance != USART2)
    {
        return;
    }

#if LINK_DEBUG_CHARS
    /* 不在帧里时，允许字母直接控制，方便不换 App 先试车：
     *   F 前进   B 后退   L 原地左转   R 原地右转   S 停止 */
    if ((s_in_frame == 0u) && ((s_rx_byte == 'F') || (s_rx_byte == 'B') ||
                               (s_rx_byte == 'L') || (s_rx_byte == 'R') ||
                               (s_rx_byte == 'S')))
    {
        if (s_rx_byte == 'F')
        {
            Motor_SetSpeed(100, 100);
            queue_text("Forward OK\r\n");
        }
        else if (s_rx_byte == 'B')
        {
            Motor_SetSpeed(-100, -100);
            queue_text("Backward OK\r\n");
        }
        else if (s_rx_byte == 'L')
        {
            Motor_SetSpeed(-100, 100);      /* 左轮后退、右轮前进 → 原地左转 */
            queue_text("Left OK\r\n");
        }
        else if (s_rx_byte == 'R')
        {
            Motor_SetSpeed(100, -100);      /* 左轮前进、右轮后退 → 原地右转 */
            queue_text("Right OK\r\n");
        }
        else
        {
            Motor_Stop();
            queue_text("Stop OK\r\n");
        }
        s_last_frame_ms = HAL_GetTick();
        s_link_up       = 1u;
    }
    else
#endif
    {
        parser_feed(s_rx_byte);
    }

    (void)HAL_UART_Receive_IT(&huart2, &s_rx_byte, 1u);
}

void HAL_UART_TxCpltCallback(UART_HandleTypeDef *huart)
{
    if (huart->Instance != USART2)
    {
        return;
    }
    s_tx_done = s_tx_inflight;
    s_tx_busy = 0u;
}

void HAL_UART_ErrorCallback(UART_HandleTypeDef *huart)
{
    if (huart->Instance != USART2)
    {
        return;
    }

    /*
     * 这个回调是接收侧错误（溢出 ORE / 噪声 NE / 帧错 FE / 校验错 PE）触发的，
     * 和发送无关。这里绝对不能去动 s_tx_done / s_tx_busy，
     * 否则一次接收错误就会把发送计数打乱，导致发出环形缓冲里的垃圾（一堆 0x00）。
     */
    s_uart_errors++;

    /* HAL 已经把接收状态复位了，重新挂上单字节接收 */
    (void)HAL_UART_Receive_IT(&huart2, &s_rx_byte, 1u);
}
