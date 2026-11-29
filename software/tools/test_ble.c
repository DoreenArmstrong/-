/**
 * test_ble.c —— ble.c 分帧/校验/混控/停车 的主机测试
 * 用例对照 software/tools/framing.py：
 *   1 单帧  2 逐字节  3 粘包  4 垃圾前缀  5 坏校验只丢1字节  6 数据含0xA5
 *   7 300 轮随机切分  8 200ms 安全停车
 */
#include <stdio.h>
#include <string.h>
#include <stdlib.h>

#include "ble.h"
#include "motor.h"

/* ---------------- 假 HAL ---------------- */
UART_HandleTypeDef huart2;

static uint8_t *g_rx_ptr;
static int      g_tx_active;
static const uint8_t *g_tx_ptr;
static uint16_t g_tx_len;

static uint8_t  g_out[200000];
static size_t   g_out_len;
static uint32_t g_tick = 1000;

static int g_fail;
static int g_ok;

HAL_StatusTypeDef HAL_UART_Receive_IT(UART_HandleTypeDef *h, uint8_t *p, uint16_t n)
{
    (void)h; (void)n;
    g_rx_ptr = p;
    return HAL_OK;
}

HAL_StatusTypeDef HAL_UART_Transmit_IT(UART_HandleTypeDef *h, const uint8_t *p, uint16_t n)
{
    (void)h;
    if (g_tx_active) return HAL_BUSY;
    g_tx_ptr = p; g_tx_len = n; g_tx_active = 1;
    return HAL_OK;
}

uint32_t HAL_GetTick(void) { return g_tick++; }
void HAL_GPIO_WritePin(void *port, uint16_t pin, int state) { (void)port; (void)pin; (void)state; }
void HAL_GPIO_Init(void *port, GPIO_InitTypeDef *init) { (void)port; (void)init; }
void stub_set_compare(uint32_t ch, uint32_t v) { (void)ch; (void)v; }

/* 电机桩 */
static int g_last_left, g_last_right, g_stop_count;
void Motor_Init(void) { g_last_left = g_last_right = 0; }
void Motor_SetSpeed(int16_t l, int16_t r) { g_last_left = l; g_last_right = r; }
void Motor_Stop(void) { g_last_left = g_last_right = 0; g_stop_count++; }
void Motor_Forward(void) { Motor_SetSpeed(100, 100); }
void Motor_Backward(void) { Motor_SetSpeed(-100, -100); }

/* ---------------- 硬件动作模拟 ---------------- */
static void hw_push(uint8_t b)
{
    if (!g_rx_ptr) { g_fail++; return; }
    *g_rx_ptr = b;
    HAL_UART_RxCpltCallback(&huart2);
}

static void hw_complete(void)
{
    if (!g_tx_active) return;
    if (g_out_len + g_tx_len <= sizeof(g_out)) { memcpy(&g_out[g_out_len], g_tx_ptr, g_tx_len); g_out_len += g_tx_len; }
    g_tx_active = 0;
    HAL_UART_TxCpltCallback(&huart2);
}

static void pump(void)
{
    int guard = 0;
    for (;;)
    {
        Ble_Poll();
        if (!g_tx_active) break;
        hw_complete();
        if (++guard > 500) { g_fail++; break; }
    }
}

static void feed(const uint8_t *d, size_t n)
{
    for (size_t i = 0; i < n; i++) { hw_push(d[i]); pump(); }
}

/* ---------------- 工具 ---------------- */
static uint8_t xor7(const uint8_t *f)
{
    return (uint8_t)(f[0]^f[1]^f[2]^f[3]^f[4]^f[5]^f[6]);
}

static void make_frame(uint8_t *f, uint8_t seq, int throttle, int steer, uint8_t flags)
{
    f[0] = 0xA5; f[1] = seq; f[2] = (uint8_t)(int8_t)throttle; f[3] = (uint8_t)(int8_t)steer;
    f[4] = flags; f[5] = 0; f[6] = 0; f[7] = xor7(f);
}

/* 从遥测流里把 S2C 帧的 seq 全抽出来 */
static int extract_seqs(uint8_t *seqs, int max)
{
    int n = 0; size_t i = 0;
    while (i + 8 <= g_out_len && n < max)
    {
        if (g_out[i] == 0x5A && xor7(&g_out[i]) == g_out[i + 7])
        {
            seqs[n++] = g_out[i + 1];
            i += 8;
        }
        else i++;
    }
    return n;
}

static void check(const char *name, int cond)
{
    printf("  [%s] %s\n", cond ? "OK  " : "FAIL", name);
    if (cond) g_ok++; else g_fail++;
}

static void reset_all(void)
{
    g_out_len = 0; g_tx_active = 0; g_rx_ptr = NULL;
    g_last_left = g_last_right = 0; g_stop_count = 0;
    huart2.Instance = USART2;      /* 真机上由 MX_USART2_UART_Init 赋值 */
    Ble_Init();
}

static uint32_t g_rng = 0x20261122u;
static uint32_t rnd(void) { g_rng ^= g_rng << 13; g_rng ^= g_rng >> 17; g_rng ^= g_rng << 5; return g_rng; }

/* ---------------- 用例 ---------------- */

int main(void)
{
    uint8_t f[8], s2[8], seqs[64];
    int n;

    printf("ble.c 协议测试（8 字节帧）\n==============================\n");

    printf("\n1) 单帧\n");
    reset_all();
    make_frame(f, 1, 60, 30, 1);
    feed(f, 8);
    n = extract_seqs(seqs, 64);
    check("收到 1 帧遥测，seq=1", n == 1 && seqs[0] == 1);
    check("混控 left=90 right=30", g_last_left == 90 && g_last_right == 30);

    printf("\n2) 逐字节到达\n");
    reset_all();
    make_frame(f, 7, 0, 0, 1);
    feed(f, 8);
    n = extract_seqs(seqs, 64);
    check("仍能拼出 1 帧", n == 1 && seqs[0] == 7);

    printf("\n3) 3 帧粘连\n");
    reset_all();
    {
        uint8_t all[24];
        for (int i = 0; i < 3; i++) make_frame(&all[i * 8], (uint8_t)(10 + i), 10 * (i + 1), 0, 1);
        feed(all, 24);
    }
    n = extract_seqs(seqs, 64);
    check("拆出 3 帧且顺序正确", n == 3 && seqs[0] == 10 && seqs[1] == 11 && seqs[2] == 12);

    printf("\n4) 前面有垃圾字节\n");
    reset_all();
    {
        uint8_t junk[] = {0x00, 0x01, 0x02, 'a', 'b', 'c'};
        feed(junk, sizeof(junk));
        make_frame(f, 3, 20, 5, 1);
        feed(f, 8);
    }
    n = extract_seqs(seqs, 64);
    check("跳过垃圾后收到 1 帧", n == 1 && seqs[0] == 3);

    printf("\n5) 校验错 → 只丢 1 字节并重新对齐\n");
    reset_all();
    {
        uint8_t bad[8], good[8];
        make_frame(bad, 5, 40, 10, 1);
        bad[7] ^= 0xFF;                  /* 破坏校验 */
        make_frame(good, 6, 50, 20, 1);
        feed(bad, 8);
        feed(good, 8);
    }
    n = extract_seqs(seqs, 64);
    check("坏帧被丢弃，好帧被找回", n == 1 && seqs[0] == 6);
    check("记录了 1 次校验失败", Ble_BadChecksum() == 1);

    printf("\n6) 数据区恰好含 0xA5\n");
    reset_all();
    make_frame(f, 9, -91, -91, 1);       /* -91 = 0xA5 */
    feed(f, 8);
    n = extract_seqs(seqs, 64);
    check("不把数据区当帧头", n == 1 && seqs[0] == 9);

    printf("\n7) 随机切分 + 随机内容 300 轮\n");
    {
        int ok = 1;
        for (int round = 0; round < 300 && ok; round++)
        {
            uint8_t stream[8 * 8 + 8];
            uint8_t expect[8];
            int nf = 1 + (int)(rnd() % 8u);
            int sp = 0;

            reset_all();
            for (int i = 0; i < nf; i++)
            {
                expect[i] = (uint8_t)(round * 8 + i);
                make_frame(&stream[sp], expect[i],
                           (int)(rnd() % 201u) - 100, (int)(rnd() % 201u) - 100, 1);
                sp += 8;
            }
            /* 前面插垃圾 */
            {
                uint8_t tmp[8 * 8 + 16];
                int jn = (int)(rnd() % 6u), k = 0;
                for (int i = 0; i < jn; i++) tmp[k++] = (uint8_t)(rnd() & 0xFF);
                memcpy(&tmp[k], stream, (size_t)sp); k += sp;
                memcpy(stream, tmp, (size_t)k); sp = k;
            }
            {
                int pos = 0;
                while (pos < sp)
                {
                    int step = 1 + (int)(rnd() % 6u);
                    if (pos + step > sp) step = sp - pos;
                    feed(&stream[pos], (size_t)step);
                    pos += step;
                }
            }
            n = extract_seqs(seqs, 64);
            if (n != nf) { ok = 0; break; }
            for (int i = 0; i < nf; i++) if (seqs[i] != expect[i]) { ok = 0; break; }
        }
        check("300 轮全部还原正确", ok);
    }

    printf("\n8) 200ms 收不到帧 → 立刻停车\n");
    reset_all();
    make_frame(f, 2, 80, 0, 1);
    feed(f, 8);
    check("先跑起来", g_last_left == 80);
    g_tick += 250;                        /* 模拟 250ms 没有新帧 */
    pump();
    check("超时后电机归零", g_last_left == 0 && g_last_right == 0);
    check("只停一次（有标志位，不会反复停）", g_stop_count == 1);

    printf("\n9) 发送中途来一次串口错误，不能把垃圾字节发出去\n");
    reset_all();
    make_frame(f, 4, 30, 0, 1);
    for (int i = 0; i < 8; i++) hw_push(f[i]);   /* 只收，不推进发送 */
    Ble_Poll();                                   /* 启动一帧遥测发送 */
    check("发送已在进行中", g_tx_active != 0);
    HAL_UART_ErrorCallback(&huart2);              /* 模拟接收溢出/噪声 */
    {
        int guard = 0;
        while (g_tx_active && guard++ < 100) { Ble_Poll(); hw_complete(); }
    }
    n = extract_seqs(seqs, 64);
    check("只发出 8 字节遥测，没有 0x00 洪水", g_out_len == 8 && n == 1 && seqs[0] == 4);
    check("串口错误被记录", Ble_UartErrors() == 1);

    printf("\n10) ESTOP（flags bit1）置 1 → 硬停，优先于油门\n");
    reset_all();
    make_frame(f, 11, 80, 0, 0x02);      /* 油门 80 + 急停位 */
    feed(f, 8);
    check("急停时电机输出为 0", g_last_left == 0 && g_last_right == 0);
    n = extract_seqs(seqs, 64);
    check("仍回遥测，且 flags 带急停位",
          n == 1 && seqs[0] == 11 && (g_out[4] & 0x02) != 0);

    printf("\n11) ESTOP 之后正常帧能恢复控制\n");
    reset_all();
    make_frame(f, 12, 50, 0, 0x00);
    feed(f, 8);
    check("恢复正常输出", g_last_left == 50 && g_last_right == 50);

    printf("\n==============================\n");
    if (g_fail == 0) { printf("全部 %d 项通过 ✅\n", g_ok); return 0; }
    printf("有 %d 项失败 ❌\n", g_fail);
    return 1;
}
