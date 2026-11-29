package com.team.carcontrol;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;

/**
 * UDP 链路 —— 只用于调试：连电脑上跑的 software/tools/fake_car.py。
 * 比赛不用这个，比赛用 SppLink。
 *
 * 有这个是为了让你在还没有车的时候就能把界面和手感调出来。
 */
public class UdpLink extends Link {

    private final String host;
    private final int port;

    private volatile DatagramSocket socket;
    private volatile InetAddress addr;
    private volatile boolean running = false;
    private Thread rxThread;

    public UdpLink(String host, int port) {
        this.host = host;
        this.port = port;
    }

    @Override
    public String describe() {
        return "UDP " + host + ":" + port;
    }

    @Override
    public void connect() {
        if (running) {
            return;
        }
        running = true;
        postState("正在连接 " + host + ":" + port + " …");
        // 必须放在子线程：InetAddress.getByName() 可能触发 DNS，
        // 在主线程做会被 Android 判定为 NetworkOnMainThreadException，
        // 而这个异常的 message 是 null，界面上只会显示"失败: null"，很难查。
        rxThread = new Thread(this::setupThenReceive, "udp-link");
        rxThread.start();
    }

    private void setupThenReceive() {
        try {
            addr = InetAddress.getByName(host);
            DatagramSocket s = new DatagramSocket();
            s.setSoTimeout(200);
            socket = s;
            connected = true;
            postState("UDP → " + host + ":" + port);
        } catch (Exception e) {
            connected = false;
            running = false;
            String extra = (e.getMessage() == null) ? "" : (": " + e.getMessage());
            postState("UDP 打开失败 " + e.getClass().getSimpleName() + extra);
            return;
        }
        rxLoop();
    }

    private void rxLoop() {
        byte[] buf = new byte[256];
        while (running) {
            try {
                DatagramSocket s = socket;
                if (s == null) {
                    break;
                }
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                feed(p.getData(), p.getLength());
            } catch (SocketTimeoutException te) {
                // 正常，继续等
            } catch (Exception e) {
                break;
            }
        }
        connected = false;
    }

    @Override
    public void disconnect() {
        running = false;
        connected = false;
        DatagramSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
        postState("已断开");
    }

    @Override
    public boolean send(byte[] data) {
        DatagramSocket s = socket;
        InetAddress a = addr;
        if (s == null || a == null || !connected) {
            return false;
        }
        try {
            s.send(new DatagramPacket(data, data.length, a, port));
            return true;
        } catch (Exception e) {
            connected = false;
            return false;
        }
    }
}
