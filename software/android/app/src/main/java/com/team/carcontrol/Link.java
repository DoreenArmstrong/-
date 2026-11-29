package com.team.carcontrol;

/**
 * 传输层抽象。两个实现：
 *   SppLink —— 连 HC-05（经典蓝牙串口），比赛用
 *   UdpLink —— 连电脑上的假车，没车的时候调 UI 用
 *
 * 帧格式完全一样，所以上层的业务代码一份。
 */
public abstract class Link {

    public interface Listener {
        /** 状态变化，比如 "已连接 CAR01"、"连接中断: ..."，用于显示。 */
        void onLinkState(String state);

        /** 收到一帧合法遥测。注意：在后台线程回调。 */
        void onTelemetry(Protocol.Telemetry t);
    }

    protected final FrameParser parser = new FrameParser(Protocol.HEADER_S2C, Protocol.FRAME_LEN);
    protected volatile boolean connected = false;
    private volatile Listener listener;
    /** 最近一帧收到的原始字节，诊断面板用 */
    private volatile String lastRxHex = "--";

    /** 最近一帧收到的原始字节（十六进制），给诊断面板显示 */
    public String getLastRxHex() {
        return lastRxHex;
    }

    /** 校验失败的次数：一直涨说明车端算校验的方式不对，或者串口在丢字节 */
    public int getBadChecksum() {
        return parser.getBadChecksum();
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public boolean isConnected() {
        return connected;
    }

    protected void postState(String state) {
        Listener l = listener;
        if (l != null) {
            l.onLinkState(state);
        }
    }

    /** 收到原始字节后调用，内部负责分帧 + 校验 + 回调。 */
    protected void feed(byte[] data, int n) {
        for (byte[] frame : parser.feed(data, n)) {
            lastRxHex = Protocol.hex(frame);
            Protocol.Telemetry t = Protocol.decodeTelemetry(frame);
            Listener l = listener;
            if (t != null && l != null) {
                l.onTelemetry(t);
            }
        }
    }

    public abstract void connect();

    public abstract void disconnect();

    /** 发送一帧控制数据。返回是否真的发出去了。 */
    public abstract boolean send(byte[] data);

    /** 用于界面显示，比如 "蓝牙 CAR01" / "UDP 192.168.1.5:9000"。 */
    public abstract String describe();
}
