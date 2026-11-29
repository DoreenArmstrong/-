package com.team.carcontrol;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 主界面：横屏，左手油门，右手转向，右上角急停。
 *
 * 设计要点：
 *  - 20Hz 定频发包，不是"手指动了才发"
 *  - 松手（推杆回零）→ 油门归零
 *  - 急停是【自锁】的：点一下锁住，再点一下才解除
 *  - 指数曲线 + 速度-转向联动 + 变化率限制，这三样是窄道上手感的关键
 */
public class MainActivity extends Activity {

    private static final int HZ = 20;
    private static final long PERIOD_MS = 1000 / HZ;

    private static final int C_BG = 0xFF14161A;
    private static final int C_TEXT = 0xFFE6EDF3;
    private static final int C_DIM = 0xFF7A8391;
    private static final int C_GREEN = 0xFF3DDC84;
    private static final int C_RED = 0xFFFF5252;
    private static final int C_AMBER = 0xFFFFC107;
    private static final int C_BLUE = 0xFF4DA3FF;

    private AxisView throttleView;
    private AxisView steerView;
    private TextView tvLink;
    private TextView tvThrottle;
    private TextView tvSteer;
    private TextView tvWheels;
    private TextView tvCarState;
    private TextView tvLat;
    private Button btnEstop;
    private Button btnCrawl;
    private Button btnLap;
    private Button btnConnect;
    private Button btnDiag;
    private TextView tvLap;

    // ---- 诊断相关
    /** 上次收到遥测的时间（连接后有效）。0 = 还没收到过。 */
    private volatile long lastTelemAt = 0;
    /** 是否已为"连上了但没数据"弹过窗（收到数据后重置） */
    private boolean diagNoTelemShown = false;
    /** 自动弹窗节流：10 秒内不重复弹 */
    private long lastDiagAutoAt = 0;

    /**
     * 油门总上限。1.0 = 摇杆推到顶就是 100%。
     * 如果实测发现全油门在这条窄道上太猛（一冲就撞墙），把这里改成 0.6f / 0.7f 再编译。
     * 做成常量而不是按钮：操作手就是你自己，手指本身就是限速器，多一个按钮只是多一个误触点。
     */
    private static final float THROTTLE_CAP = 1.0f;

    private long lapStartAt = 0;
    private boolean lapRunning = false;
    private long lapLastMs = 0;
    private long lapBestMs = -1;

    private volatile float rawThrottle = 0f;
    private volatile float rawSteer = 0f;
    private volatile boolean estop = false;
    private volatile boolean crawl = false;

    private float outThrottle = 0f;
    private float outSteer = 0f;

    private volatile Link link;
    private Link.Listener linkListener;
    private Thread sendThread;
    private volatile boolean running = true;

    private int seq = 0;
    private final long[] sentAt = new long[256];

    private volatile Protocol.Telemetry lastTelemetry;
    private volatile String linkState = "未连接";
    private volatile long rttMs = -1;

    private int winSent = 0;
    private int winRecv = 0;

    // 累计计数 + 最后一帧的原始字节，诊断面板拿来做"证据"
    private volatile int totalSent = 0;
    private volatile int totalRecv = 0;
    private volatile String lastTxHex = "--";
    private float lossPct = 0f;
    private long lastStatAt = 0;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    // ============================================================ 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        buildUi();
        buildListener();
        ensurePermissions();
        startSender();

        uiHandler.postDelayed(uiTick, 120);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 切到后台就立刻松油门（安全第一）
        rawThrottle = 0f;
        rawSteer = 0f;
        if (throttleView != null) throttleView.setValue(0f);
        if (steerView != null) steerView.setValue(0f);
    }

    @Override
    protected void onDestroy() {
        running = false;
        uiHandler.removeCallbacksAndMessages(null);
        disconnectLink();
        super.onDestroy();
    }

    // ============================================================ 界面

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(10), dp(6), dp(10), dp(10));

        // ---- 顶部状态条
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        tvLink = label("● 未连接", 13, C_DIM);
        tvLink.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        bar.addView(tvLink, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tvLat = label("延迟 --  丢包 --", 13, C_DIM);
        bar.addView(tvLat, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        tvWheels = label("  左 -- 右 --", 13, C_DIM);
        bar.addView(tvWheels, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        tvCarState = label("", 13, C_DIM);
        bar.addView(tvCarState, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        btnConnect = new Button(this);
        btnConnect.setText("连接");
        btnConnect.setTextSize(13);
        btnConnect.setAllCaps(false);
        btnConnect.setBackgroundTintList(ColorStateList.valueOf(0xFF2A2F38));
        btnConnect.setTextColor(C_TEXT);
        btnConnect.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showConnectDialog();
            }
        });
        LinearLayout.LayoutParams connectLp = new LinearLayout.LayoutParams(dp(96), dp(38));
        connectLp.setMargins(dp(10), 0, 0, 0);
        bar.addView(btnConnect, connectLp);

        btnDiag = new Button(this);
        btnDiag.setText("诊断");
        btnDiag.setTextSize(13);
        btnDiag.setAllCaps(false);
        btnDiag.setBackgroundTintList(ColorStateList.valueOf(0xFF2A2F38));
        btnDiag.setTextColor(C_TEXT);
        btnDiag.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDiagnosis("诊断结果");
            }
        });
        LinearLayout.LayoutParams diagLp = new LinearLayout.LayoutParams(dp(76), dp(38));
        diagLp.setMargins(dp(8), 0, 0, 0);
        bar.addView(btnDiag, diagLp);

        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- 主体
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        bodyLp.topMargin = dp(6);
        root.addView(body, bodyLp);

        // 左：油门推杆
        throttleView = new AxisView(this, false);
        throttleView.setAccent(C_GREEN);
        throttleView.setListener(new AxisView.Listener() {
            @Override
            public void onValueChanged(AxisView v, float value) {
                rawThrottle = value;
            }
        });
        LinearLayout.LayoutParams thrLp = new LinearLayout.LayoutParams(dp(110),
                ViewGroup.LayoutParams.MATCH_PARENT);
        body.addView(throttleView, thrLp);

        // 中：数字 + 按钮
        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        center.setPadding(dp(12), dp(8), dp(12), dp(8));
        center.setBackgroundColor(0xFF181B21);
        body.addView(center, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        tvThrottle = label("油门  0", 30, C_GREEN);
        tvThrottle.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvThrottle.setGravity(Gravity.CENTER);
        center.addView(tvThrottle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        tvSteer = label("转向  0", 30, C_BLUE);
        tvSteer.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvSteer.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams steerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        steerLp.topMargin = dp(4);
        center.addView(tvSteer, steerLp);

        btnCrawl = new Button(this);
        btnCrawl.setText("蠕行 关");
        btnCrawl.setTextSize(13);
        btnCrawl.setAllCaps(false);
        btnCrawl.setBackgroundTintList(ColorStateList.valueOf(0xFF2A2F38));
        btnCrawl.setTextColor(C_DIM);
        btnCrawl.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                crawl = !crawl;
                btnCrawl.setText(crawl ? "蠕行 开" : "蠕行 关");
                btnCrawl.setTextColor(crawl ? C_AMBER : C_DIM);
                btnCrawl.setBackgroundTintList(ColorStateList.valueOf(
                        crawl ? 0xFF3A3320 : 0xFF2A2F38));
            }
        });
        LinearLayout.LayoutParams crawlLp = new LinearLayout.LayoutParams(dp(120), dp(46));
        crawlLp.topMargin = dp(16);
        center.addView(btnCrawl, crawlLp);

        // 圈速计时（本地辅助，不是官方计时，练习时对参数用）
        tvLap = label("圈速 --.--", 26, C_DIM);
        tvLap.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvLap.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lapLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lapLp.topMargin = dp(16);
        center.addView(tvLap, lapLp);

        btnLap = new Button(this);
        btnLap.setText("计时");
        btnLap.setTextSize(13);
        btnLap.setAllCaps(false);
        btnLap.setBackgroundTintList(ColorStateList.valueOf(0xFF2A2F38));
        btnLap.setTextColor(C_TEXT);
        btnLap.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                long now = SystemClock.elapsedRealtime();
                if (!lapRunning) {
                    lapRunning = true;
                    lapStartAt = now;
                    btnLap.setText("停止");
                    btnLap.setBackgroundTintList(ColorStateList.valueOf(0xFF3A2024));
                } else {
                    lapRunning = false;
                    lapLastMs = now - lapStartAt;
                    if (lapBestMs < 0 || lapLastMs < lapBestMs) {
                        lapBestMs = lapLastMs;
                    }
                    btnLap.setText("计时");
                    btnLap.setBackgroundTintList(ColorStateList.valueOf(0xFF2A2F38));
                }
                refreshLap();
            }
        });
        LinearLayout.LayoutParams lapBtnLp = new LinearLayout.LayoutParams(dp(105), dp(44));
        lapBtnLp.topMargin = dp(8);
        center.addView(btnLap, lapBtnLp);

        // 右：急停 + 转向推杆
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setPadding(dp(10), 0, 0, 0);
        body.addView(right, new LinearLayout.LayoutParams(dp(330),
                ViewGroup.LayoutParams.MATCH_PARENT));

        btnEstop = new Button(this);
        btnEstop.setText("急停");
        btnEstop.setTextSize(22);
        btnEstop.setAllCaps(false);
        btnEstop.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        btnEstop.setTextColor(0xFFFFFFFF);
        btnEstop.setBackgroundTintList(ColorStateList.valueOf(0xFF3A2024));
        btnEstop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                estop = !estop;
                if (estop) {
                    rawThrottle = 0f;
                    rawSteer = 0f;
                    throttleView.setValue(0f);
                    steerView.setValue(0f);
                }
                refreshEstopButton();
            }
        });
        right.addView(btnEstop, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(84)));

        steerView = new AxisView(this, true);
        steerView.setAccent(C_BLUE);
        steerView.setListener(new AxisView.Listener() {
            @Override
            public void onValueChanged(AxisView v, float value) {
                rawSteer = value;
            }
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        stLp.topMargin = dp(10);
        right.addView(steerView, stLp);

        setContentView(root);
        refreshEstopButton();
    }

    private void refreshEstopButton() {
        if (estop) {
            btnEstop.setText("已急停\n点此解除");
            btnEstop.setTextColor(0xFFFFFFFF);
            btnEstop.setBackgroundTintList(ColorStateList.valueOf(C_RED));
        } else {
            btnEstop.setText("急停");
            btnEstop.setTextColor(0xFFFFFFFF);
            btnEstop.setBackgroundTintList(ColorStateList.valueOf(0xFF3A2024));
        }
    }

    // ============================================================ 诊断

    /** 自动弹出（带节流，10 秒内不重复） */
    private void autoShowDiagnosis(String title) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastDiagAutoAt < 10000) {
            return;
        }
        lastDiagAutoAt = now;
        showDiagnosis("⚠ " + title);
    }

    /** 诊断面板：App 能测的自动测，测不了的给出"找谁、查什么"的知识库 */
    private void showDiagnosis(String title) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(buildDiagnosis())
                .setPositiveButton("知道了", null)
                .show();
    }

    private String buildDiagnosis() {
        StringBuilder sb = new StringBuilder();

        // ---- 0. 证据：这一块是用来"撇清关系"的
        //      帧确实发出去了、车回没回、回的东西校验对不对，一眼能看明白
        Link cur = link;
        sb.append("━━━━ 证据 ━━━━\n");
        sb.append("发送 ").append(lastTxHex).append("\n");
        sb.append("接收 ").append(cur == null ? "--" : cur.getLastRxHex()).append("\n");
        sb.append("累计发 ").append(totalSent)
          .append("　收 ").append(totalRecv)
          .append("　校验错 ").append(cur == null ? 0 : cur.getBadChecksum())
          .append("\n\n");

        // ---- 1. 蓝牙开关
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = (bm == null) ? null : bm.getAdapter();
        if (adapter == null) {
            sb.append("❌ 手机不支持蓝牙（几乎不可能）\n")
              .append("   找：嵌硬，换个手机\n\n");
        } else {
            try {
                if (!adapter.isEnabled()) {
                    sb.append("❌ 蓝牙没打开\n")
                      .append("   怎么办：下拉通知栏打开蓝牙开关\n")
                      .append("   找：你自己，10 秒的事\n\n");
                } else {
                    sb.append("✅ 蓝牙已打开\n\n");
                }
            } catch (SecurityException se) {
                sb.append("⚠ 没有权限读蓝牙状态，见下一项\n\n");
            }
        }

        // ---- 2. 权限（Android 12+）
        if (Build.VERSION.SDK_INT >= 31) {
            boolean okC = false;
            boolean okS = false;
            try {
                okC = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED;
                okS = checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                        == PackageManager.PERMISSION_GRANTED;
            } catch (Exception ignored) {
            }
            if (!okC || !okS) {
                sb.append("❌ 蓝牙权限没给全\n")
                  .append("   怎么办：设置 → 应用 → 车控 → 权限 → 允许「附近的设备」\n")
                  .append("   找：你自己，1 分钟的事\n\n");
            } else {
                sb.append("✅ 蓝牙权限正常\n\n");
            }
        }

        // ---- 3. 已配对设备
        if (adapter != null) {
            try {
                if (!adapter.isEnabled()) {
                    sb.append("⚠ 蓝牙没开，配对设备查不了（先开蓝牙）\n\n");
                } else {
                    Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                    if (bonded.isEmpty()) {
                        sb.append("❌ 还没配对任何蓝牙设备\n")
                          .append("   怎么办：设置 → 蓝牙 → 搜索 CAR01 → 配对，密码 1234\n")
                          .append("   搜不到 CAR01 → 找：嵌硬（HC-05 没上电/没进配对模式）\n\n");
                    } else {
                        boolean hasCar = false;
                        for (BluetoothDevice d : bonded) {
                            String n = d.getName();
                            if (n != null && n.toUpperCase().contains("CAR")) {
                                hasCar = true;
                            }
                        }
                        if (!hasCar) {
                            sb.append("⚠ 配对里有设备，但没有叫 CAR 的\n")
                              .append("   车上的 HC-05 还没改名，六个队都叫 HC-05 会连错车\n")
                              .append("   找：嵌硬，按 protocol.md 第 1 节改 AT+NAME=CAR01\n\n");
                        } else {
                            sb.append("✅ 已配对 CAR 设备\n\n");
                        }
                    }
                }
            } catch (SecurityException se) {
                sb.append("⚠ 没权限读配对列表（见上一项权限）\n\n");
            }
        }

        // ---- 4. 连接状态 + 遥测
        Link l = link;
        boolean up = (l != null && l.isConnected());
        if (!up) {
            if (l == null) {
                sb.append("⚠ 还没连接\n   怎么办：点右上角「连接」→「蓝牙（HC-05）」\n\n");
            } else {
                sb.append("⚠ 未连接：").append(linkState).append("\n\n");
            }
        } else {
            sb.append("✅ 已连接：").append(linkState).append("\n\n");

            if (lastTelemAt == 0) {
                sb.append("⏳ 还没收到车回的数据（刚连上，等一下）\n\n");
            } else {
                long since = SystemClock.elapsedRealtime() - lastTelemAt;
                if (since > 3000) {
                    sb.append("❌ 已经 3 秒没收到车的数据\n")
                      .append("   最可能（按顺序查）：\n")
                      .append("   1. 波特率不一致 —— 两边都必须是 9600\n")
                      .append("   2. HC05 的 TX 没接到 STM32 的 RX（要交叉接）\n")
                      .append("   3. 固件里没写回帧的代码\n")
                      .append("   找：嵌软（固件）→ 嵌硬（接线）\n\n");
                } else {
                    sb.append("✅ 正在收到车的数据\n\n");
                }
                if (rttMs > 100) {
                    sb.append("⚠ 延迟 ").append(rttMs).append("ms 偏高\n")
                      .append("   可能：离车太远 / HC-05 天线被电池或手压住 / 现场干扰大\n")
                      .append("   找：嵌硬（天线位置）→ 你自己（站近点）\n\n");
                }
                if (lossPct > 10f) {
                    sb.append("⚠ 丢包 ").append(String.format("%.0f", lossPct)).append("% 偏高\n")
                      .append("   处理同上：靠近车、别挡天线\n\n");
                }
            }

            Protocol.Telemetry t = lastTelemetry;
            if (t != null && t.linkLost()) {
                sb.append("⚠ 车报告「已停」\n")
                  .append("   如果你按了急停 → 再点一下红色「急停」按钮解除\n")
                  .append("   如果没按 → 中间可能断了 200ms 以上，车自己停了\n")
                  .append("   找：嵌软（确认 200ms 保护逻辑）\n\n");
            }
        }

        // ---- 5. App 测不出来的情况（知识库）
        sb.append("━━━━ 车不动的情况，App 测不出 ━━━━\n\n");
        sb.append("■ 连上了、顶栏数字也动，但车不动\n")
          .append("   1. 电机供电不足：USB/充电宝带不动，必须电池直接接 TB6612 的 VM\n")
          .append("   2. TB6612 的 STBY 脚没接 3.3V（悬空 = 待机，四个输出全关）\n")
          .append("   3. 电池负极、驱动板 GND、STM32 GND 没连一起\n")
          .append("   找：嵌硬\n\n");
        sb.append("■ 摇杆推前段车不动，推到某点突然冲\n")
          .append("   电机死区没补偿（车端文档自己写的是「未标定」）\n")
          .append("   找：嵌软，按 protocol.md 做死区补偿\n\n");
        sb.append("■ 车一冲一停、一顿一顿\n")
          .append("   电机输出跟着收包走。要改成：控制量存变量 + 100Hz 定时器刷 PWM\n")
          .append("   找：嵌软\n\n");
        sb.append("■ 车老是往一边偏\n")
          .append("   左右电机转速有差异（TT 马达常见）\n")
          .append("   找：嵌软做单侧补偿；或者告诉我，我在 App 里加转向微调\n\n");
        sb.append("■ 开着开着突然断线\n")
          .append("   大概率是电机启动瞬间把电源拉垮，HC-05 掉电重启\n")
          .append("   找：嵌硬，电机电源和单片机/蓝牙电源要分开走\n");

        return sb.toString();
    }

    private void refreshLap() {
        if (tvLap == null) {
            return;
        }
        if (lapRunning) {
            tvLap.setText("圈速 " + fmtMs(SystemClock.elapsedRealtime() - lapStartAt));
            tvLap.setTextColor(C_GREEN);
        } else if (lapLastMs > 0) {
            String best = (lapBestMs > 0) ? "   最佳 " + fmtMs(lapBestMs) : "";
            tvLap.setText(fmtMs(lapLastMs) + best);
            tvLap.setTextColor(C_TEXT);
        } else {
            tvLap.setText("圈速 --.--");
            tvLap.setTextColor(C_DIM);
        }
    }

    /** 秒.百分秒；超过一分钟显示 m:ss.cc */
    private static String fmtMs(long ms) {
        long totalSec = ms / 1000;
        long cs = (ms % 1000) / 10;
        if (totalSec >= 60) {
            return String.format("%d:%02d.%02d", totalSec / 60, totalSec % 60, cs);
        }
        return String.format("%d.%02d", totalSec, cs);
    }

    private TextView label(String text, int sp, int color) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        v.setTextColor(color);
        return v;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    // ============================================================ 发包

    private void buildListener() {
        linkListener = new Link.Listener() {
            @Override
            public void onLinkState(String state) {
                linkState = state;
                // 连接失败/中断时自动弹诊断（后台线程回调，切到主线程）
                if (state.contains("中断") || state.contains("失败") || state.contains("权限")) {
                    final String msg = state;
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            autoShowDiagnosis(msg);
                        }
                    });
                }
            }

            @Override
            public void onTelemetry(Protocol.Telemetry t) {
                lastTelemetry = t;
                lastTelemAt = SystemClock.elapsedRealtime();
                long t0 = sentAt[t.seq];
                if (t0 > 0) {
                    rttMs = SystemClock.elapsedRealtime() - t0;
                    sentAt[t.seq] = 0;
                }
                winRecv++;
                totalRecv++;
            }
        };
    }

    private void startSender() {
        running = true;
        sendThread = new Thread(new Runnable() {
            @Override
            public void run() {
                long next = SystemClock.elapsedRealtime();
                while (running) {
                    long now = SystemClock.elapsedRealtime();
                    if (now < next) {
                        try {
                            Thread.sleep(Math.min(5, next - now));
                        } catch (InterruptedException e) {
                            return;
                        }
                        continue;
                    }
                    if (now - next > 200) {
                        next = now + PERIOD_MS;   // 卡顿后不要疯狂补发
                    }
                    next += PERIOD_MS;
                    tick();
                }
            }
        }, "tx-20hz");
        sendThread.start();
    }

    /** 每 50ms 执行一次：输入整形 → 组帧 → 发送。 */
    private void tick() {
        // 1. 指数曲线：中心细腻、边缘激进
        float t = expo(rawThrottle) * THROTTLE_CAP;
        // 蠕行在 App 端乘系数（车端目前不解析 flags，不能指望它）
        if (crawl) {
            t *= 0.30f;
        }
        // 2. 速度-转向联动：速度越高，允许的最大转向越小
        float maxSteer = 1.0f - 0.45f * Math.max(0f, t);
        float s = expo(rawSteer) * maxSteer;
        // 3. 变化率限制：禁止一帧内满舵反打
        outThrottle = slew(outThrottle, t, 0.15f);
        outSteer = slew(outSteer, s, 0.30f);

        Link l = link;
        boolean up = (l != null && l.isConnected());
        if (!up) {
            return;
        }

        int flags = 0;
        int thr = 0;
        int st = 0;
        if (!estop) {
            flags |= Protocol.FLAG_ARM;
            thr = Math.round(outThrottle * 100f);
            st = Math.round(outSteer * 100f);
            // 注意：不再置 CRAWL 位。车端当前不解析 flags，如果哪天它加了 CRAWL 解析，
            // 会和 App 端的 ×0.3 叠加成 0.09，所以只保留 App 端一处。
        } else {
            flags |= Protocol.FLAG_ESTOP;
        }

        byte[] frame = Protocol.encodeControl(seq, thr, st, flags);
        sentAt[seq] = SystemClock.elapsedRealtime();
        l.send(frame);
        lastTxHex = Protocol.hex(frame);
        seq = (seq + 1) & 0xFF;
        winSent++;
        totalSent++;
    }

    private static float expo(float x) {
        if (x == 0f) {
            return 0f;
        }
        float a = (float) Math.pow(Math.abs(x), 1.7);
        return x > 0 ? a : -a;
    }

    private static float slew(float cur, float target, float maxDelta) {
        float d = target - cur;
        if (d > maxDelta) d = maxDelta;
        if (d < -maxDelta) d = -maxDelta;
        return cur + d;
    }

    // ============================================================ 界面刷新

    private final Runnable uiTick = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            if (!isFinishing()) {
                uiHandler.postDelayed(this, 150);
            }
        }
    };

    private void refreshUi() {
        Link l = link;
        boolean up = (l != null && l.isConnected());

        // 统计窗口：每 1 秒算一次丢包率
        long now = SystemClock.elapsedRealtime();
        if (lastStatAt == 0) {
            lastStatAt = now;
        } else if (now - lastStatAt >= 1000) {
            if (winSent > 0) {
                lossPct = (1f - (float) winRecv / winSent) * 100f;
                if (lossPct < 0f) lossPct = 0f;
            }
            winSent = 0;
            winRecv = 0;
            lastStatAt = now;
        }

        // 连接状态
        tvLink.setText((up ? "● " : "○ ") + linkState);
        tvLink.setTextColor(up ? C_GREEN : C_DIM);

        // 延迟 / 丢包
        String rttText = (rttMs < 0 || !up) ? "--" : String.valueOf(rttMs);
        tvLat.setText("延迟 " + rttText + "ms  丢包 " + String.format("%.1f", lossPct) + "%");
        tvLat.setTextColor(lossPct > 5f ? C_AMBER : C_DIM);

        // 车端回传的是混控后的左右轮实际输出（不是速度/电压，因为没有传感器）
        Protocol.Telemetry t = lastTelemetry;
        if (t != null && up) {
            tvWheels.setText(String.format("  左%+4d 右%+4d", t.left, t.right));
            tvWheels.setTextColor(C_DIM);
            if (t.linkLost()) {
                // bit1 = 已停车：可能是 200ms 失联保护，也可能是我按了急停
                tvCarState.setText("  车已停");
                tvCarState.setTextColor(C_RED);
            } else {
                tvCarState.setText("  链路正常");
                tvCarState.setTextColor(C_DIM);
            }
        } else {
            tvWheels.setText("  左 -- 右 --");
            tvCarState.setText("");
        }

        // 实际发出去的指令（不是摇杆位置）
        int thr = Math.round(outThrottle * 100f);
        int st = Math.round(outSteer * 100f);
        if (estop) {
            thr = 0;
            st = 0;
        }
        tvThrottle.setText(String.format("油门 %+4d", thr));
        tvSteer.setText(String.format("转向 %+4d", st));
        tvThrottle.setTextColor(estop ? C_RED : C_GREEN);

        refreshLap();

        // 连上了但 3 秒没收到任何数据 → 自动弹诊断
        if (up && SystemClock.elapsedRealtime() - lastTelemAt > 3000) {
            if (!diagNoTelemShown) {
                diagNoTelemShown = true;
                autoShowDiagnosis("连上了，但车端没回数据");
            }
        } else if (lastTelemAt > 0) {
            diagNoTelemShown = false;
        }
    }

    // ============================================================ 连接

    private void showConnectDialog() {
        final String[] items = {"蓝牙（HC-05）", "UDP 调试（连假车）", "断开"};
        new AlertDialog.Builder(this)
                .setTitle("连接方式")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) {
                            pickBluetoothDevice();
                        } else if (which == 1) {
                            askUdpAddress();
                        } else {
                            disconnectLink();
                        }
                    }
                })
                .show();
    }

    private void pickBluetoothDevice() {
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            ensurePermissions();
            toastDialog("请先允许蓝牙权限，然后再点一次连接");
            return;
        }

        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        final BluetoothAdapter adapter = (bm == null) ? null : bm.getAdapter();
        if (adapter == null) {
            toastDialog("这台手机不支持蓝牙");
            return;
        }
        if (!adapter.isEnabled()) {
            toastDialog("蓝牙没打开，请先在系统里打开蓝牙");
            return;
        }

        List<BluetoothDevice> devices = new ArrayList<>();
        List<String> names = new ArrayList<>();
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            for (BluetoothDevice d : bonded) {
                String name = d.getName();
                if (name == null) {
                    name = "(未命名)";
                }
                devices.add(d);
                names.add(name + "\n" + d.getAddress());
            }
        } catch (SecurityException e) {
            toastDialog("没有读取已配对设备的权限");
            return;
        }

        if (devices.isEmpty()) {
            toastDialog("还没有配对的设备。\n请先去系统蓝牙设置里配对 HC-05，再回来点连接。");
            return;
        }

        final String[] arr = names.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("选择已配对的车")
                .setItems(arr, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        BluetoothDevice d = devices.get(which);
                        connectLink(new SppLink(adapter, d, arr[which].split("\n")[0]));
                    }
                })
                .show();
    }

    private void askUdpAddress() {
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setText("192.168.1.100:9000");
        // 默认全选：直接打字就是替换，不用先删一遍（删不干净会把地址拼坏）
        et.setSelectAllOnFocus(true);
        et.selectAll();

        new AlertDialog.Builder(this)
                .setTitle("假车地址（电脑的局域网 IP:端口）")
                .setView(et)
                .setPositiveButton("连接", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String s = et.getText().toString().trim();
                        String host = s;
                        int port = 9000;
                        int c = s.lastIndexOf(':');
                        if (c > 0) {
                            host = s.substring(0, c).trim();
                            try {
                                port = Integer.parseInt(s.substring(c + 1).trim());
                            } catch (Exception e) {
                                port = -1;
                            }
                        }
                        // 先校验格式。否则拼错的地址会走到 InetAddress.getByName() 去做 DNS，
                        // 失败后抛出的异常信息可能是空的，界面上只会显示"失败: null"。
                        if (!host.matches("\\d{1,3}(\\.\\d{1,3}){3}") || port < 1 || port > 65535) {
                            toastDialog("地址格式不对。\n\n应该像这样：192.168.1.100:9000\n\n前面是电脑的 IP（用 ipconfig 查），后面是端口。");
                            return;
                        }
                        connectLink(new UdpLink(host, port));
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void connectLink(Link newLink) {
        disconnectLink();
        link = newLink;
        link.setListener(linkListener);
        linkState = "连接中…";
        lastTelemAt = 0;
        diagNoTelemShown = false;
        resetStats();
        newLink.connect();
    }

    private void disconnectLink() {
        Link l = link;
        link = null;
        if (l != null) {
            l.setListener(null);
            try {
                l.disconnect();
            } catch (Exception ignored) {
            }
        }
        linkState = "未连接";
        rttMs = -1;
        lastTelemetry = null;
        resetStats();
    }

    private void resetStats() {
        winSent = 0;
        winRecv = 0;
        totalSent = 0;
        totalRecv = 0;
        lastTxHex = "--";
        lossPct = 0f;
        lastStatAt = 0;
        for (int i = 0; i < sentAt.length; i++) {
            sentAt[i] = 0;
        }
    }

    private void toastDialog(String msg) {
        new AlertDialog.Builder(this)
                .setMessage(msg)
                .setPositiveButton("知道了", null)
                .show();
    }

    // ============================================================ 权限

    private void ensurePermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            List<String> need = new ArrayList<>();
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_SCAN);
            }
            if (!need.isEmpty()) {
                requestPermissions(need.toArray(new String[0]), 42);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 42) {
            for (int r : grantResults) {
                if (r != PackageManager.PERMISSION_GRANTED) {
                    toastDialog("没有蓝牙权限就连不上车，请到系统设置里手动允许");
                    return;
                }
            }
        }
    }
}
