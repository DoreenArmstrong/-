# software —— 软件总览

```
software/
├── protocol.md                 通信协议 v1.3（权威文档，改协议先改这里）
├── android/                    手机 App（Gradle 工程 + 打包成品）
├── firmware/                   车端固件
│   ├── he.ioc                  STM32CubeMX 工程文件
│   ├── Core/Src/               ble.c（协议/链路）、motor.c（电机）、main.c
│   ├── Core/Inc/               ble.h、motor.h
│   ├── protocol_stm32.c/.h     协议参考实现（车端实际代码在 Core/ 里）
│   └── test_protocol.c         参考实现的 gcc 自测（9 组）
├── docs/
│   ├── 车端接口说明_v1.md       与 App 的通信契约（车端视角）
│   └── 项目总结_20261129.md     组内项目现状与分工
└── tools/
    ├── test_ble.c              车端固件主机端单元测试（18 项，不需要硬件）
    ├── framing.py              分帧参考实现（带模糊测试）
    ├── fake_car.py             Python 假车（模拟车端，无车联调用）
    └── test_client.py          假手机（模拟 App）
```

## 车端固件（firmware/Core/）

### ble.c —— 协议与链路

| 功能 | 实现位置 | 说明 |
|---|---|---|
| 接收 | `HAL_UART_RxCpltCallback` | 单字节中断，回调里只喂状态机，不解析 |
| 分帧 | `parser_feed()` | 找 0xA5 帧头；凑满 8 字节才校验；**校验失败只丢 1 字节并重新找帧头**，不会连累后面那帧 |
| 校验 | `xor7()` | 前 7 字节异或 |
| 混控 | `on_frame()` | `left=throttle+steer`、`right=throttle-steer`，限幅 ±100 |
| 急停 | `on_frame()` | `flags bit1` 置 1 → 直接停车，优先于油门 |
| 失联保护 | `Ble_Poll()` | 200ms 无合法帧 → `Motor_Stop()`，遥测 flags bit1 |
| 发送 | `tx_kick()` + `HAL_UART_TxCpltCallback` | 环形缓冲 + 中断发送，全程不阻塞 |
| 调试命令 | `LINK_DEBUG_CHARS` | 字母 F/B/L/R/S 直接控制，方便不接 App 试车 |

### motor.c —— 电机

- 速度 -100~100 映射到 0~1000 的 PWM 比较值（TIM3 1kHz）
- 正转 AIN1=1/AIN2=0，反转 0/1，0 速两脚都拉低（滑行）
- `Motor_HwInit()` 补配 PA7(TIM3_CH2) 和 PB10/PB11，不用改 CubeMX

### 死区补偿

电机在小占空比下不转（死区）。补偿公式：

```
v = 0        → 输出 0
v ≠ 0        → 输出 = sign(v) * (d + |v| * (100 - d) / 100)
```

`d` 是轮子刚开始转的占空比百分比。补偿后 App 端保持线性语义：
0 = 停，1 = 能转的最慢，100 = 满占空比。

参数在 `motor.h`：

```c
#define MOTOR_DEADZONE_FWD   0    /* 前进，标定后改成实测值，如 18 */
#define MOTOR_DEADZONE_REV   0    /* 后退，可能和前进不同 */
```

默认 0 = 不补偿，行为和未加补偿时完全一致。

**标定方法**（车轮架空，约 10 分钟）：

1. 烧录 `d = 0` 的固件
2. App 20Hz 自动重发，摇杆从 0 慢慢往上推
3. 记录轮子刚开始转的那一刻 **App 界面正中间显示的「油门 +XX」数值** → 就是 `d_fwd`
   > ⚠ 不要读摇杆位置百分比：App 摇杆是指数曲线，摇杆推 30% 实际只发约 13%，
   > 读摇杆位置会把 d 标错。顶栏「左/右」是车端回报的实际输出，可交叉验证。
4. 后退方向重复一次 → `d_rev`
5. 把两个数填进 `motor.h`，重新编译烧录

**如果补偿后原地转还是不动**：原地转向时两侧都在低占空比，把 `d` 再加 5 即可。

---

## 引脚分配

| 功能 | 引脚 | 外设 |
|---|---|---|
| 蓝牙 TX | PA2 | USART2_TX |
| 蓝牙 RX | PA3 | USART2_RX |
| 左轮 PWM | PA6 | TIM3_CH1 |
| 右轮 PWM | PA7 | TIM3_CH2 |
| 左轮方向 AIN1 | PB0 | GPIO |
| 左轮方向 AIN2 | PB1 | GPIO |
| 右轮方向 BIN1 | PB10 | GPIO |
| 右轮方向 BIN2 | PB11 | GPIO |
| 调试 LED | PC13 | GPIO |

---

## 手机 App（android/）

纯 Java + 原生 View，零第三方依赖（无 Kotlin/Compose/AndroidX），编译兼容性最高。

| 文件 | 内容 |
|---|---|
| `Protocol.java` | 8 字节帧编解码、异或校验 |
| `FrameParser.java` | 字节流分帧状态机（与车端 parser_feed 同逻辑） |
| `SppLink.java` | 经典蓝牙 SPP，断线自动重连 |
| `UdpLink.java` | UDP 调试通道（连假车） |
| `AxisView.java` | 自绘推杆：死区、松手回中 |
| `MainActivity.java` | 横屏界面、20Hz 定频发包、指数曲线、转向联动/限速、急停、蠕行、圈速计时、诊断面板 |

- 构建：Android Studio 打开 `android/`，或 `gradle assembleDebug`（JDK 17 + SDK 34/35 + Gradle 8.9）
- 成品：`android/dist/CarControl-v0.6.apk`
- 安装与联调步骤：`android/如何安装和运行.md`

---

## 测试

### 车端固件（主机端，不需要单片机）

```bash
gcc firmware/Core/Src/ble.c tools/test_ble.c -I firmware/Core/Inc -o test
./test
```

覆盖：单帧、逐字节、粘包、垃圾前缀、校验错重对齐、数据区含 0xA5、300 轮随机切分、200ms 停车、ESTOP、串口错误不污染发送。共 18 项。

### 协议参考实现（gcc）

```bash
gcc firmware/test_protocol.c firmware/protocol_stm32.c -o t && ./t
```

### 分帧器（Python）

```bash
python tools/framing.py      # 300 轮随机切分模糊测试
```

### 无车联调

```bash
python tools/fake_car.py --gui          # 假车
python tools/fake_car.py --gui --loss 15 --delay 120   # 模拟烂网络
# App 里：连接 → UDP 调试 → 电脑IP:9000
```
