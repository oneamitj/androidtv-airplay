package com.arcwise.airplay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/** AirPlay 接收前台服务：启动 C 运行时，用 NsdManager 注册 _raop/_airplay 服务 */
public class AirPlayService extends Service implements NativeBridge.Listener {

    private static final String CHANNEL = "airplay";
    private static final int NOTIF_ID = 2;
    /** NsdManager 注册无响应的兜底超时：部分电视 ROM 的 NsdManager 回调永不到达 */
    private static final long REGISTER_TIMEOUT_MS = 15000;
    public static volatile boolean running;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener raopListener, airplayListener;
    /** NsdManager 注册结果：0=等待回调 1=成功 -1=失败 */
    private volatile int raopState, airplayState;
    private volatile String serviceName;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable registerTimeout;

    public static void start(Context context) {
        Intent intent = new Intent(context, AirPlayService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        /* 开机自启后用户再打开界面时会重复进入：服务已在运行且就绪时不重置状态 */
        boolean fresh = !running;
        KeepAliveJob.schedule(this);
        running = true;
        startForeground(NOTIF_ID, notif(getString(R.string.initializing)));
        NativeBridge.setListener(this);
        /* 后台服务在会话接入时自动唤起画面（Android 10+ 后台启动 Activity 需 appops 授予悬浮窗权限） */
        NativeBridge.setSessionListener(() -> {
            try {
                Intent ui = new Intent(this, MirrorActivity.class);
                ui.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(ui);
            } catch (Exception e) {
                android.util.Log.e("AirPlay", "could not bring up the mirror screen", e);
            }
        });

        String name = intent != null ? intent.getStringExtra("name") : null;
        String mac = intent != null ? intent.getStringExtra("mac") : null;
        /* 名称优先级：文件覆盖（filesDir/airplay_name）> intent extra > 默认 */
        if (name == null) name = readSmallFile("airplay_name");
        if (name == null) name = defaultName();
        mac = mac != null ? mac : loadOrMakeMac();
        serviceName = name;
        currentName = name;

        NativeBridge.nativeSetInfo(name, mac, VideoSink.isH265Supported());
        NativeBridge.nativeSetFilesDir(getFilesDir().getAbsolutePath());
        /* Optional manual lip-sync trim in ms (+ = sound later): echo -n 40 > files/av_offset_ms */
        try { String t = readSmallFile("av_offset_ms"); AudioSink.trimMs = t != null ? Integer.parseInt(t) : 0; } catch (NumberFormatException ignored) { }
        if (fresh || NativeBridge.getServiceState() == NativeBridge.STATE_FAILED) {
            raopState = 0;
            airplayState = 0;
            NativeBridge.setServiceState(NativeBridge.STATE_STARTING);
        }
        if (NativeBridge.nativeStart() != 0) {
            running = false;
            android.util.Log.e("AirPlay", "native AirPlay service failed to start");
            NativeBridge.setServiceState(NativeBridge.STATE_FAILED);
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        armRegisterTimeout();
        return START_STICKY;
    }

    /** 注册迟迟无回调时兜底置失败，让等待界面给出可操作提示而不是永远"初始化" */
    private void armRegisterTimeout() {
        if (registerTimeout != null) mainHandler.removeCallbacks(registerTimeout);
        registerTimeout = () -> {
            if (raopState == 0 || airplayState == 0) {
                android.util.Log.e("AirPlay", "mDNS registration timed out: NsdManager did not answer (network or ROM problem)");
                NativeBridge.setServiceState(NativeBridge.STATE_FAILED);
                nm().notify(NOTIF_ID, notif(getString(R.string.notif_failed)));
            }
        };
        mainHandler.postDelayed(registerTimeout, REGISTER_TIMEOUT_MS);
    }

    /** 汇总两路 NsdManager 注册结果：双成功→就绪；任一失败且另一路已有结论→失败 */
    private void onNsdResult(String type, int state) {
        if ("_raop._tcp.".equals(type)) raopState = state; else airplayState = state;
        if (raopState == 0 || airplayState == 0) return;   /* 还有一路没结论 */
        if (registerTimeout != null) mainHandler.removeCallbacks(registerTimeout);
        if (raopState == 1 && airplayState == 1) {
            NativeBridge.setServiceState(NativeBridge.STATE_READY);
            String n = serviceName;
            nm().notify(NOTIF_ID, notif(getString(R.string.notif_running, n != null ? n : "")));
        } else {
            NativeBridge.setServiceState(NativeBridge.STATE_FAILED);
            nm().notify(NOTIF_ID, notif(getString(R.string.notif_failed)));
        }
    }

    private NotificationManager nm() { return (NotificationManager) getSystemService(NOTIFICATION_SERVICE); }

    private Notification notif(String text) {
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm().createNotificationChannel(new NotificationChannel(CHANNEL, "AirPlay", NotificationManager.IMPORTANCE_MIN));
            builder = new Notification.Builder(this, CHANNEL);
        } else {
            builder = new Notification.Builder(this);
        }
        return builder
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .build();
    }

    /** "<TV brand> AirPlay", e.g. "TCL AirPlay"; a lower-case brand ("xiaomi") gets a capital. */
    static String defaultName() {
        String b = Build.BRAND != null && !Build.BRAND.trim().isEmpty() ? Build.BRAND.trim() : Build.MANUFACTURER;
        if (b == null || b.trim().isEmpty() || "unknown".equalsIgnoreCase(b.trim())) return "TV AirPlay";
        b = b.trim();
        if (b.equals(b.toLowerCase(java.util.Locale.ROOT))) b = Character.toUpperCase(b.charAt(0)) + b.substring(1);
        return b + " AirPlay";
    }

    static volatile String currentName;

    private String loadOrMakeMac() {
        File f = new File(getFilesDir(), "airplay_mac");
        try {
            if (f.exists()) {
                byte[] b = new byte[(int) f.length()];
                try (FileInputStream in = new FileInputStream(f)) { in.read(b); }
                return new String(b).trim();
            }
            StringBuilder sb = new StringBuilder();
            java.security.SecureRandom r = new java.security.SecureRandom();
            for (int i = 0; i < 6; i++) sb.append(String.format("%02X", r.nextInt(256))).append(i < 5 ? ":" : "");
            FileOutputStream out = new FileOutputStream(f);
            out.write(sb.toString().getBytes());
            out.close();
            return sb.toString();
        } catch (Exception e) {
            return "AA:BB:CC:DD:EE:FF";
        }
    }

    private String readSmallFile(String name) {
        File f = new File(getFilesDir(), name);
        try {
            if (!f.exists()) return null;
            byte[] b = new byte[(int) Math.min(f.length(), 256)];
            try (FileInputStream in = new FileInputStream(f)) { int n = in.read(b); if (n <= 0) return null; }
            String s = new String(b).trim();
            return s.isEmpty() ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    /** AirPlay 实例 UUID：每安装随机生成并持久化，避免同网络多台接收端 pi 冲突 */
    private String loadOrMakePi() {
        File f = new File(getFilesDir(), "airplay_pi");
        try {
            if (f.exists()) {
                byte[] b = new byte[(int) f.length()];
                try (FileInputStream in = new FileInputStream(f)) { in.read(b); }
                String s = new String(b).trim();
                if (!s.isEmpty()) return s;
            }
            String pi = java.util.UUID.randomUUID().toString();
            FileOutputStream out = new FileOutputStream(f);
            out.write(pi.getBytes());
            out.close();
            return pi;
        } catch (Exception e) {
            return java.util.UUID.randomUUID().toString();
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        mainHandler.removeCallbacksAndMessages(null);
        NativeBridge.nativeStop();
        NativeBridge.setListener(null);
        NativeBridge.setSessionListener(null);
        unregister(raopListener);
        unregister(airplayListener);
        super.onDestroy();
    }

    private void unregister(NsdManager.RegistrationListener l) {
        if (nsdManager != null && l != null) nsdManager.unregisterService(l);
    }

    // ---- NsdManager 回调 → 汇总注册结果 ----

    @Override
    public void onRegister(String name, int port, String deviceId, String pk, boolean airplay) {
        register(airplay ? "_airplay._tcp." : "_raop._tcp.", name, port, airplay, deviceId, pk);
    }

    private void register(String type, String name, int port, boolean airplay, String deviceId, String pk) {
        nsdManager = (NsdManager) getSystemService(NSD_SERVICE);
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(name);
        info.setServiceType(type);
        info.setPort(port);
        /* TXT 属性按 UxPlay dnssd.c + 可被发现于 macOS 选择器的实例（乐播）对齐：
           pk/deviceid/vn/protovers/acl/rsf/gcgl 是选择器过滤的关键字段 */
        if (deviceId != null) info.setAttribute("deviceid", deviceId);
        if (pk != null) info.setAttribute("pk", pk);
        info.setAttribute("srcvers", "220.68");
        info.setAttribute("vv", "2");
        if (airplay) {
            /* 仅在设备支持 HEVC 解码时增加 bit 42（H.265） */
            /* Must match what /info reports from dnssd_android.c (UxPlay's 0x5A7FFEE6, + bit 42 for H.265). */
            info.setAttribute("features", VideoSink.isH265Supported() ? "0x5A7FFEE6,0x400" : "0x5A7FFEE6,0x0");
            info.setAttribute("model", "AppleTV3,2");
            info.setAttribute("flags", "0x4");
            info.setAttribute("pw", "false");
            info.setAttribute("pi", loadOrMakePi());
            info.setAttribute("vn", "65537");
            info.setAttribute("protovers", "1.1");
            info.setAttribute("acl", "0");
            info.setAttribute("rsf", "0");
            info.setAttribute("gcgl", "0");
        } else {
            info.setAttribute("ch", "2");
            info.setAttribute("cn", "0,1,2,3");
            info.setAttribute("da", "true");
            info.setAttribute("et", "0,3,5");
            info.setAttribute("ft", "0x5A7FFEE6,0x0");
            info.setAttribute("am", "AppleTV3,2");
            info.setAttribute("md", "0,1,2");
            info.setAttribute("rhd", "5.6.0.0");
            info.setAttribute("sf", "0x4");
            info.setAttribute("sr", "44100");
            info.setAttribute("ss", "16");
            info.setAttribute("sv", "false");
            info.setAttribute("tp", "UDP");
            info.setAttribute("txtvers", "1");
            info.setAttribute("vs", "220.68");
            info.setAttribute("vn", "65537");
            info.setAttribute("pw", "false");
        }
        NsdManager.RegistrationListener listener = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo i) {
                android.util.Log.i("AirPlay", "registered: " + i.getServiceName() + " " + type);
                onNsdResult(type, 1);
            }
            @Override public void onRegistrationFailed(NsdServiceInfo i, int e) {
                android.util.Log.e("AirPlay", "registration failed: " + type + " err=" + e);
                onNsdResult(type, -1);
            }
            @Override public void onServiceUnregistered(NsdServiceInfo i) { }
            @Override public void onUnregistrationFailed(NsdServiceInfo i, int e) { }
        };
        if (airplay) { airplayListener = listener; } else { raopListener = listener; }
        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (Exception e) {
            /* 个别 ROM 对异常 TXT/端口直接抛异常，而不是走 onRegistrationFailed */
            android.util.Log.e("AirPlay", "NsdManager registration error: " + type, e);
            onNsdResult(type, -1);
        }
    }

}
