package com.team.carcontrol;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;

/**
 * 经典蓝牙 SPP 链路（HC-05）。
 *
 * 注意：HC-05 是【经典蓝牙 / SPP】，不是 BLE。用 BluetoothSocket，不是 GATT。
 * 断线会自动重连，因为比赛时蓝牙掉一下是常事。
 */
public class SppLink extends Link {

    /** SPP 标准 UUID */
    private static final UUID SPP_UUID =
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private final BluetoothAdapter adapter;
    private final BluetoothDevice device;
    private final String label;

    private volatile BluetoothSocket socket;
    private volatile OutputStream out;
    private volatile boolean running = false;
    private Thread ioThread;

    public SppLink(BluetoothAdapter adapter, BluetoothDevice device, String label) {
        this.adapter = adapter;
        this.device = device;
        this.label = label;
    }

    @Override
    public String describe() {
        return "蓝牙 " + label;
    }

    @Override
    public void connect() {
        if (running) {
            return;
        }
        running = true;
        ioThread = new Thread(this::ioLoop, "spp-link");
        ioThread.start();
    }

    @Override
    public void disconnect() {
        running = false;
        connected = false;
        closeSocket();
        Thread t = ioThread;
        if (t != null) {
            t.interrupt();
        }
        postState("已断开");
    }

    @Override
    public boolean send(byte[] data) {
        OutputStream o = out;
        if (o == null || !connected) {
            return false;
        }
        try {
            o.write(data);
            o.flush();
            return true;
        } catch (IOException e) {
            connected = false;
            return false;
        }
    }

    private void ioLoop() {
        byte[] buf = new byte[256];
        while (running) {
            try {
                postState("正在连接 " + label + " …");
                try {
                    adapter.cancelDiscovery();
                } catch (Exception ignored) {
                    // 没权限时就算了，不影响连接
                }

                BluetoothSocket s = openConnectedSocket();
                socket = s;
                out = s.getOutputStream();
                connected = true;
                postState("已连接 " + label);

                InputStream in = s.getInputStream();
                while (running) {
                    int n = in.read(buf);
                    if (n < 0) {
                        break;
                    }
                    if (n > 0) {
                        feed(buf, n);
                    }
                }
                if (running) {
                    postState("连接已断开");
                }
            } catch (SecurityException se) {
                postState("缺少蓝牙权限，请允许后重试");
            } catch (Exception e) {
                postState("连接中断: " + e.getMessage());
            } finally {
                connected = false;
                out = null;
                closeSocket();
            }

            if (!running) {
                break;
            }
            try {
                Thread.sleep(1000);     // 1 秒后自动重连
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    /**
     * 先试"安全连接"，失败再试"不安全连接"。
     * 很多 HC-05 克隆板只支持其中一种，两个都试能少踩一半的坑。
     */
    private BluetoothSocket openConnectedSocket() throws IOException {
        try {
            BluetoothSocket s = device.createRfcommSocketToServiceRecord(SPP_UUID);
            try {
                s.connect();
                return s;
            } catch (IOException e) {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        } catch (Exception ignored) {
        }

        BluetoothSocket s2 = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
        s2.connect();
        return s2;
    }

    private void closeSocket() {
        BluetoothSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
