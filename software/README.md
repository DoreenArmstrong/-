# software/ —— 软件

```
software/
├── protocol.md          通信协议 v1.2（唯一权威文档，改协议先改这里）
├── android/             Android 控制端（Gradle 工程）
│   ├── app/src/main/java/com/team/carcontrol/
│   │   ├── Protocol.java      帧编解码
│   │   ├── FrameParser.java   字节流分帧状态机
│   │   ├── Link.java          传输层抽象
│   │   ├── SppLink.java       经典蓝牙 SPP（HC-05）
│   │   ├── UdpLink.java       UDP 调试通道
│   │   ├── AxisView.java      自绘推杆控件
│   │   └── MainActivity.java  主界面 + 20Hz 发包
│   └── dist/            打包好的 APK
├── firmware/            车端实现
│   ├── 协议-车端实现.md      给嵌入软件同学的集成说明
│   ├── protocol_stm32.h/.c  分帧状态机 + 差速混控
│   └── test_protocol.c      9 组单元测试
└── tools/               联调工具（不需要硬件）
    ├── framing.py           分帧参考实现（带模糊测试）
    ├── fake_car.py          Python 假车（模拟车端）
    └── test_client.py       假手机（模拟 App）
```

## 三条使用路径

| 你想做什么 | 用什么 |
|---|---|
| 改手机端 | `android/`，Android Studio 打开即可 |
| 写/改车端固件 | `firmware/`，把 `protocol_stm32.c/.h` 拷进工程 |
| 没硬件也能调 | `tools/fake_car.py` + App 的 UDP 模式 |

## 跑一下工具

```bash
# 假车（图形界面）
python tools/fake_car.py --gui

# 模拟现场烂网络：15% 丢包 + 120ms 延迟
python tools/fake_car.py --gui --loss 15 --delay 120

# 分帧器自测
python tools/framing.py
```

## 车端测试

```bash
cd firmware
gcc -std=c11 -Wall -Wextra -o test_protocol test_protocol.c protocol_stm32.c
./test_protocol
```
