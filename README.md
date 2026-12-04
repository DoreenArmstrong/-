# 蓝牙小车 · 26秋

一台手机 App 遥控的差速小车：手机通过经典蓝牙 SPP 发送 8 字节定长帧，车端 STM32F103C8T6 解析后驱动 TB6612 控制左右轮，实现前进、后退、左转、右转、停止。

比赛：单圈竞速，遥控跑完赛道，用时短者胜。

---

## 团队成员与分工

> 规则要求：按成员逐一写明**实际完成的工作、对应文件或模块、主要贡献**，不能只写"参与""协助"。

| 成员 | 负责方向 | 具体工作 | 对应文件 / 目录 |
|---|---|---|---|
| 陈梓立、张凌悦 | **车端固件** | STM32 固件：USART2 单字节中断收发（无轮询阻塞）、8 字节分帧状态机（校验失败只丢 1 字节重新对齐）、异或校验、差速混控、200ms 失联停车、ESTOP 急停（实测油门 80 + 急停位 → 输出 0）、遥测回帧（实测 `5A 01 32 32 01 00 00 5A`）、上电自检（左轮 1s → 右轮 1s）、死区补偿（参数待标定）；主机端单元测试 18 项全过（含 300 轮随机切分） | `software/firmware/Core/Src/{ble,motor,main}.c`、`software/tools/test_ble.c` |
| 黄舜祺 | **手机 App** | 设计 8 字节通信协议 v1.3；实现蓝牙 SPP 连接（断线自动重连、安全/不安全双尝试）、字节流分帧解析、20Hz 定频发帧、指数曲线 + 速度-转向联动 + 变化率限制、ESTOP 急停自锁、蠕行、圈速计时、延迟/丢包统计、**诊断面板**（自动检测蓝牙/权限/配对/连接/遥测故障并提示找谁修）；联调工具（Python 假车、分帧器模糊测试、C 参考实现）；与车端对齐协议并修复校验和取反等问题 | `software/protocol.md`、`software/android/`、`software/tools/` |
| 陈睿 | **硬件** | 元器件选型、电路连接、TB6612 与电机接线、供电方案（电机直连 VM、主控降压 5V）、**自绘 PCB（原理图 + 布局，嘉立创EDA 专业版）** | `hardware/`、`hardware/pcb/` |
| 陆相作 | **结构** | 车架设计（SolidWorks：底板、马达固定板、电池固定板、整机装配体）、电机与电池固定、尺寸控制（236×150mm，规则限 250×250mm 且车轮不计入） | `structure/`、`structure/model/` |

> 每人至少写 2~3 句具体做过什么，附上能点开的文件路径。

---

## 手机 App 具体贡献（评审可点开逐条核对）

源码：`software/android/app/src/main/java/com/team/carcontrol/`

| 文件 | 实现内容 |
|---|---|
| `Protocol.java` | 8 字节帧编解码、异或校验、int8 有符号处理、遥测 flags 解析 |
| `FrameParser.java` | 蓝牙字节流分帧状态机；校验失败只丢 1 字节重新对齐，避免连带丢帧（蓝牙 SPP 是字节流，一次 read ≠ 一帧） |
| `SppLink.java` | 经典蓝牙 SPP（`BluetoothSocket`/RFCOMM），断线自动重连，安全/不安全连接双尝试兼容 HC-05 克隆板 |
| `UdpLink.java` | UDP 调试通道，无车时连电脑上的假车联调（连接逻辑放子线程，避免 NetworkOnMainThread） |
| `AxisView.java` | 自绘推杆控件：死区、松手回中动画、指数曲线 |
| `MainActivity.java` | 横屏界面、20Hz 定频发包（非"手指动了才发"）、指数曲线、速度-转向联动、转向变化率限制、急停自锁（ESTOP bit1）、蠕行、圈速计时、延迟/丢包统计、诊断面板 |

协议文档：`software/protocol.md`（v1.3，与车端接口说明一致）；车端参考实现：`software/firmware/protocol_stm32.c/.h`（9 组 gcc 测试全过）。

已编译成品：`software/android/dist/CarControl-v0.6.apk`（minSdk 26，零第三方依赖，25KB）。

---

## 系统架构

```
手机 App
   │  经典蓝牙 SPP（HC-05，9600 8N1）
   ▼
HC-05 模块
   │  USART2：PA2=TX / PA3=RX
   ▼
STM32F103C8T6  ──── TIM3 PWM ────▶  TB6612FNG  ────▶  左电机 AO1/AO2
   │                              │                  └▶  右电机 BO1/BO2
   └──── 方向脚 PB0/PB1/PB10/PB11 ┘
```

| 项 | 值 |
|---|---|
| MCU | STM32F103C8T6，72MHz（HSE 8MHz × 9） |
| 蓝牙 | HC-05，经典蓝牙 SPP（非 BLE），名称 `CAR01`，密码 `1234` |
| 串口 | USART2，9600，8N1，无流控 |
| 电机驱动 | TB6612FNG，PWM 1kHz |
| 供电 | 锂电池经 TB6612 的 VM 给电机；单片机 5V 供电 |

---

## 通信协议（摘要）

8 字节定长帧，双向：

```
[0] 帧头   手机→车 0xA5，车→手机 0x5A
[1] seq    序号，原样回传
[2] 油门   int8，-100~100（负数倒车）
[3] 转向   int8，-100~100（正数右转）
[4] flags  bit1 = ESTOP 急停
[5] 保留
[6] 保留
[7] 校验 = 前 7 字节异或
```

- `left = clamp(throttle + steer)`，`right = clamp(throttle - steer)`；油门为 0 且转向非 0 时原地转向（窄道脱困）
- **200ms 收不到合法帧 → 立即停车**（安全底线，只在车端实现才有效）
- 每收到一帧回一帧遥测（seq / 左轮 / 右轮 / flags），手机据此算延迟和丢包率

完整定义见 [`software/protocol.md`](software/protocol.md) 和 [`software/docs/车端接口说明_v1.md`](software/docs/车端接口说明_v1.md)。

---

## 目录结构

```
.
├── README.md
├── software/
│   ├── protocol.md            通信协议 v1.3（权威文档）
│   ├── android/               手机 App 工程 + 打包成品
│   ├── firmware/              车端固件（Core/）+ 协议参考实现
│   ├── docs/                  车端接口说明、项目总结
│   └── tools/                 主机端测试、Python 假车联调工具
├── hardware/                  元器件清单、接线表、PCB 工程（嘉立创EDA，pcb/）
├── structure/                 车架 SolidWorks 模型（model/）、装配说明
└── docs/                      组内协调文档
```

---

## 构建与烧录

### 车端固件

1. 用 STM32CubeMX 打开 `software/firmware/he.ioc`，生成 MDK-ARM 工程
2. 把 `software/firmware/Core/Src` 下的 `ble.c`、`motor.c`、`main.c` 覆盖进生成的工程
3. 把 `Core/Inc` 下的 `ble.h`、`motor.h` 放到对应位置
4. Keil 中编译（F7），ST-Link 下载（F8）

> 注意：`main.c` 里所有自定义代码都在 `USER CODE BEGIN/END` 区块内，CubeMX 重新生成不会覆盖。

### 手机 App

需要 JDK 17 + Android SDK（platform-35 / build-tools 34）+ Gradle 8.9，或直接用 Android Studio 打开 `software/android/`。

```bash
cd software/android
gradle assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

完整步骤（含手机端蓝牙配对、权限设置）见 [`software/android/如何安装和运行.md`](software/android/如何安装和运行.md)。

---

## 没有车也能联调

车端和 App 可以各自独立开发验证：

```bash
# 电脑上跑一个"假车"（模拟车端行为，含 200ms 看门狗、丢包/延迟注入）
cd software/tools
python fake_car.py --gui

# App 里：连接 → UDP 调试 → 输入电脑 IP:9000
```

分帧器自测（300 轮随机切分/粘包/垃圾字节）：`python software/tools/framing.py`

车端协议参考实现自测（gcc，9 组）：`gcc software/firmware/test_protocol.c software/firmware/protocol_stm32.c -o t && ./t`

---

## 比赛信息

| 项 | 内容 |
|---|---|
| 比赛日期 | 12 月 6 日 |
| 形式 | 单圈竞速，每队两次计时机会，取较好成绩 |
| 计时方式 | 越线开始、再次越线结束 |
| 尺寸限制 | 除车轮外，平面投影 ≤ 250mm × 250mm |
| 外部干预 | 用手碰车每次罚 7 秒，3 次作废该次成绩 |
| 仓库要求 | Public；根目录含 software/、hardware/、structure/；README 按成员写明具体工作 |

**时间节点：12/5 前提交仓库；12/6 比赛。**
