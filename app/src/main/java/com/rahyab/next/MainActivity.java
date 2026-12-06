package com.rahyab.next;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.os.Build;
import android.net.Uri;
import android.net.VpnService;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.wireguard.android.backend.GoBackend;
import com.wireguard.android.backend.Tunnel;
import com.wireguard.config.Config;
import ir.emergencyconnect.engine.RahYabVpnService;

import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQUEST_CONFIG = 4101;
    private static final int REQUEST_SINGBOX_PROFILE = 4103;
    private static final int REQUEST_SINGBOX_VPN_PERMISSION = 4104;
    private static final int REQUEST_OPENVPN_VPN_PERMISSION = 4105;
    private static final int REQUEST_SMART_WIREGUARD = 4106;
    private static final int REQUEST_SMART_WIREGUARD_PERMISSION = 4107;
    private final ArrayList<Config> smartWireGuardProfiles = new ArrayList<>();
    private volatile int smartAttempt;
    private boolean smartBusy;
    private static final int REQUEST_SSTP_PERMISSION = 4109;
    private static final int REQUEST_NATIVE_CORE_PERMISSION = 4114;
    private String pendingNativeCore;
    private Button sstpButton;
    private ArrayList<String> pendingSstpHosts;
    private String pendingSstpMemoryKey = "";
    private Button smartSingBoxButton;
    private Button smartWireGuardButton;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private GoBackend wireGuardBackend;
    private final Object wireGuardStateLock = new Object();
    private final ExecutorService wireGuardStopWorker = Executors.newSingleThreadExecutor();
    private boolean wireGuardStopPending;
    private static final int REQUEST_XRAY_PERMISSION = 4111;
    private static final int REQUEST_XRAY_FILE = 4112;
    private final java.util.ArrayDeque<String> xrayCandidates = new java.util.ArrayDeque<>();
    private int xrayTrialCount;
    private int xrayTrialIndex;
    private String pendingXrayConfig;
    private String activeXrayEndpointKey;
    private boolean xrayBusy;
    private boolean xrayStopping;
    private boolean xrayTryingAlternative;
    private boolean xrayReceiverRegistered;
    private final BroadcastReceiver xrayReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!xrayBusy) return;
            String state = intent.getStringExtra("state");
            if (state == null) return;
            if (xrayStopping && switch (state) {
                case "starting", "engine_started", "verified", "health_retry", "recovering",
                        "recovered", "health_degraded", "quality_search", "quality_low", "limited" -> true;
                default -> false;
            }) return;
            if ("recovery_detail".equals(state)) {
                if (!xrayStopping) appendAppDiagnostic("Xray", intent.getStringExtra("detail"));
                return;
            }
            if (state.startsWith("youtube_") || state.startsWith("probe_")) {
                if (!xrayStopping) appendAppDiagnostic("Xray", state);
                return;
            }
            if (state.startsWith("quality_sample")) {
                long speed = intent.getLongExtra("download_kbps", -1);
                appendAppDiagnostic("Xray", "quality_sample".equals(state)
                        ? "نمونهٔ دانلود: " + speed + " کیلوبیت‌برثانیه" : "نمونهٔ دانلود در دسترس نبود");
                return;
            }
            appendAppDiagnostic("Xray", state);
            switch (state) {
                case "starting": return;
                case "engine_started":
                    publishDiscoveryStatus("موتور Xray آماده شد؛ در حال آزمون HTTPS…", "searching");
                    break;
                case "limited":
                    if (xrayTrialCount > 0 && !xrayCandidates.isEmpty()) {
                        xrayTryingAlternative = true;
                        appendAppDiagnostic("Xray", "این سرور فقط اینترنت محدود دارد؛ آزمون گزینه بعدی");
                        publishDiscoveryStatus("سرور Xray محدود بود؛ در حال بررسی سرور بعدی…", "searching");
                        try {
                            startService(new Intent(MainActivity.this, XrayVpnService.class).setAction(XrayVpnService.STOP));
                        } catch (RuntimeException ignored) {
                            clearXrayTrials();
                            smartBusy = false;
                        }
                        break;
                    }
                    if (xrayTrialCount > 0) {
                        clearXrayTrials();
                        smartBusy = false;
                    }
                    publishDiscoveryStatus(
                            "Xray: اینترنت HTTPS محدود؛ پخش ویدیوی یوتیوب تأیید نشده است.",
                            "limited");
                    break;
                case "verified":
                    // HTML availability does not prove working YouTube video playback.
                    // Never award a 'best relay' score from this partial probe.
                    long speed = intent.getLongExtra("download_kbps", -1);
                    // A real HTTPS + YouTube-page result must not be discarded
                    // only because a tiny download sample is slow/unavailable.
                    // Retain the first usable relay for browsing rather than
                    // exhausting the list and leaving the user disconnected.
                    if (xrayTrialCount > 0 && (speed <= 0 || speed < 500)) {
                        appendAppDiagnostic("Xray",
                                "صفحه یوتیوب پاسخ داد؛ سرعت نمونه "
                                        + (speed <= 0 ? "نامشخص" : speed + " kbps")
                                        + " است؛ اتصال محدود حفظ شد");
                    }
                    if (xrayTrialCount > 0) {
                        clearXrayTrials();
                        smartBusy = false;
                    }
                    publishDiscoveryStatus(speed > 0
                            ? "Xray: عبور HTTPS تأیید شد؛ نمونهٔ دانلود " + speed
                                    + " کیلوبیت‌برثانیه؛ پخش ویدیو هنوز تأیید نشده"
                            : "Xray: عبور HTTPS تأیید شد؛ پخش ویدیو هنوز تأیید نشده",
                            "limited");
                    break;
                case "health_retry":
                    publishDiscoveryStatus("در حال بررسی دوبارهٔ دسترسی به یوتیوب و اینستاگرام…", "searching");
                    break;
                case "recovering":
                    publishDiscoveryStatus("دسترسی قطع شده؛ در حال آزمون سرور جایگزین Xray…", "searching");
                    break;
                case "quality_search":
                    publishDiscoveryStatus("سرعت اتصال پایین است؛ در حال آزمون سرور سریع‌تر Xray…", "searching");
                    break;
                case "quality_low":
                    publishDiscoveryStatus("Xray: اینترنت محدود؛ اتصال موجود حفظ شد و پخش ویدیو تأیید نشده", "limited");
                    break;
                case "recovered":
                    long recoveredSpeed = intent.getLongExtra("download_kbps", -1);
                    publishDiscoveryStatus(recoveredSpeed > 0
                            ? "سرور جایگزین Xray: HTTPS تأیید شد؛ نمونهٔ دانلود " + recoveredSpeed
                                    + " کیلوبیت‌برثانیه؛ ویدیو تأیید نشده"
                            : "سرور جایگزین Xray: HTTPS برقرار است؛ ویدیو تأیید نشده",
                            "limited");
                    break;
                case "health_degraded":
                    publishDiscoveryStatus("دسترسی تأیید نشد؛ سرور جایگزین مناسب پیدا نشد", "failed");
                    break;
                default:
                    xrayBusy = false;
                    xrayStopping = false;
                    getPreferences(MODE_PRIVATE).edit().remove("selected_engine").apply();
                    if (xrayTrialCount > 0 && !xrayCandidates.isEmpty()
                            && ("https_failed".equals(state) || "media_unverified".equals(state)
                            || "core_config_failed".equals(state)
                            || ("stopped".equals(state) && xrayTryingAlternative))) {
                        xrayTryingAlternative = false;
                        int attempt = smartAttempt;
                        retryXrayAfterTunnelCloses(attempt, 0);
                        return;
                    }
                    if (xrayTrialCount > 0) {
                        clearXrayTrials();
                        smartBusy = false;
                    }
                    String message = switch (state) {
                        case "stopped" -> "اتصال Xray قطع شد";
                        case "recovery_failed" -> "راه‌اندازی دوبارهٔ Xray ناموفق بود";
                        case "https_failed" -> "آزمون HTTPS در تونل Xray ناموفق بود";
                        case "media_unverified" -> "تونل HTTPS دارد، اما بارگذاری صفحهٔ یوتیوب تأیید نشد";
                        case "protect_failed" -> "جداسازی سوکت خروجی Xray ناموفق بود";
                        case "tun_failed" -> "راه‌اندازی تونل اندروید برای Xray ناموفق بود";
                        case "core_binding_failed" -> "بارگذاری کتابخانهٔ Xray ناموفق بود";
                        case "core_dns_failed" -> "آماده‌سازی DNS شبکه برای Xray ناموفق بود";
                        case "core_interface_query_failed" -> "خواندن فهرست رابط‌های شبکه برای Xray ناموفق بود";
                        case "core_tun_fd_failed" -> "Xray نتوانست رابط تونل اندروید را باز کند";
                        case "core_permission_failed" -> "اندروید اجازهٔ عملیات لازم برای شروع Xray را نداد";
                        case "core_config_failed" -> "موتور Xray تنظیمات اتصال را نپذیرفت";
                        default -> "راه‌اندازی موتور Xray ناموفق بود";
                    };
                    publishDiscoveryStatus(message, "stopped".equals(state) ? "disconnected" : "failed");
                    break;
            }
        }
    };
    private String pendingSingBoxJson;
    private static final int REQUEST_OPENVPN_FILE = 4108;
    private static final int REQUEST_PROTON_FILES = 4130;
    private static final String PROTON_FILES = "proton_openvpn_profiles";
    private String pendingProtonUser, pendingProtonPassword;

    private ArrayList<String> pendingOpenVpnProfiles;
    private boolean pendingOpenVpnFile;
    private Button singBoxConnectButton;
    private Button discoveryButton;
    private TextView status;
    private TextView connectionOrb;
    private TextView liveTunnelSpeed;
    private TextView tunnelUsage;
    private TextView activeEngineLabel;
    private View connectionRing;
    private static long openDiagnosticSessionStartedAt;
    private long diagnosticSessionStartedAt;
    private boolean usageAvailable;
    private long receivedBytes;
    private long sentBytes;
    private boolean quickConnect;
    private String quickEngine;
    private boolean quickWaitingForStop;
    private long quickAttemptDeadline;
    private boolean quickEngineConnected;
    private long nextHealthCheck;
    private int healthFailures;
    private long nextSpeedCheck;
    private boolean speedCheckRunning;
    private final QuickSpeedPolicy quickSpeed = new QuickSpeedPolicy();
    private java.util.List<String> quickEngineOrder = java.util.Collections.emptyList();
    private final java.util.ArrayDeque<String> remainingEngines = new java.util.ArrayDeque<>();
    private static final int REQUEST_QUICK_PERMISSION = 4110;
    private long[] previousTunnelBytes;
    private long previousTunnelSampleAt;
    private String previousSpeedEngine;
    private final ArrayList<String> smartSingBoxBatches = new ArrayList<>();
    private int smartSingBoxBatch;
    private boolean singBoxAdvancePending;
    private long lastSingBoxVerificationEvent;
    private android.widget.ProgressBar connectionSpinner;
    private Button connectButton;
    private Button disconnectButton;
    private Button nextEngineButton;
    private boolean singBoxReceiverRegistered = false;
    private android.content.SharedPreferences statusPreferences;
    private android.content.SharedPreferences.OnSharedPreferenceChangeListener statusPreferenceListener;
    private String lastRenderedServiceStatus = "";
    private String lastDisplayLamp = "";
    // A periodic foreground-only refresh is a fallback if a preference callback
    // is delayed or missed by the Android process/UI lifecycle.
    private final android.os.Handler statusRefreshHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable statusRefreshRunnable = new Runnable() {
        @Override public void run() {
            if (status == null || isFinishing() || isDestroyed()) return;
            refreshServiceStatusFromPreferences();
            sampleLiveTunnelSpeed();
            statusRefreshHandler.postDelayed(this, 1000L);
        }
    };

    private final Runnable quickRefreshRunnable = new Runnable() {
        @Override public void run() {
            if (!quickConnect || isFinishing() || isDestroyed()) return;
            updateQuickConnection();
            if (quickConnect) statusRefreshHandler.postDelayed(this, 1000L);
        }
    };

    private static final String PREFS_SERVERS = "rahyab_saved_servers";
    private static final String KEY_SERVERS = "profiles";

    private final BroadcastReceiver singBoxReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent == null || !SingBoxVpnService.ACTION_EVENT.equals(intent.getAction())
                    || !"sing-box".equals(getPreferences(MODE_PRIVATE).getString("selected_engine", ""))) return;
            String event = intent.getStringExtra(SingBoxVpnService.EXTRA_EVENT);
            String detail = intent.getStringExtra(SingBoxVpnService.EXTRA_DETAIL);
            if ("STARTING".equals(event)) {
                setStatus("در حال راه‌اندازی موتور sing-box…");
                singBoxConnectButton.setEnabled(false);
            } else if ("ENGINE_STARTED".equals(event)) {
                if (detail != null && detail.startsWith("RELAY_TCP_"))
                    appendAppDiagnostic("sing-box", detail);
                singBoxConnectButton.setEnabled(true);
                disconnectButton.setEnabled(true);
                verifyTunnel("sing-box");
            } else if ("TUN_ESTABLISHED".equals(event)) {
                appendAppDiagnostic("sing-box", detail == null ? "تونل ایجاد شد" : detail);
                setStatus("تونل اندروید ایجاد شد؛ بررسی عبور واقعی اینترنت لازم است");
                singBoxConnectButton.setEnabled(true);
                disconnectButton.setEnabled(true);
            } else if ("STOPPED".equals(event)) {
                // sing-box may be stopped intentionally while another VPN engine starts.
                // Do not overwrite the shared VPN status or disable its disconnect control here.
            } else if ("ERROR".equals(event)) {
                String category = categorizeSingBoxStartError(detail);
                appendAppDiagnostic("sing-box", "ENGINE_START_FAILED — " + category);
                getSharedPreferences("rahyab_singbox_status", MODE_PRIVATE).edit()
                        .putString("verification_stage", "ENGINE_START_FAILED")
                        .putString("verification_detail", category).apply();
                if (smartBusy) advanceSmartSingBox(category);
                else setStatus("خطای sing-box: " + category);
                singBoxConnectButton.setEnabled(true);
                disconnectButton.setEnabled(false);
            }
        }
    };

    /**
     * Record only an error category. Native startup messages can contain
     * server data or credentials and must not be copied into shared logs.
     */
    private static String categorizeSingBoxStartError(String detail) {
        String value = detail == null ? "" : detail.toLowerCase(java.util.Locale.ROOT);
        if (value.contains("detour") && value.contains("direct"))
            return "DNS_INVALID_DIRECT_DETOUR";
        if (value.contains("dns")) return "DNS_SETUP_FAILED";
        if (value.contains("tun")) return "TUN_SETUP_FAILED";
        if (value.contains("permission") || value.contains("protect"))
            return "ANDROID_VPN_PERMISSION";
        if (value.contains("initialize") || value.contains("invalid")
                || value.contains("unknown") || value.contains("parse"))
            return "PROFILE_CONFIGURATION_INVALID";
        if (value.contains("timeout") || value.contains("deadline")) return "STARTUP_TIMEOUT";
        return "ENGINE_START_FAILED_OTHER";
    }

    private final Tunnel wireGuardTunnel = new Tunnel() {
        @Override public String getName() { return "RahYab-WireGuard"; }
        @Override public void onStateChange(State state) { }
    };

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    /** Original colorful cards painted with Android drawables, without image dependencies. */
    private GradientDrawable gradientCard(int start, int end, int radius) {
        GradientDrawable result = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{start, end});
        result.setCornerRadius(dp(radius));
        result.setStroke(dp(1), 0x33ffffff);
        return result;
    }

    private TextView label(String text, int size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setGravity(Gravity.CENTER);
        v.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        v.setPadding(dp(8), dp(5), dp(8), dp(5));
        return v;
    }

    private void setStatus(String value) {
        if (status != null) {
            status.setText(value);
            status.setVisibility(View.VISIBLE);
        }
        appendAppDiagnostic("وضعیت", value);
    }

    private static String redactProfileLinks(String text) {
        return text.replaceAll("(?i)(?:trojan|vmess|vless|ss|ssr|hysteria2|tuic|wireguard)://[^\\s]+",
                "[لینک پروفایل حذف شد]");
    }

    /** Keep a bounded, local diagnostic history; never store imported VPN credentials here. */
    private void appendAppDiagnostic(String category, String message) {
        try {
            android.content.SharedPreferences prefs =
                    getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE);
            String old = redactProfileLinks(prefs.getString("app_event_history", ""));
            String stamp = new java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date());
            String safe = message == null ? "" : redactProfileLinks(message.replace('\n', ' ').replace('\r', ' '));
            String next = old.isEmpty() ? stamp + " | " + category + " | " + safe
                    : old + "\n" + stamp + " | " + category + " | " + safe;
            String[] lines = next.split("\n");
            if (lines.length > 120) {
                StringBuilder trimmed = new StringBuilder();
                for (int i = lines.length - 120; i < lines.length; i++) {
                    if (trimmed.length() > 0) trimmed.append('\n');
                    trimmed.append(lines[i]);
                }
                next = trimmed.toString();
            }
            prefs.edit().putString("app_event_history", next).apply();
        } catch (RuntimeException ignored) {
            // Diagnostics must never interrupt VPN operation.
        }
    }

    private void recordAttemptNetwork(String engine) {
        android.net.ConnectivityManager manager = getSystemService(android.net.ConnectivityManager.class);
        android.net.Network network = manager == null ? null : manager.getActiveNetwork();
        android.net.NetworkCapabilities caps = network == null ? null : manager.getNetworkCapabilities(network);
        String networkType = "نامشخص";
        if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) {
            networkType = "Wi-Fi";
        } else if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) {
            networkType = "دیتای موبایل";
            try {
                android.telephony.TelephonyManager phone = getSystemService(android.telephony.TelephonyManager.class);
                if (phone != null) {
                    String operator = phone.createForSubscriptionId(android.telephony.SubscriptionManager
                            .getDefaultDataSubscriptionId()).getNetworkOperatorName();
                    if (operator != null && !operator.trim().isEmpty()) networkType += " — " + operator;
                }
            } catch (RuntimeException ignored) { }
        }
        getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE).edit()
                .putString("attempt_network_" + engine, networkType)
                .apply();
    }

    private void resetDiagnosticHistory() {
        var prefs = getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE);
        var editor = prefs.edit();
        for (String key : prefs.getAll().keySet()) {
            // These keys also coordinate currently running services and the UI.
            switch (key) {
                case "service_status_message", "service_status_updated_at", "connection_lamp_state",
                     "service_claimed_request_id", "service_start_cancelled_request_id",
                     "auto_current_endpoint" -> { }
                default -> editor.remove(key);
            }
        }
        editor.apply();
        getSharedPreferences("rahyab_singbox_status", MODE_PRIVATE).edit().clear().apply();
    }

    @Override public void onBackPressed() {
        finish();
    }

    private String buildDiagnosticReport() {
        android.content.SharedPreferences prefs =
                getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE);
        android.content.SharedPreferences singBox =
                getSharedPreferences("rahyab_singbox_status", MODE_PRIVATE);
        StringBuilder report = new StringBuilder();
        report.append("گزارش عیب‌یابی فیلتر محسن\n");
        report.append("آغاز این نشست: ").append(new java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date(diagnosticSessionStartedAt))).append('\n');
        report.append("زمان تهیه: ").append(new java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date())).append('\n');
        report.append("نسخه اندروید: ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        report.append("مدل دستگاه: ").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append('\n');
        try {
            android.content.pm.PackageInfo appInfo = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            long installedVersionCode = Build.VERSION.SDK_INT >= 28
                    ? appInfo.getLongVersionCode() : appInfo.versionCode;
            report.append("نسخه فیلتر محسن: ").append(appInfo.versionName)
                    .append(" (").append(installedVersionCode).append(")\n");
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {
            report.append("نسخه فیلتر محسن: نامشخص\n");
        }
        report.append('\n');

        if (usageAvailable) report.append("مصرف آخرین اتصال — دریافت ")
                .append(receivedBytes).append(" بایت، ارسال ").append(sentBytes).append(" بایت\n");
        appendReportSection(report, "شبکه آخرین آزمون فلاکس‌کور",
                prefs.getString("attempt_network_Fluxcore", ""));
        appendReportSection(report, "شبکه آخرین آزمون اتر",
                prefs.getString("attempt_network_Aether", ""));
        appendReportSection(report, "شبکه آخرین آزمون SSTP",
                prefs.getString("attempt_network_sstp", ""));
        appendReportSection(report, "شبکه آخرین آزمون OpenVPN",
                prefs.getString("attempt_network_openvpn", ""));
        appendReportSection(report, "شبکه آخرین آزمون sing-box",
                prefs.getString("attempt_network_singbox", ""));
        appendReportSection(report, "شبکه آخرین آزمون WireGuard",
                prefs.getString("attempt_network_wireguard", ""));
        appendReportSection(report, "نتیجه آزمون پروفایل‌های WireGuard",
                prefs.getString("wireguard_attempt_results", ""));
        appendReportSection(report, "نتیجه آزمون میزبان‌های SSTP",
                prefs.getString("sstp_attempt_results", ""));
        appendReportSection(report, "رویدادهای برنامه",
                redactProfileLinks(prefs.getString("app_event_history", "")));
        appendReportSection(report, "زمان آغاز آخرین اتصال خودکار",
                prefs.getString("quick_connection_started_at", ""));
        appendReportSection(report, "نتیجه آخرین اتصال خودکار",
                prefs.getString("quick_connection_result", ""));
        appendReportSection(report, "آخرین آزمون سرعت اتصال خودکار",
                prefs.getString("quick_speed_result", ""));
        appendReportSection(report, "زمان آغاز آخرین جست‌وجوی OpenVPN",
                prefs.getString("discovery_attempt_started_at", ""));
        appendReportSection(report, "رویدادهای موتور OpenVPN",
                prefs.getString("native_event_history", ""));
        appendReportSection(report, "آخرین وضعیت سرویس",
                prefs.getString("service_status_message", ""));
        appendReportSection(report, "ورود سرویس به onCreate (چرخه ایجاد)",
                prefs.getString("service_on_create_entered_at", ""));
        appendReportSection(report, "ورود اتصال سیستمی به onBind",
                prefs.getString("service_on_bind_entered_at", ""));
        appendReportSection(report, "خروج اتصال سیستمی از onUnbind",
                prefs.getString("service_on_unbind_entered_at", ""));
        appendReportSection(report, "اتصال مجدد سیستمی به onRebind",
                prefs.getString("service_on_rebind_entered_at", ""));
        appendReportSection(report, "نتیجه ایجاد و پیش‌زمینه‌سازی سرویس",
                prefs.getString("service_on_create_result", ""));
        appendReportSection(report, "ورود دستور به onStartCommand",
                prefs.getString("service_start_command_entered", ""));
        appendReportSection(report, "مشاهده مستقیم فراخوانی onStartCommand",
                prefs.getString("service_start_callback_observed_at", ""));
        appendReportSection(report, "عمل فراخوانی سرویس",
                prefs.getString("service_start_callback_action", ""));
        appendReportSection(report, "شناسه درخواست در فراخوانی سرویس",
                prefs.getString("service_start_callback_request_id", ""));
        appendReportSection(report, "زمان اجرای بررسی بازیابی سرویس",
                prefs.getString("service_recovery_handler_ran_at", ""));
        appendReportSection(report, "شناسه درخواست ذخیره‌شده برای بازیابی",
                prefs.getString("service_recovery_pending_request_id", ""));
        appendReportSection(report, "شناسه درخواست قبلاً دریافت‌شده",
                prefs.getString("service_recovery_claimed_request_id", ""));
        appendReportSection(report, "وجود فهرست پروفایل ذخیره‌شده",
                prefs.getString("service_recovery_profiles_present", ""));
        appendReportSection(report, "تعداد پروفایل‌های بازیابی‌شده",
                prefs.contains("service_recovery_profile_count")
                        ? String.valueOf(prefs.getInt("service_recovery_profile_count", 0)) : "");
        appendReportSection(report, "نتیجه مسیر بازیابی",
                prefs.getString("service_start_recovery", ""));
        appendReportSection(report, "خطای مسیر بازیابی",
                prefs.getString("service_start_recovery_error", ""));
        appendReportSection(report, "مسیر ارسال درخواست از صفحه اصلی",
                prefs.getString("service_start_dispatch", ""));
        appendReportSection(report, "شناسه درخواست ثبت‌شده در صفحه اصلی",
                prefs.getString("service_launch_request_id", ""));
        appendReportSection(report, "زمان خروج سرویس از چرخه حیات",
                prefs.getString("service_on_destroy_at", ""));
        appendReportSection(report, "زمان دریافت درخواست شروع اتصال",
                prefs.getString("service_start_received", ""));
        appendReportSection(report, "نتیجه شروع نشست",
                prefs.getString("session_start_result", ""));
        appendReportSection(report, "زمان درخواست صفحه اصلی برای اجرای سرویس",
                prefs.getString("service_launch_requested_at", ""));
        appendReportSection(report, "نتیجه اتصال پل JNI",
                prefs.getString("native_bind_result", ""));
        appendReportSection(report, "نوع سرویس پیش‌زمینه",
                prefs.getString("foreground_service_type", ""));
        appendReportSection(report, "آخرین رویداد داخلی موتور",
                prefs.getString("native_last_event", ""));
        appendReportSection(report, "زمان آخرین رویداد موتور",
                prefs.getString("native_last_event_at", ""));
        appendReportSection(report, "نام آخرین رویداد موتور",
                prefs.getString("native_last_event_name", ""));
        appendReportSection(report, "جزئیات آخرین رویداد موتور",
                prefs.getString("native_last_event_detail", ""));
        appendReportSection(report, "طبقه‌بندی آخرین خطای موتور",
                prefs.getString("native_last_failure_class", ""));
        appendReportSection(report, "زمان آخرین خطای موتور",
                prefs.getString("native_last_failure_at", ""));
        appendReportSection(report, "رویداد ایجادکننده آخرین خطا",
                prefs.getString("native_last_failure_event", ""));
        appendReportSection(report, "جزئیات آخرین خطای موتور",
                prefs.getString("native_last_failure_detail", ""));
        appendReportSection(report, "زمان رویداد CONNECTED",
                prefs.getString("native_connected_event_at", ""));
        appendReportSection(report, "زمان رویداد DISCONNECTED",
                prefs.getString("native_disconnected_event_at", ""));
        appendReportSection(report, "جزئیات رویداد DISCONNECTED",
                prefs.getString("native_disconnected_event_detail", ""));
        appendReportSection(report, "سرور آخرین تلاش خودکار",
                prefs.getString("auto_last_attempt_endpoint", ""));
        appendReportSection(report, "پروتکل آخرین تلاش خودکار",
                prefs.getString("auto_last_attempt_protocol", ""));
        appendReportSection(report, "شروع آخرین تلاش خودکار",
                prefs.getString("auto_last_attempt_started_at", ""));
        appendReportSection(report, "پایان آخرین تلاش خودکار",
                prefs.getString("auto_last_attempt_finished_at", ""));
        appendReportSection(report, "نتیجه دقیق آخرین تلاش خودکار",
                prefs.getString("auto_last_attempt_outcome", ""));
        appendReportSection(report, "دریافت رویداد اتصال در آخرین تلاش",
                prefs.getString("auto_last_attempt_connected_event", ""));
        appendReportSection(report, "دریافت callback در آخرین تلاش",
                prefs.getString("auto_last_attempt_callback_received", ""));
        appendReportSection(report, "سرور در حال آزمایش",
                prefs.getString("auto_current_endpoint", ""));
        appendReportSection(report, "پروتکل در حال آزمایش (از پروفایل)",
                prefs.getString("auto_current_protocol", ""));
        appendReportSection(report, "پروتکل مشاهده‌شده توسط موتور",
                prefs.getString("native_observed_transport_protocol", "")
                        + " | " + prefs.getString("native_observed_transport_at", ""));
        appendReportSection(report, "وضعیت انتظار موتور",
                prefs.getString("auto_current_wait_state", ""));
        Bundle singBoxEvent = SingBoxVpnService.readStatus(this);
        appendReportSection(report, "آخرین رویداد sing-box",
                singBoxEvent.getString("last_event", "") + " | "
                        + singBoxEvent.getString("last_detail", ""));
        appendReportSection(report, "مرحلهٔ آزمون اینترنت sing-box",
                singBox.getString("verification_stage", ""));
        appendReportSection(report, "جزئیات آزمون sing-box",
                singBox.getString("verification_detail", ""));
        appendReportSection(report, "آخرین خروج فرایند فیلتر محسن به ثبت اندروید",
                latestProcessExit());
        appendReportSection(report, "ردپای خرابی بومی فیلتر محسن",
                latestNativeCrashTrace());
        appendReportSection(report, "علت و تابع‌های خرابی داخلی sing-box",
                latestSingBoxCrashLog());
        appendReportSection(report, "خطای شروع سرویس",
                prefs.getString("service_start_error", ""));
        appendReportSection(report, "وضعیت چراغ اتصال",
                prefs.getString("connection_lamp_state", "نامشخص"));
        report.append("\nپروفایل‌ها و کلیدهای اتصال عمداً در این گزارش درج نمی‌شوند.\n");
        return report.toString();
    }

    private String latestSingBoxCrashLog() {
        // libbox redirects Go crash output to this file when CrashReportSource is empty.
        java.io.File directory = getExternalFilesDir(null);
        if (directory == null) directory = getFilesDir();
        java.io.File file = new java.io.File(directory, "CrashReport-.log");
        if (!file.isFile() || file.lastModified() < diagnosticSessionStartedAt) return "";
        try (java.io.RandomAccessFile input = new java.io.RandomAccessFile(file, "r")) {
            int length = (int) Math.min(input.length(), 128 * 1024L);
            if (length == 0) return "";
            byte[] bytes = new byte[length];
            input.readFully(bytes);
            String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\n");
            StringBuilder result = new StringBuilder();
            boolean crashHeaderSeen = false;
            int frames = 0;
            java.util.regex.Pattern function = java.util.regex.Pattern.compile(
                    "^((?:github\\.com/|golang\\.org/|runtime\\.|runtime/|main\\.|net\\.|syscall\\.)"
                            + "[A-Za-z0-9_./*()\\[\\]-]{1,220})\\((?:0x|\\?\\?|\\)|\\{)");
            for (String line : lines) {
                if (!crashHeaderSeen) {
                    if (line.startsWith("panic: ") || line.startsWith("fatal error: ")
                            || line.startsWith("runtime/cgo: ")) {
                        crashHeaderSeen = true;
                        String category = line.startsWith("panic: ") ? "GO_PANIC"
                                : line.startsWith("fatal error: ") ? "GO_FATAL" : "GO_CGO_FATAL";
                        result.append(category);
                        // Preserve only fixed runtime error phrases, never raw values.
                        for (String phrase : new String[] {
                                "invalid memory address or nil pointer dereference",
                                "index out of range", "interface conversion",
                                "stack overflow", "unexpected signal", "unknown ref",
                                "invalid memory address", "failed to get default interface",
                                "stack split at bad time", "concurrent map writes"}) {
                            if (line.contains(phrase)) {
                                result.append(" | ").append(phrase);
                                break;
                            }
                        }
                    }
                    continue;
                }
                java.util.regex.Matcher match = function.matcher(line);
                if (match.find()) {
                    result.append('\n').append(match.group(1));
                    if (++frames >= 16) break;
                }
            }
            return result.toString();
        } catch (java.io.IOException | RuntimeException ignored) {
            return "خواندن گزارش داخلی موتور ممکن نبود";
        }
    }

    private String latestNativeCrashTrace() {
        if (Build.VERSION.SDK_INT < 31) return "";
        android.app.ActivityManager manager = getSystemService(android.app.ActivityManager.class);
        if (manager == null) return "";
        try {
            for (android.app.ApplicationExitInfo exit :
                    manager.getHistoricalProcessExitReasons(getPackageName(), 0, 12)) {
                if (exit.getTimestamp() < diagnosticSessionStartedAt
                        || exit.getReason() != android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) continue;
                String time = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS",
                        java.util.Locale.US).format(new java.util.Date(exit.getTimestamp()));
                String header = time + " | " + exit.getProcessName() + "\n";
                try (java.io.InputStream trace = exit.getTraceInputStream()) {
                    String summary = trace == null ? "" : NativeCrashTrace.summarize(trace);
                    return header + (summary.isEmpty()
                            ? "اندروید فهرست تابع‌های خرابی را در دسترس قرار نداد" : summary);
                } catch (java.io.IOException | RuntimeException ignored) {
                    return header + "خواندن ردپای خرابی ممکن نبود";
                }
            }
        } catch (RuntimeException ignored) {
            return "تاریخچهٔ خرابی اندروید در دسترس نیست";
        }
        return "";
    }

    private String latestProcessExit() {
        if (Build.VERSION.SDK_INT < 30) return "";
        android.app.ActivityManager manager = getSystemService(android.app.ActivityManager.class);
        if (manager == null) return "";
        try {
            java.util.List<android.app.ApplicationExitInfo> exits =
                    manager.getHistoricalProcessExitReasons(getPackageName(), 0, 1);
            if (exits.isEmpty()) return "";
            android.app.ApplicationExitInfo exit = exits.get(0);
            if (exit.getTimestamp() < diagnosticSessionStartedAt) return "";
            int reason = exit.getReason();
            String label;
            switch (reason) {
                case android.app.ApplicationExitInfo.REASON_CRASH:
                    label = "JAVA_CRASH";
                    break;
                case android.app.ApplicationExitInfo.REASON_CRASH_NATIVE:
                    label = "NATIVE_CRASH";
                    break;
                case android.app.ApplicationExitInfo.REASON_ANR:
                    label = "ANR";
                    break;
                default:
                    label = "PROCESS_EXIT";
            }
            String time = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS",
                    java.util.Locale.US).format(new java.util.Date(exit.getTimestamp()));
            return time + " | " + label + " | " + exit.getProcessName()
                    + " | reason=" + reason + " | status=" + exit.getStatus();
        } catch (RuntimeException ignored) {
            return "اندروید گزارش خروج فرایند را در دسترس قرار نداد";
        }
    }

    private static String diagnosticTimestamp() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                .format(new java.util.Date());
    }

    private void appendReportSection(StringBuilder report, String title, String value) {
        if (value == null || value.trim().isEmpty() || "|".equals(value.trim())) return;
        report.append("===== ").append(title).append(" =====\n");
        report.append(value).append("\n\n");
    }

    private void showDiagnosticsDialog() {
        TextView content = new TextView(this);
        content.setText(buildDiagnosticReport());
        content.setTextSize(12);
        content.setTextColor(Color.rgb(220, 230, 245));
        content.setPadding(dp(12), dp(10), dp(12), dp(10));
        content.setTextIsSelectable(true);
        ScrollView logScroll = new ScrollView(this);
        logScroll.setBackgroundColor(Color.rgb(12, 23, 40));
        logScroll.addView(content);
        new AlertDialog.Builder(this)
                .setTitle("گزارش و عیب‌یابی فیلتر محسن")
                .setMessage("گزارش رویدادها و خطاهای اخیر؛ برای ارسال به پشتیبانی، گزارش را کپی کنید.")
                .setView(logScroll)
                .setPositiveButton("کپی گزارش", (dialog, which) -> {
                    android.content.ClipboardManager clipboard =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(
                                "گزارش عیب‌یابی فیلتر محسن", buildDiagnosticReport()));
                        Toast.makeText(this, "گزارش کپی شد؛ آن را در گفت‌وگو جای‌گذاری کنید",
                                Toast.LENGTH_LONG).show();
                    }
                })
                .setNeutralButton("به‌روزرسانی", (dialog, which) -> showDiagnosticsDialog())
                .setNegativeButton("بستن", null)
                .show();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        diagnosticSessionStartedAt = state == null ? 0L : openDiagnosticSessionStartedAt;
        if (diagnosticSessionStartedAt == 0L) {
            diagnosticSessionStartedAt = System.currentTimeMillis();
            openDiagnosticSessionStartedAt = diagnosticSessionStartedAt;
            resetDiagnosticHistory();
        }
        wireGuardBackend = new GoBackend(getApplicationContext());
        getWindow().setStatusBarColor(Color.rgb(9, 18, 35));
        getWindow().setNavigationBarColor(Color.rgb(9, 18, 35));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xff112c5c, 0xff27245b, 0xff101b3a}));
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(22), dp(16), dp(26));
        page.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        scroll.addView(page);

        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setPadding(dp(16), dp(12), dp(16), dp(12));
        hero.setBackground(gradientCard(0xff4a60ee, 0xff158ec1, 24));
        hero.setElevation(dp(5));
        page.addView(hero, new LinearLayout.LayoutParams(-1, -2));
        TextView decoration = label("☀️   ☁️   ✨   🌈", 22, Color.WHITE, false);
        decoration.setGravity(Gravity.CENTER);
        hero.addView(decoration);
        TextView brand = label("فیلتر محسن", 29, Color.WHITE, true);
        brand.setGravity(Gravity.CENTER);
        hero.addView(brand);
        TextView subtitle = label("دوست هوشمند اینترنت شما", 14, 0xffedfcff, false);
        subtitle.setGravity(Gravity.CENTER);
        hero.addView(subtitle);

        status = label("هنوز به سروری متصل نیستید", 16, Color.rgb(220, 230, 245), true);
        status.setBackground(gradientCard(0xff263e76, 0xff24345b, 18));
        status.setPadding(dp(14), dp(13), dp(14), dp(13));
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(-1, -2);
        status.setMinHeight(dp(54));
        statusParams.topMargin = dp(16);
        page.addView(status, statusParams);

        android.widget.FrameLayout orbFrame = new android.widget.FrameLayout(this);
        LinearLayout.LayoutParams orbParams = new LinearLayout.LayoutParams(-1, dp(270));
        orbParams.topMargin = dp(10);
        orbParams.bottomMargin = dp(12);
        page.addView(orbFrame, orbParams);

        connectionRing = new View(this) {
            private final android.graphics.Paint paint = new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG);

            @Override protected void onDraw(android.graphics.Canvas canvas) {
                float center = getWidth() / 2f;
                float radius = center - dp(5);
                paint.setStyle(android.graphics.Paint.Style.STROKE);
                paint.setStrokeWidth(dp(2));
                paint.setColor(0xff325974);
                canvas.drawCircle(center, center, radius, paint);

                float angle = (android.os.SystemClock.elapsedRealtime() % 12_000L) * 0.03f;
                paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
                paint.setStrokeWidth(dp(4));
                paint.setColor(0xff7df2d4);
                for (int arc = 0; arc < 3; arc++) {
                    canvas.drawArc(center - radius, center - radius, center + radius, center + radius,
                            angle + arc * 120f, 27f, false, paint);
                }
                if (isShown() && getWindowVisibility() == View.VISIBLE) postInvalidateDelayed(32L);
            }

            @Override protected void onWindowVisibilityChanged(int visibility) {
                super.onWindowVisibilityChanged(visibility);
                if (visibility == View.VISIBLE) invalidate();
            }
        };
        connectionRing.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        connectionRing.setVisibility(View.GONE);
        orbFrame.addView(connectionRing, new android.widget.FrameLayout.LayoutParams(
                dp(192), dp(192), Gravity.CENTER));

        connectionSpinner = new android.widget.ProgressBar(this);
        connectionSpinner.setIndeterminateTintList(
                android.content.res.ColorStateList.valueOf(0xff74f2c7));
        connectionSpinner.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        connectionSpinner.setVisibility(View.GONE);
        orbFrame.addView(connectionSpinner, new android.widget.FrameLayout.LayoutParams(
                dp(204), dp(204), Gravity.CENTER));

        connectionOrb = label("⏻\nاتصال خودکار", 20, Color.WHITE, true);
        connectionOrb.setBackground(gradientCard(0xff4a6cdb, 0xff46c1d2, 100));
        orbFrame.addView(connectionOrb, new android.widget.FrameLayout.LayoutParams(
                dp(156), dp(156), Gravity.CENTER));
        connectionOrb.setOnClickListener(v -> {
            if (disconnectButton.isEnabled()) stopFromScreen();
            else requestQuickConnection();
        });

        activeEngineLabel = addOrbMetric(orbFrame, Gravity.TOP | Gravity.CENTER_HORIZONTAL,
                "موتور اتصال", 144);
        tunnelUsage = addOrbMetric(orbFrame, Gravity.BOTTOM | Gravity.END, "مصرف اتصال", 112);
        liveTunnelSpeed = addOrbMetric(orbFrame, Gravity.BOTTOM | Gravity.START, "سرعت لحظه‌ای", 138);

        TextView engineTitle = label("🎮  موتورهای اتصال", 17, 0xffe6fbff, true);
        engineTitle.setGravity(Gravity.RIGHT);
        page.addView(engineTitle);
        LinearLayout topEngines = new LinearLayout(this);
        LinearLayout bottomEngines = new LinearLayout(this);
        page.addView(topEngines);
        page.addView(bottomEngines);

        discoveryButton = engineButton(bottomEngines, "🛰 OpenVPN", () -> { if (canStartManualVpn()) startSmartOpenVpnSearch(); });
        // Standalone WireGuard has been retired from the user interface.
        // Keep the legacy view reference until its internal lifecycle handlers
        // are fully removed, so older callbacks remain null-safe.
        smartWireGuardButton = engineButton(bottomEngines, "⚡ WireGuard", this::startWireGuardSearch);
        smartWireGuardButton.setVisibility(View.GONE);
        smartWireGuardButton.setEnabled(false);

        Button xrayFinder = engineButton(bottomEngines, "🌐 Xray", this::showXrayFinder);
        xrayFinder.setContentDescription("فایل‌یاب هوشمند Xray");
        sstpButton = engineButton(topEngines, "🔐 SSTP", () -> { if (canStartManualVpn()) discoverSstp(); });
        engineButton(topEngines, "🌊 فلاکس‌کور", () -> {
            if (canStartManualVpn()) requestNativeCore(NativeCoreVpnService.FLUXCORE);
        });
        engineButton(topEngines, "✨ اِتِر", () -> {
            if (canStartManualVpn()) requestNativeCore(NativeCoreVpnService.AETHER);
        });

        Button directVpnGate = new Button(this);
        directVpnGate.setText("🌐  اتصال مستقیم SSTP از VPN Gate");
        directVpnGate.setTextSize(16);
        directVpnGate.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        directVpnGate.setAllCaps(false);
        directVpnGate.setTextColor(Color.WHITE);
        directVpnGate.setBackground(gradientCard(0xff158976, 0xff236ac3, 20));
        directVpnGate.setElevation(dp(4));
        LinearLayout.LayoutParams directParams = new LinearLayout.LayoutParams(-1, dp(57));
        directParams.setMargins(dp(4), dp(8), dp(4), dp(6));
        page.addView(directVpnGate, directParams);
        directVpnGate.setOnClickListener(v -> showVpnGateSstpDialog());

        LinearLayout advancedPanel = new LinearLayout(this);
        advancedPanel.setOrientation(LinearLayout.VERTICAL);
        advancedPanel.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        advancedPanel.setPadding(dp(12), dp(8), dp(12), dp(12));
        advancedPanel.setBackground(gradientCard(0xff27346f, 0xff172947, 20));
        advancedPanel.setVisibility(View.GONE);

        connectButton = new Button(this);
        connectButton.setText("انتخاب فایل WireGuard");
        connectButton.setTextSize(17);
        connectButton.setTextColor(Color.WHITE);
        connectButton.setAllCaps(false);
        connectButton.setBackground(shape(Color.rgb(31, 151, 137), 18));
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(-1, dp(58));
        buttonParams.topMargin = dp(24);
        // Legacy standalone WireGuard import is no longer a user-facing mode.
        connectButton.setVisibility(View.GONE);
        advancedPanel.addView(connectButton, buttonParams);
        connectButton.setOnClickListener(v -> chooseWireGuardFile());

        Button vpnBookLink = new Button(this);
        vpnBookLink.setText("ساخت فایل رایگان WireGuard — VPNBook");
        vpnBookLink.setAllCaps(false);
        vpnBookLink.setVisibility(View.GONE);
        advancedPanel.addView(vpnBookLink);
        vpnBookLink.setOnClickListener(v -> openWireGuardWebsite(
                "https://www.vpnbook.com/freevpn/wireguard-vpn"));

        Button protonLink = new Button(this);
        protonLink.setText("دریافت فایل WireGuard — Proton VPN");
        protonLink.setAllCaps(false);
        protonLink.setVisibility(View.GONE);
        advancedPanel.addView(protonLink);
        protonLink.setOnClickListener(v -> openWireGuardWebsite(
                "https://protonvpn.com/support/wireguard-configurations"));

        TextView wgHelp = label("VPNBook رایگان است؛ فایل‌ها ۷ روز اعتبار دارند. فایل .conf را دریافت کنید و با دکمه «انتخاب فایل WireGuard» وارد کنید.",
                12, Color.rgb(235, 190, 115), false);
        wgHelp.setVisibility(View.GONE);
        advancedPanel.addView(wgHelp);

        Button wireGuardSources = new Button(this);
        wireGuardSources.setText("منابع آنلاین WireGuard");
        wireGuardSources.setVisibility(View.GONE);
        advancedPanel.addView(wireGuardSources);
        wireGuardSources.setOnClickListener(v -> {
            if (smartWireGuardButton.isEnabled()) showWireGuardSources();
        });

        disconnectButton = new Button(this);
        disconnectButton.setText("قطع اتصال");
        disconnectButton.setAllCaps(false);
        disconnectButton.setEnabled(false);
        disconnectButton.setBackground(gradientCard(0xffca527f, 0xff953b81, 18));
        disconnectButton.setTextColor(0xfff5e9ee);
        LinearLayout.LayoutParams disconnectParams = new LinearLayout.LayoutParams(-1, dp(52));
        disconnectParams.topMargin = dp(10);
        page.addView(disconnectButton, disconnectParams);
        disconnectButton.setOnClickListener(v -> stopFromScreen());

        Button protonButton = new Button(this);
        protonButton.setText("اتصال Proton");
        protonButton.setAllCaps(false);
        page.addView(protonButton, new LinearLayout.LayoutParams(-1, dp(52)));
        protonButton.setOnClickListener(v -> showProtonPanel());

        nextEngineButton = new Button(this);
        nextEngineButton.setText("آزمون موتور بعدی");
        nextEngineButton.setAllCaps(false);
        nextEngineButton.setTextColor(Color.WHITE);
        nextEngineButton.setBackground(gradientCard(0xff315286, 0xff286075, 18));
        LinearLayout.LayoutParams nextEngineParams = new LinearLayout.LayoutParams(-1, dp(48));
        nextEngineParams.topMargin = dp(8);
        page.addView(nextEngineButton, nextEngineParams);
        nextEngineButton.setVisibility(View.GONE);
        nextEngineButton.setOnClickListener(v -> advanceAtUserRequest());

        Button advancedToggle = new Button(this);
        advancedToggle.setText("تنظیمات پیشرفته و ورود دستی  +");
        advancedToggle.setAllCaps(false);
        advancedToggle.setTextColor(Color.rgb(220, 230, 245));
        advancedToggle.setBackground(gradientCard(0xff46539b, 0xff304b80, 18));
        LinearLayout.LayoutParams advancedToggleParams =
                new LinearLayout.LayoutParams(-1, dp(50));
        advancedToggleParams.topMargin = dp(16);
        page.addView(advancedToggle, advancedToggleParams);
        page.addView(advancedPanel);
        Button diagnosticsButton = new Button(this);
        diagnosticsButton.setText("گزارش و عیب‌یابی  •  کپی گزارش");
        diagnosticsButton.setAllCaps(false);
        diagnosticsButton.setTextColor(Color.WHITE);
        diagnosticsButton.setBackground(gradientCard(0xff2b8fba, 0xff236ab5, 18));
        LinearLayout.LayoutParams diagnosticsParams =
                new LinearLayout.LayoutParams(-1, dp(52));
        diagnosticsParams.topMargin = dp(12);
        page.addView(diagnosticsButton, diagnosticsParams);
        diagnosticsButton.setOnClickListener(v -> showDiagnosticsDialog());

        advancedToggle.setOnClickListener(v -> {
            boolean show = advancedPanel.getVisibility() != View.VISIBLE;
            advancedPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            advancedToggle.setText(show
                    ? "بستن تنظیمات پیشرفته  −"
                    : "تنظیمات پیشرفته و ورود دستی  +");
        });

        Button singBoxButton = new Button(this);
        singBoxButton.setText("وارد کردن فایل sing-box (JSON)");
        singBoxButton.setAllCaps(false);
        singBoxButton.setTextColor(Color.WHITE);
        singBoxButton.setBackground(shape(Color.rgb(54, 83, 125), 18));
        LinearLayout.LayoutParams singBoxParams = new LinearLayout.LayoutParams(-1, dp(54));
        singBoxParams.topMargin = dp(12);
        singBoxButton.setOnClickListener(v -> chooseSingBoxFile());

        Button pasteLinkButton = new Button(this);
        pasteLinkButton.setText("افزودن لینک VMess یا Trojan");
        pasteLinkButton.setAllCaps(false);
        pasteLinkButton.setTextColor(Color.WHITE);
        pasteLinkButton.setBackground(shape(Color.rgb(54, 83, 125), 18));
        LinearLayout.LayoutParams pasteLinkParams = new LinearLayout.LayoutParams(-1, dp(54));
        pasteLinkParams.topMargin = dp(8);
        pasteLinkButton.setOnClickListener(v -> showOtherImportDialog());

        Button vlessButton = new Button(this);
        vlessButton.setText("افزودن لینک VLESS");
        vlessButton.setAllCaps(false);
        vlessButton.setTextColor(Color.WHITE);
        vlessButton.setBackground(shape(Color.rgb(54, 83, 125), 18));
        LinearLayout.LayoutParams vlessParams = new LinearLayout.LayoutParams(-1, dp(54));
        vlessParams.topMargin = dp(8);
        vlessButton.setOnClickListener(v -> showVlessImportDialog());

        singBoxConnectButton = new Button(this);
        singBoxConnectButton.setText("اتصال با پروفایل sing-box");
        singBoxConnectButton.setAllCaps(false);
        singBoxConnectButton.setTextColor(Color.WHITE);
        singBoxConnectButton.setEnabled(false);
        singBoxConnectButton.setBackground(shape(Color.rgb(31, 151, 137), 18));
        LinearLayout.LayoutParams singBoxConnectParams = new LinearLayout.LayoutParams(-1, dp(54));
        singBoxConnectParams.topMargin = dp(8);
        singBoxConnectButton.setOnClickListener(v -> { if (canStartManualVpn()) requestSingBoxConnection(); });

        Button xrayButton = new Button(this);
        xrayButton.setText("آزمون Xray با لینک یا JSON");
        xrayButton.setAllCaps(false);
        advancedPanel.addView(xrayButton);
        xrayButton.setOnClickListener(v -> showXrayImport());

        Button savedServersButton = new Button(this);
        savedServersButton.setText("فهرست سرورهای ذخیره‌شده");
        savedServersButton.setAllCaps(false);
        savedServersButton.setTextColor(Color.WHITE);
        savedServersButton.setBackground(shape(Color.rgb(54, 83, 125), 18));
        LinearLayout.LayoutParams savedParams = new LinearLayout.LayoutParams(-1, dp(54));
        savedParams.topMargin = dp(8);
        savedServersButton.setOnClickListener(v -> showSavedServers());

        Button openVpnFile = new Button(this);
        openVpnFile.setText("وارد کردن فایل OpenVPN (.ovpn)");
        advancedPanel.addView(openVpnFile);
        openVpnFile.setOnClickListener(v -> {
            if (!discoveryButton.isEnabled()) {
                Toast.makeText(this, "اول اتصال یا آزمون فعلی را قطع کنید", Toast.LENGTH_SHORT).show();
                return;
            }
            Intent file = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*");
            startActivityForResult(file, REQUEST_OPENVPN_FILE);
        });

        TextView psiphonNote = label("🧭 سایفون (Psiphon): در حال بررسی؛ هنوز موتور اتصال فعال نیست.", 13,
                0xffffe5a6, true);
        psiphonNote.setBackground(gradientCard(0xff68518a, 0xff3d467b, 15));
        // Psiphon was an inactive placeholder, not a usable VPN core.
        // Remove its misleading visible entry. It is not included in auto-connect.
        TextView note = label("فایل WireGuard و OpenVPN و تنظیمات VLESS/REALITY مخصوص Xray قابل وارد کردن هستند.",
                12, Color.rgb(235, 190, 115), false);
        LinearLayout.LayoutParams noteParams = new LinearLayout.LayoutParams(-1, -2);
        noteParams.topMargin = dp(24);
        note.setText("فایل OpenVPN و تنظیمات VLESS/REALITY مخصوص Xray قابل وارد کردن هستند.");
        advancedPanel.addView(note, noteParams);
        setContentView(scroll);
    }

    private void openWireGuardWebsite(String address) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(address))
                    .addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (RuntimeException ignored) {
            setStatus("مرورگری برای بازکردن سایت WireGuard پیدا نشد");
        }
    }

    private Button engineButton(LinearLayout row, String title, Runnable action) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextColor(Color.WHITE);
        button.setTextSize(13);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        int first = title.contains("OpenVPN") ? 0xff3264d2
                : title.contains("SSTP") ? 0xff00a88e
                : title.contains("فلاکس") ? 0xff138b93
                : title.contains("اِتِر") ? 0xff7659c7
                : title.contains("Xray") ? 0xffc46bba : 0xffe2934a;
        int second = title.contains("OpenVPN") ? 0xff4c8ff0
                : title.contains("SSTP") ? 0xff00b9c7
                : title.contains("فلاکس") ? 0xff00b5a6
                : title.contains("اِتِر") ? 0xffb068e6
                : title.contains("Xray") ? 0xff8948c0 : 0xffe05a7c;
        button.setBackground(gradientCard(first, second, 17));
        button.setElevation(dp(3));
        LinearLayout.LayoutParams dimensions = new LinearLayout.LayoutParams(0, dp(58), 1);
        dimensions.setMargins(dp(4), dp(4), dp(4), dp(4));
        row.addView(button, dimensions);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private void showXrayFinder() {
        if (!canStartManualVpn()) return;
        new AlertDialog.Builder(this).setTitle("فایل‌یاب هوشمند Xray")
                .setItems(new String[]{"پیدا کردن و آزمون سرور آنلاین", "انتخاب فایل از گوشی"},
                        (dialog, item) -> {
                            if (item == 0) startXrayDiscovery();
                            else startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQUEST_XRAY_FILE);
                        }).setNegativeButton("انصراف", null).show();
    }

    private void startWireGuardSearch() {
        String links = getPreferences(MODE_PRIVATE).getString("wireguard_sources", "");
        if (!smartWireGuardProfiles.isEmpty()) requestSmartWireGuard();
        else if (!links.isEmpty()) fetchWireGuardProfiles(links);
        else showWireGuardSources();
    }

    private void requestNativeCore(String engine) {
        if (NativeCoreVpnService.isSessionRunning()) return;
        if (!NativeCoreVpnService.FLUXCORE.equals(engine)
                && !NativeCoreVpnService.AETHER.equals(engine)) return;
        beginSmartAttempt("در حال آماده‌سازی " + engine + "…");
        pendingNativeCore = engine;
        getPreferences(MODE_PRIVATE).edit().putString("selected_engine", engine).apply();
        recordAttemptNetwork(engine);
        Intent permission = VpnService.prepare(this);
        if (permission == null) launchNativeCore();
        else startActivityForResult(permission, REQUEST_NATIVE_CORE_PERMISSION);
    }

    private void launchNativeCore() {
        if (!smartBusy || pendingNativeCore == null) return;
        String engine = pendingNativeCore;
        pendingNativeCore = null;
        smartBusy = false;
        publishDiscoveryStatus(engine + " — آماده‌سازی موتور و آزمون HTTPS…", "searching");
        Intent service = new Intent(this, NativeCoreVpnService.class)
                .setAction(NativeCoreVpnService.START)
                .putExtra(NativeCoreVpnService.EXTRA_ENGINE, engine)
                .putExtra(NativeCoreVpnService.EXTRA_AUTOMATIC, quickConnect);
        try { startForegroundService(service); }
        catch (RuntimeException error) {
            completeSmartAttempt(engine + " — سرویس شروع نشد", false);
        }
    }

    private void requestQuickConnection() {
        Intent permission = VpnService.prepare(this);
        if (permission != null) startActivityForResult(permission, REQUEST_QUICK_PERMISSION);
        else startQuickConnection();
    }

    private void startQuickConnection() {
        if (quickConnect || smartBusy || wireGuardStopPending || xrayBusy
                || NativeCoreVpnService.isSessionRunning() || hasActiveAndroidVpn()) return;
        quickConnect = true;
        quickWaitingForStop = false;
        remainingEngines.clear();
        quickSpeed.reset();
        quickEngineOrder = NetworkConnectionPolicy.quickOrder();
        remainingEngines.addAll(quickEngineOrder);
        appendAppDiagnostic("انتخاب خودکار", "ترتیب آزمون: اتر، فلاکس‌کور، SSTP، سپس OpenVPN");
        getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE).edit()
                .putString("quick_connection_started_at", diagnosticTimestamp())
                .remove("quick_speed_result").apply();
        tryNextQuickEngine();
        statusRefreshHandler.removeCallbacks(quickRefreshRunnable);
        statusRefreshHandler.post(quickRefreshRunnable);
    }

    private void tryNextQuickEngine() {
        quickEngine = remainingEngines.poll();
        if (quickEngine == null && quickSpeed.comparing()) {
            quickEngine = quickSpeed.restoreBest(android.os.SystemClock.elapsedRealtime());
            appendAppDiagnostic("پایش سرعت", "بازگشت به آخرین موتورِ سریع‌تر — " + quickEngine);
            refillAlternatives(quickEngine);
        }
        quickSpeed.engineChanged();
        speedCheckRunning = false;
        healthFailures = 0;
        quickEngineConnected = false;
        nextHealthCheck = android.os.SystemClock.elapsedRealtime() + 20_000L;
        if (quickEngine == null) {
            quickConnect = false;
            publishDiscoveryStatus("اتصال خودکار تأیید نشد", "failed");
            getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE).edit()
                    .putString("quick_connection_result", "اتصال تأیید نشد").apply();
            return;
        }
        quickAttemptDeadline = android.os.SystemClock.elapsedRealtime()
                + NetworkConnectionPolicy.quickAttemptBudgetMs(quickEngine);
        appendAppDiagnostic("انتخاب خودکار", "آزمون " + quickEngine);
        getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE).edit()
                .putString("quick_connection_result", "در حال آزمون " + quickEngine)
                .remove("quick_speed_result").apply();
        switch (quickEngine) {
            case "Fluxcore", "Aether" -> requestNativeCore(quickEngine);
            case "SSTP" -> discoverSstp();
            case "sing-box" -> startSmartSingBox();
            // Standalone WireGuard is intentionally absent from quick-connect.
            case "OpenVPN" -> startSmartOpenVpnSearch();
        }
    }

    private void updateQuickConnection() {
        if (!quickConnect || statusPreferences == null) return;
        String lamp = statusPreferences.getString("connection_lamp_state", "");
        boolean activeVpn = hasActiveAndroidVpn();
        long now = android.os.SystemClock.elapsedRealtime();
        if (quickWaitingForStop) {
            if (!activeVpn && !wireGuardStopPending && !NativeCoreVpnService.isSessionRunning()
                    && now >= quickAttemptDeadline) {
                quickWaitingForStop = false;
                tryNextQuickEngine();
            } else if (now >= quickAttemptDeadline - NetworkConnectionPolicy.QUICK_STOP_MIN_MS
                    + NetworkConnectionPolicy.QUICK_STOP_TIMEOUT_MS) {
                quickConnect = false;
                quickWaitingForStop = false;
                String reason = "آزادسازی تونل تأیید نشد؛ برای جلوگیری از تداخل، موتور بعدی شروع نشد";
                statusPreferences.edit().putString("quick_connection_result", reason).apply();
                publishDiscoveryStatus(reason, "failed");
            }
            return;
        }
        boolean nativeCore = "Fluxcore".equals(quickEngine) || "Aether".equals(quickEngine);
        if (nativeCore && quickEngineConnected && "searching".equals(lamp)
                && activeVpn && NativeCoreVpnService.isSessionRunning()) {
            // Keep an established tunnel while the physical network is offline.
            return;
        }
        if ("failed".equals(lamp) || ("connected".equals(lamp) && !activeVpn
                    && !(nativeCore && NativeCoreVpnService.isSessionRunning()))
                || (!"connected".equals(lamp) && now >= quickAttemptDeadline)) {
            if (quickEngineConnected) {
                if (remainingEngines.isEmpty() && !quickSpeed.comparing())
                    refillAlternatives(quickEngine);
                if (remainingEngines.isEmpty() && quickSpeed.comparing())
                    remainingEngines.add(quickSpeed.bestEngine());
                quickSpeed.holdAfterHealthFailover(now);
                appendAppDiagnostic("پایش اتصال", quickEngine
                        + " — قطع اتصال؛ جابه‌جایی بر اساس سرعت ۱۵ دقیقه متوقف شد");
            }
            stopBeforeQuickFallback();
            return;
        }
        if (!"connected".equals(lamp) || !activeVpn) return;
        if (!quickEngineConnected) {
            quickEngineConnected = true;
            nextSpeedCheck = now + (quickSpeed.comparing() ? 2000L : 6000L);
            getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE).edit()
                    .putString("quick_connection_result", "تونل " + quickEngine + " فعال شد").apply();
        }
        if (now >= nextSpeedCheck && !speedCheckRunning && quickSpeed.canMeasure(now))
            checkQuickDownloadSpeed(nativeCore);
        if (nativeCore || now < nextHealthCheck) return;
        nextHealthCheck = Long.MAX_VALUE;
        int attempt = smartAttempt;
        String monitoredEngine = quickEngine;
        worker.execute(() -> {
            TunnelVerifier.Result result = TunnelVerifier.verify(this);
            boolean verified = result.verified;
            String failureReason = result.message;
            runOnUiThread(() -> {
                if (isDestroyed() || !quickConnect || attempt != smartAttempt) return;
                nextHealthCheck = android.os.SystemClock.elapsedRealtime() + 10_000L;
                healthFailures = verified ? 0 : healthFailures + 1;
                if (!verified) appendAppDiagnostic("پایش اتصال",
                        monitoredEngine + " — شکست بررسی " + healthFailures
                                + "/2؛ علت: " + failureReason);
                if (healthFailures < 2) return;
                if (remainingEngines.isEmpty() && !quickSpeed.comparing())
                    refillAlternatives(monitoredEngine);
                quickSpeed.holdAfterHealthFailover(android.os.SystemClock.elapsedRealtime());
                appendAppDiagnostic("پایش اتصال", quickEngine
                        + " — هر دو بررسی VPN ناموفق؛ آزمایش موتور بعدی");
                stopBeforeQuickFallback();
            });
        });
    }

    private String physicalNetworkSnapshot() {
        android.net.ConnectivityManager manager = getSystemService(android.net.ConnectivityManager.class);
        if (manager == null) return "";
        java.util.TreeSet<Long> handles = new java.util.TreeSet<>();
        for (android.net.Network network : manager.getAllNetworks()) {
            android.net.NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
            if (capabilities != null
                    && capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
                handles.add(network.getNetworkHandle());
        }
        return handles.isEmpty() ? "" : handles.toString();
    }

    private void checkQuickDownloadSpeed(boolean nativeCore) {
        speedCheckRunning = true;
        String engine = quickEngine;
        int attempt = smartAttempt;
        final String network = physicalNetworkSnapshot();
        worker.execute(() -> {
            long speed = nativeCore ? NativeCoreVpnService.sampleDownloadKbps()
                    : TunnelVerifier.sampleDownloadKbps(this);
            boolean youtubeReachable = !nativeCore || speed <= 0
                    || NativeCoreVpnService.youtubeReachable();
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing() || !quickConnect || smartAttempt != attempt
                        || !engine.equals(quickEngine)) return;
                speedCheckRunning = false;
                long now = android.os.SystemClock.elapsedRealtime();
                nextSpeedCheck = now + 45_000L;
                String currentNetwork = physicalNetworkSnapshot();
                boolean changedNetwork = !network.isEmpty() && !currentNetwork.isEmpty()
                        && !network.equals(currentNetwork);
                if (changedNetwork || !hasActiveAndroidVpn() || !"connected".equals(
                                statusPreferences.getString("connection_lamp_state", ""))) {
                    quickSpeed.engineChanged();
                    nextSpeedCheck = now + 5000L;
                    return;
                }
                String measurement = engine + " — " + (speed < 0 ? "نمونه در دسترس نبود"
                        : speed + " کیلوبیت‌برثانیه");
                if (!youtubeReachable) measurement += "؛ صفحهٔ یوتیوب پاسخ نداد";
                getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE).edit()
                        .putString("quick_speed_result", measurement).apply();
                // Slow fallback engines can still carry traffic when neither native engine works.
                if (!nativeCore) return;
                boolean wasComparing = quickSpeed.comparing();
                // One site being unavailable is diagnostic, not a speed measurement.
                switch (quickSpeed.measure(engine, speed, now)) {
                    case RECHECK -> nextSpeedCheck = now + 5000L;
                    case ACCEPT -> {
                        if (wasComparing) {
                            refillAlternatives(engine);
                            appendAppDiagnostic("پایش سرعت", "موتور جایگزین پذیرفته شد — " + measurement);
                        }
                    }
                    case SWITCH -> {
                        if (!wasComparing) {
                            remainingEngines.clear();
                            remainingEngines.add(NetworkConnectionPolicy.nativeSpeedAlternative(engine));
                        }
                        if (remainingEngines.isEmpty() && engine.equals(quickSpeed.bestEngine())) {
                            quickSpeed.restoreBest(now);
                            refillAlternatives(engine);
                            appendAppDiagnostic("پایش سرعت", "اتصال فعلی حفظ شد — " + measurement);
                            return;
                        }
                        appendAppDiagnostic("پایش سرعت", "آزمایش موتور جایگزین — " + measurement);
                        stopBeforeQuickFallback();
                    }
                }
            });
        });
    }

    private void refillAlternatives(String engine) {
        remainingEngines.clear();
        int current = quickEngineOrder.indexOf(engine);
        for (int offset = 1; offset < quickEngineOrder.size(); offset++) {
            remainingEngines.add(quickEngineOrder.get((current + offset) % quickEngineOrder.size()));
        }
    }

    private void advanceAtUserRequest() {
        if (!quickConnect || quickWaitingForStop || !quickEngineConnected || !hasActiveAndroidVpn()) return;
        quickSpeed.reset();
        if (remainingEngines.isEmpty()) refillAlternatives(quickEngine);
        if (remainingEngines.isEmpty()) return;
        appendAppDiagnostic("انتخاب خودکار", "آزمون موتور بعدی به درخواست کاربر");
        stopBeforeQuickFallback();
    }

    private void stopBeforeQuickFallback() {
        disconnectAllEngines();
        quickConnect = true;
        quickWaitingForStop = true;
        quickAttemptDeadline = android.os.SystemClock.elapsedRealtime()
                + NetworkConnectionPolicy.QUICK_STOP_MIN_MS;
        publishDiscoveryStatus("در انتظار آزاد شدن تونل برای آزمون موتور بعدی", "searching");
    }

    @Override protected void onStart() {
        super.onStart();
        if ("sing-box".equals(getPreferences(MODE_PRIVATE).getString("selected_engine", ""))) {
            getPreferences(MODE_PRIVATE).edit().remove("selected_engine").apply();
        }
        if (!xrayReceiverRegistered) {
            IntentFilter xrayFilter = new IntentFilter(XrayVpnService.EVENT);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(xrayReceiver, xrayFilter, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(xrayReceiver, xrayFilter);
            xrayReceiverRegistered = true;
        }
        if ("Xray".equals(getPreferences(MODE_PRIVATE).getString("selected_engine", ""))) {
            xrayBusy = xrayBusy || hasActiveAndroidVpn();
            if (xrayBusy) startService(new Intent(this, XrayVpnService.class).setAction(XrayVpnService.STATUS));
        }
        if (!singBoxReceiverRegistered) {
            IntentFilter filter = new IntentFilter(SingBoxVpnService.ACTION_EVENT);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(singBoxReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(singBoxReceiver, filter);
            }
            singBoxReceiverRegistered = true;
        }
        // Recover the latest service state in case its broadcast arrived while
        // this Activity was temporarily in the background.
        restoreSingBoxStatus();
    }

    private boolean singBoxProcessExitedAfter(long eventTime) {
        if (Build.VERSION.SDK_INT < 30 || eventTime <= 0L) return false;
        android.app.ActivityManager manager = getSystemService(android.app.ActivityManager.class);
        if (manager == null) return false;
        try {
            for (android.app.ApplicationExitInfo exit :
                    manager.getHistoricalProcessExitReasons(getPackageName(), 0, 5)) {
                if (exit.getTimestamp() >= eventTime
                        && (getPackageName() + ":singbox").equals(exit.getProcessName())) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
            // The absence of exit history does not prove a process is alive.
        }
        return false;
    }

    private void restoreSingBoxStatus() {
        if (!"sing-box".equals(getPreferences(MODE_PRIVATE).getString("selected_engine", ""))) return;
        Bundle prefs = SingBoxVpnService.readStatus(this);
        long eventTime = prefs.getLong("last_event_time", 0L);
        if (eventTime == 0L || System.currentTimeMillis() - eventTime > 10 * 60 * 1000L) return;
        String event = prefs.getString("last_event", "");
        String detail = prefs.getString("last_detail", "");
        if (!"STOPPED".equals(event) && !"ERROR".equals(event)
                && singBoxProcessExitedAfter(eventTime)) {
            setStatus("فرایند sing-box متوقف شد؛ گزارش عیب‌یابی را بررسی کنید");
            singBoxConnectButton.setEnabled(true);
            disconnectButton.setEnabled(false);
            return;
        }
        if ("STARTING".equals(event)) {
            setStatus("در حال راه‌اندازی موتور sing-box…");
            singBoxConnectButton.setEnabled(false);
        } else if ("ENGINE_STARTED".equals(event)) {
            singBoxConnectButton.setEnabled(true);
            disconnectButton.setEnabled(true);
            verifyTunnel("sing-box");
        } else if ("TUN_ESTABLISHED".equals(event)) {
            setStatus("تونل اندروید ایجاد شد؛ بررسی عبور واقعی اینترنت لازم است");
            singBoxConnectButton.setEnabled(true);
            disconnectButton.setEnabled(true);
        } else if ("STOPPED".equals(event)) {
            setStatus("اتصال VPN قطع شد");
            singBoxConnectButton.setEnabled(true);
            disconnectButton.setEnabled(false);
        } else if ("ERROR".equals(event)) {
            setStatus("خطای sing-box: " +
                    (detail == null || detail.trim().isEmpty() ? "نامشخص" : detail));
            singBoxConnectButton.setEnabled(true);
            disconnectButton.setEnabled(false);
        }
    }

    @Override protected void onStop() {
        if (singBoxReceiverRegistered) {
            unregisterReceiver(singBoxReceiver);
            singBoxReceiverRegistered = false;
        }
        super.onStop();
    }

    /**
     * A running engine or an established Android TUN is not proof of working VPN traffic.
     * Confirm that Android routes this app over a VPN transport and that HTTPS egress works.
     */
    private void verifyTunnel(String engineName) {
        if (worker.isShutdown()) return;
        boolean smartVerification = smartBusy && "sing-box".equals(engineName);
        int verificationAttempt = smartAttempt;
        long eventTime = "sing-box".equals(engineName)
                ? SingBoxVpnService.readStatus(this).getLong("last_event_time", 0L) : 0L;
        if ("sing-box".equals(engineName) && eventTime > 0) {
            if (eventTime == lastSingBoxVerificationEvent) return;
            lastSingBoxVerificationEvent = eventTime;
        }
        setStatus("تونل " + engineName + " آماده شد؛ در حال بررسی عبور واقعی اینترنت…");
        try {
            worker.execute(() -> {
                android.content.SharedPreferences singBoxStatus = "sing-box".equals(engineName)
                        ? getSharedPreferences("rahyab_singbox_status", MODE_PRIVATE) : null;
                if (singBoxStatus != null) {
                    singBoxStatus.edit().putString("verification_stage", "PROBE_STARTED").commit();
                }
                TunnelVerifier.Result probeResult = TunnelVerifier.verify(this);
                boolean processExited = singBoxProcessExitedAfter(eventTime);
                if (!probeResult.verified && !processExited && verificationAttempt == smartAttempt
                        && !Thread.currentThread().isInterrupted()) {
                    android.os.SystemClock.sleep(1500);
                    if (verificationAttempt == smartAttempt) {
                        probeResult = TunnelVerifier.verify(this);
                        processExited = singBoxProcessExitedAfter(eventTime);
                    }
                }
                final TunnelVerifier.Result result = probeResult;
                final boolean engineExited = processExited;
                if (singBoxStatus != null) {
                    singBoxStatus.edit().putString("verification_stage",
                            engineExited ? "ENGINE_PROCESS_EXITED"
                                    : result.verified ? "PROBE_VERIFIED" : "PROBE_FAILED")
                            .putString("verification_detail", result.message).commit();
                }
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || verificationAttempt != smartAttempt
                            || ("sing-box".equals(engineName) && !"sing-box".equals(
                                    getPreferences(MODE_PRIVATE).getString("selected_engine", "")))) return;
                    if (smartVerification) {
                        if (verificationAttempt != smartAttempt || !smartBusy) return;
                        boolean verified = !engineExited && result.verified;
                        if (verified) completeSmartAttempt("عبور اینترنت با sing-box تأیید شد", true);
                        else {
                            appendAppDiagnostic("آزمون sing-box", "گروه "
                                    + (smartSingBoxBatch + 1) + " — " + result.message);
                            advanceSmartSingBox(result.message);
                        }
                        return;
                    }
                    if (engineExited) {
                        setStatus("فرایند sing-box متوقف شد؛ گزارش عیب‌یابی را بررسی کنید");
                        disconnectButton.setEnabled(false);
                    } else if (result.verified) {
                        publishDiscoveryStatus("اتصال " + engineName + " تأیید شد • IP خروجی: "
                                + result.exitIp, "connected");
                    } else {
                        setStatus("اتصال " + engineName + " هنوز تأیید نشده: " + result.message);
                    }
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Activity is shutting down; do not report a false connection state.
        }
    }

    private void discoverFreeServers() {
        if (discoveryButton == null || !discoveryButton.isEnabled()) return;
        discoveryButton.setEnabled(false);
        setStatus("در حال دریافت فهرست سرورهای رایگان از منبع رسمی VPN Gate…");
        worker.execute(() -> {
            try {
                VpnGateProvider.Result result = VpnGateProvider.fetch();
                runOnUiThread(() -> {
                    discoveryButton.setEnabled(true);
                    if (isFinishing() || isDestroyed()) return;
                    int count = Math.min(result.servers.size(), 25);
                    String[] labels = new String[count];
                    for (int i = 0; i < count; i++) {
                        VpnGateProvider.Server server = result.servers.get(i);
                        String country = server.country.isEmpty() ? "کشور نامشخص" : server.country;
                        String host = server.hostName.isEmpty() ? server.ip : server.hostName;
                        String ping = server.advertisedPingMs == Integer.MAX_VALUE
                                ? "نامشخص" : server.advertisedPingMs + " ms";
                        long speedMb = server.advertisedSpeedBytesPerSecond / (1024L * 1024L);
                        labels[i] = country + " | " + host + "\n" + server.ip + ":" + server.port
                                + " | پینگ اعلامی: " + ping + " | سرعت اعلامی: " + speedMb + " MB/s";
                    }
                    setStatus("فهرست دریافت شد: " + result.servers.size()
                            + " پروفایل عمومی؛ هنوز هیچ سروری آزمایش یا متصل نشده است");
                    new AlertDialog.Builder(this)
                            .setTitle("سرورهای عمومی VPN Gate")
                            .setMessage("این سرورها داوطلبانه و عمومی‌اند. اطلاعات پینگ و سرعت را خود منبع اعلام کرده و کیفیت واقعی یا امنیت را ثابت نمی‌کند. در این مرحله فقط فهرست دریافت می‌شود؛ اتصال خودکار هنوز فعال نیست.")
                            .setItems(labels, (dialog, which) -> {
                                VpnGateProvider.Server selected = result.servers.get(which);
                                setStatus("سرور انتخاب‌شده فقط شناسایی شد: " + selected.ip
                                        + ":" + selected.port + "؛ موتور اتصال داخلی OpenVPN هنوز آماده نیست");
                            })
                            .setPositiveButton("بستن", null)
                            .show();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    discoveryButton.setEnabled(true);
                    if (isFinishing() || isDestroyed()) return;
                    setStatus("جستجوی سرورهای رایگان ناموفق بود: " + safeMessage(error));
                    Toast.makeText(this, "دریافت فهرست سرورها انجام نشد", Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private boolean canImportWireGuard() {
        if (!smartBusy && !quickConnect && !wireGuardStopPending && !xrayBusy && !hasActiveAndroidVpn()) return true;
        Toast.makeText(this, "برای آزمون فایل، اول اتصال فعلی را قطع کن", Toast.LENGTH_SHORT).show();
        return false;
    }

    private void chooseWireGuardFile() {
        if (!canImportWireGuard()) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"text/plain", "application/octet-stream"});
        startActivityForResult(intent, REQUEST_CONFIG);
    }

    private void chooseSingBoxFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        startActivityForResult(intent, REQUEST_SINGBOX_PROFILE);
    }

    private ArrayList<String> loadProtonProfiles() {
        ArrayList<String> profiles = new ArrayList<>();
        try {
            JSONArray saved = new JSONArray(getPreferences(MODE_PRIVATE).getString(PROTON_FILES, "[]"));
            for (int i = 0; i < saved.length(); i++) profiles.add(saved.getString(i));
        } catch (org.json.JSONException ignored) { }
        return profiles;
    }

    private void showProtonPanel() {
        ArrayList<String> profiles = loadProtonProfiles();
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20),dp(8),dp(20),dp(10));
        TextView help = new TextView(this);
        help.setText("فایل رسمی OpenVPN اندروید Proton را یک‌بار وارد کنید. برای اتصال، نام کاربری و رمز مخصوص OpenVPN را وارد کنید؛ رمز حساب Proton یا کد پیامک نیست.");
        form.addView(help);
        TextView count = new TextView(this);
        count.setText("فایل‌های آماده: " + profiles.size());
        form.addView(count);
        Button importButton = new Button(this);
        importButton.setText("افزودن فایل رسمی (.ovpn)");
        form.addView(importButton);
        Button guide = new Button(this);
        guide.setText("راهنمای دانلود از Proton");
        form.addView(guide);
        android.widget.EditText username = new android.widget.EditText(this);
        username.setHint("نام کاربری OpenVPN");
        username.setSingleLine(true);
        username.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        username.setSaveEnabled(false);
        username.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        form.addView(username);
        android.widget.EditText password = new android.widget.EditText(this);
        password.setHint("رمز OpenVPN");
        password.setSingleLine(true);
        password.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSaveEnabled(false);
        password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        form.addView(password);
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("اتصال Proton")
                .setView(form)
                .setNegativeButton("بستن", null)
                .setNeutralButton("پاک کردن فایل‌ها", null)
                .setPositiveButton("اتصال", null)
                .create();
        dialog.setOnDismissListener(d -> { username.getText().clear(); password.getText().clear(); });
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        importButton.setOnClickListener(v -> {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            try { startActivityForResult(picker, REQUEST_PROTON_FILES); dialog.dismiss(); }
            catch (RuntimeException ignored) { help.setText("فایل‌خوان گوشی در دسترس نیست."); }
        });
        guide.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://protonvpn.com/support/android-vpn-setup")));
                dialog.dismiss();
            } catch (RuntimeException ignored) { help.setText("مرورگر گوشی در دسترس نیست."); }
        });
        dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            if (profiles.isEmpty()) return;
            new android.app.AlertDialog.Builder(this).setMessage("فایل‌های واردشده از فیلتر محسن پاک شوند؟")
                .setNegativeButton("نه", null).setPositiveButton("پاک کن", (d,w) -> {
                    getPreferences(MODE_PRIVATE).edit().remove(PROTON_FILES).apply();
                    profiles.clear(); count.setText("فایل‌های آماده: ۰");
                }).show();
        });
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String u = username.getText().toString().trim();
            String p = password.getText().toString();
            if (profiles.isEmpty()) { help.setText("اول دست‌کم یک فایل رسمی Proton وارد کن."); return; }
            if (!u.matches("[!-~]{1,256}") || !p.matches("[!-~]{1,256}")) {
                help.setText("نام کاربری و رمز مخصوص OpenVPN را وارد کن؛ ایمیل، رمز حساب و کد ورود نباشد."); return;
            }
            if (smartBusy || quickConnect || wireGuardStopPending || disconnectButton.isEnabled()) {
                help.setText("اول اتصال فعلی را قطع کن، بعد دوباره بزن."); return;
            }
            pendingProtonUser = u;
            pendingProtonPassword = p;
            pendingOpenVpnProfiles = new ArrayList<>(profiles);
            pendingOpenVpnFile = true;
            dialog.dismiss();
            Intent permission = VpnService.prepare(this);
            if (permission == null) startOpenVpnService();
            else startActivityForResult(permission, REQUEST_OPENVPN_VPN_PERMISSION);
        });
    }

    private void importProtonProfiles(Intent data) {
        ArrayList<Uri> uris = new ArrayList<>();
        android.content.ClipData clip = data.getClipData();
        if (clip == null && data.getData() != null) uris.add(data.getData());
        if (clip != null) for (int i=0; i<Math.min(clip.getItemCount(), 12); i++)
            uris.add(clip.getItemAt(i).getUri());
        worker.execute(() -> {
            ArrayList<String> existing = loadProtonProfiles();
            int oldSize = existing.size();
            int limit = ir.emergencyconnect.engine.ProtonProfile.MAX_PROFILES;
            for (Uri uri : uris) {
                if (existing.size() >= limit) break;
                if (uri == null) continue;
                try (InputStream input = getContentResolver().openInputStream(uri)) {
                    if (input == null) continue;
                    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                    byte[] buffer = new byte[4096];
                    for (int read; (read = input.read(buffer)) != -1;) {
                        if (bytes.size() + read > ir.emergencyconnect.engine.ProtonProfile.MAX_BYTES)
                            throw new java.io.IOException("Profile too large");
                        bytes.write(buffer,0,read);
                    }
                    String profile = ir.emergencyconnect.engine.ProtonProfile.verified(
                            new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
                    if (!existing.contains(profile)) existing.add(profile);
                } catch (Exception ignored) { /* Unverified files never receive credentials. */ }
            }
            int added = existing.size() - oldSize;
            if (added > 0) getPreferences(MODE_PRIVATE).edit().putString(PROTON_FILES, new JSONArray(existing).toString()).apply();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                String message = added > 0 ? added + " فایل Proton اضافه شد."
                        : oldSize >= limit ? "حداکثر ۴ فایل جا می‌شود." : "فایل تازه‌ای اضافه نشد؛ فایل رسمی و غیرتکراری Proton انتخاب کن.";
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show();
                showProtonPanel();
            });
        });
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_PROTON_FILES) {
            if (resultCode == RESULT_OK && data != null) importProtonProfiles(data);
            return;
        }

        if (requestCode == REQUEST_QUICK_PERMISSION) {
            if (resultCode == RESULT_OK) startQuickConnection();
            return;
        }
        if (requestCode == REQUEST_NATIVE_CORE_PERMISSION) {
            if (resultCode == RESULT_OK) launchNativeCore();
            else {
                pendingNativeCore = null;
                if (smartBusy) completeSmartAttempt("اجازه VPN برای موتور جدید داده نشد", false);
            }
            return;
        }
        if (requestCode == REQUEST_SSTP_PERMISSION) {
            if (resultCode == RESULT_OK) launchSstp();
            else if (smartBusy && pendingSstpHosts != null) {
                pendingSstpHosts = null;
                completeSmartAttempt("مجوز اتصال SSTP صادر نشد", false);
            }
            return;
        }
        if (requestCode == REQUEST_OPENVPN_VPN_PERMISSION && resultCode != RESULT_OK) {
            pendingProtonUser = pendingProtonPassword = null;
            pendingOpenVpnProfiles = null;
            if (discoveryButton != null) discoveryButton.setEnabled(true);
            if (disconnectButton != null) disconnectButton.setEnabled(false);
            setStatus("اجازه ایجاد اتصال VPN داده نشد؛ برای اتصال هوشمند دوباره تلاش کنید");
            return;
        }
        if (requestCode == REQUEST_SINGBOX_VPN_PERMISSION && resultCode != RESULT_OK && smartBusy) {
            completeSmartAttempt("مجوز VPN داده نشد", false);
            return;
        }
        if (requestCode == REQUEST_SMART_WIREGUARD_PERMISSION) {
            if (resultCode == RESULT_OK && smartBusy) connectSmartWireGuard();
            else if (smartBusy) completeSmartAttempt("مجوز اتصال WireGuard صادر نشد", false);
            return;
        }
        if (requestCode == REQUEST_XRAY_PERMISSION) {
            if (resultCode == RESULT_OK) startXray();
            else {
                pendingXrayConfig = null;
                if (xrayTrialCount > 0) {
                    clearXrayTrials();
                    completeSmartAttempt("مجوز اتصال Xray صادر نشد", false);
                }
            }
            return;
        }
        if (requestCode == REQUEST_XRAY_FILE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null)
                importXrayFile(data.getData());
            return;
        }
        if (resultCode != RESULT_OK) return;
        if (requestCode == REQUEST_SMART_WIREGUARD && data != null) {
            if (!canImportWireGuard()) return;
            smartWireGuardProfiles.clear();
            android.content.ClipData selected = data.getClipData();
            int count = selected == null ? 1 : Math.min(selected.getItemCount(), 6);
            for (int i = 0; i < count; i++) {
                Uri uri = selected == null ? data.getData() : selected.getItemAt(i).getUri();
                if (uri == null) continue;
                try (InputStream input = getContentResolver().openInputStream(uri)) {
                    if (input != null) smartWireGuardProfiles.add(Config.parse(input));
                } catch (Exception ignored) {
                    // Test only valid imported WireGuard configurations.
                }
            }
            if (smartWireGuardProfiles.isEmpty()) setStatus("هیچ فایل WireGuard معتبری انتخاب نشد");
            else requestSmartWireGuard();
            return;
        }
        if (requestCode == REQUEST_SINGBOX_VPN_PERMISSION) {
            startSingBox();
            return;
        }
        if (requestCode == REQUEST_OPENVPN_VPN_PERMISSION) {
            startOpenVpnService();
            return;
        }
        if (data == null) return;
        if (requestCode == REQUEST_OPENVPN_FILE) {
            Uri uri = data.getData();
            if (uri == null || !discoveryButton.isEnabled()) return;
            try (InputStream input = getContentResolver().openInputStream(uri);
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                if (input == null) throw new java.io.IOException("فایل خوانده نشد");
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > 128 * 1024)
                        throw new java.io.IOException("حجم فایل بیشتر از ۱۲۸ کیلوبایت است");
                    output.write(buffer, 0, count);
                }
                String profile = new String(output.toByteArray(), StandardCharsets.UTF_8);
                if (profile.startsWith("\uFEFF")) profile = profile.substring(1);
                if (profile.indexOf(0) >= 0 || !java.util.regex.Pattern
                        .compile("(?m)^\\s*remote[ \\t]+\\S+").matcher(profile).find())
                    throw new java.io.IOException("فایل، نشانی سرور OpenVPN ندارد");
                final String selectedProfile = profile;
                new AlertDialog.Builder(this).setTitle("آزمون فایل OpenVPN")
                        .setMessage("فقط سرور همین فایل بررسی می‌شود.")
                        .setNegativeButton("لغو", null)
                        .setPositiveButton("آزمون اتصال", (dialog, which) -> {
                            beginFreshDiscoveryDiagnostics();
                            recordAttemptNetwork("openvpn");
                            pendingOpenVpnFile = true;
                            ArrayList<String> profiles = new ArrayList<>();
                            profiles.add(selectedProfile);
                            prepareSmartProfiles(profiles, "فایل OpenVPN آماده آزمون است", ++smartAttempt);
                        }).show();
            } catch (Exception error) {
                Toast.makeText(this, "خواندن فایل OpenVPN ناموفق بود: " + safeMessage(error),
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (requestCode == REQUEST_SINGBOX_PROFILE) {
            Uri uri = data.getData();
            if (uri == null) return;
            try (InputStream in = getContentResolver().openInputStream(uri);
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                if (in == null) throw new IllegalStateException("فایل قابل خواندن نیست");
                byte[] buffer = new byte[8192];
                int count;
                int totalBytes = 0;
                final int maxProfileBytes = 2 * 1024 * 1024;
                while ((count = in.read(buffer)) != -1) {
                    totalBytes += count;
                    if (totalBytes > maxProfileBytes) {
                        throw new IllegalArgumentException("حجم فایل پروفایل نباید بیشتر از ۲ مگابایت باشد");
                    }
                    out.write(buffer, 0, count);
                }
                pendingSingBoxJson = new String(out.toByteArray(), StandardCharsets.UTF_8);
                SingBoxProfile profile = SingBoxProfile.parse(pendingSingBoxJson);
                saveSingBoxProfile(pendingSingBoxJson, profile);
                singBoxConnectButton.setEnabled(true);
                setStatus("پروفایل آماده اتصال: " + profile.getProtocol()
                        + " | " + profile.getOutboundTag());
            } catch (Exception e) {
                setStatus("پروفایل sing-box معتبر نیست: " + safeMessage(e));
            }
        } else if (requestCode == REQUEST_CONFIG) {
            Uri uri = data.getData();
            if (uri == null || !canImportWireGuard()) return;
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IllegalStateException("فایل قابل خواندن نیست");
                Config profile = Config.parse(input);
                smartWireGuardProfiles.clear();
                smartWireGuardProfiles.add(profile);
                requestSmartWireGuard();
            } catch (Exception error) {
                setStatus("خواندن فایل WireGuard ناموفق بود: " + error.getClass().getSimpleName());
            }
        }
    }


    private JSONArray readSavedServers() {
        String raw = getSharedPreferences(PREFS_SERVERS, MODE_PRIVATE)
                .getString(KEY_SERVERS, "[]");
        try {
            return new JSONArray(raw);
        } catch (Exception ignored) {
            return new JSONArray();
        }
    }

    private void saveSingBoxProfile(String rawJson, SingBoxProfile profile) throws Exception {
        JSONArray old = readSavedServers();
        JSONArray updated = new JSONArray();
        JSONObject item = new JSONObject();
        item.put("tag", profile.getOutboundTag());
        item.put("protocol", profile.getProtocol());
        item.put("json", rawJson);
        boolean replaced = false;
        for (int i = 0; i < old.length(); i++) {
            JSONObject existing = old.optJSONObject(i);
            if (existing == null) continue;
            if (profile.getOutboundTag().equals(existing.optString("tag"))) {
                if (!replaced) {
                    updated.put(item);
                    replaced = true;
                }
            } else if (updated.length() < 99) {
                updated.put(existing);
            }
        }
        if (!replaced) updated.put(item);
        getSharedPreferences(PREFS_SERVERS, MODE_PRIVATE).edit()
                .putString(KEY_SERVERS, updated.toString()).apply();
    }

    private void showSavedServers() {
        JSONArray servers = readSavedServers();
        if (servers.length() == 0) {
            new AlertDialog.Builder(this).setTitle("سرورهای ذخیره‌شده")
                    .setMessage("هنوز سروری ذخیره نشده است. ابتدا فایل JSON یک سرور را وارد کنید.")
                    .setPositiveButton("متوجه شدم", null).show();
            return;
        }
        String[] labels = new String[servers.length()];
        for (int i = 0; i < servers.length(); i++) {
            JSONObject item = servers.optJSONObject(i);
            labels[i] = item == null ? "پروفایل نامعتبر" :
                    item.optString("tag", "بدون نام") + "  •  " +
                    item.optString("protocol", "نامشخص");
        }
        final int[] selected = {0};
        new AlertDialog.Builder(this)
                .setTitle("انتخاب سرور")
                .setSingleChoiceItems(labels, 0, (dialog, which) -> selected[0] = which)
                .setPositiveButton("انتخاب و اتصال", (dialog, which) -> {
                    JSONObject item = servers.optJSONObject(selected[0]);
                    if (item == null) {
                        setStatus("اطلاعات این سرور معتبر نیست");
                        return;
                    }
                    pendingSingBoxJson = item.optString("json", null);
                    if (pendingSingBoxJson == null || pendingSingBoxJson.trim().isEmpty()) {
                        setStatus("فایل ذخیره‌شده ناقص است");
                        return;
                    }
                    singBoxConnectButton.setEnabled(true);
                    setStatus("سرور انتخاب شد: " + labels[selected[0]]);
                    if (canStartManualVpn()) requestSingBoxConnection();
                })
                .setNegativeButton("بستن", null)
                .setNeutralButton("حذف سرور", (dialog, which) -> {
                    JSONArray remaining = new JSONArray();
                    for (int i = 0; i < servers.length(); i++) {
                        if (i != selected[0]) remaining.put(servers.optJSONObject(i));
                    }
                    getSharedPreferences(PREFS_SERVERS, MODE_PRIVATE).edit()
                            .putString(KEY_SERVERS, remaining.toString()).apply();
                    setStatus("سرور انتخاب‌شده از فهرست حذف شد");
                })
                .show();
    }



    private void showOtherImportDialog() {
        EditText input = new EditText(this);
        input.setHint("vmess://... یا trojan://...");
        input.setTextSize(13);
        input.setSingleLine(false);
        input.setMinLines(2);
        input.setMaxLines(5);
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        new AlertDialog.Builder(this)
                .setTitle("افزودن لینک VMess یا Trojan")
                .setMessage("لینک اشتراک را وارد کنید. فرمت‌های رایج VMess (TCP/WS) و Trojan (TCP/WS) پشتیبانی می‌شوند.")
                .setView(input)
                .setPositiveButton("بررسی و ذخیره", (dialog, which) -> {
                    try {
                        String generated = SingBoxProfile.fromOtherShareLink(
                                input.getText().toString().trim());
                        SingBoxProfile profile = SingBoxProfile.parse(generated);
                        pendingSingBoxJson = generated;
                        saveSingBoxProfile(generated, profile);
                        singBoxConnectButton.setEnabled(true);
                        setStatus("لینک " + profile.getProtocol() + " بررسی و ذخیره شد: "
                                + profile.getOutboundTag());
                    } catch (Exception e) {
                        setStatus("خطا در لینک: " + safeMessage(e));
                        Toast.makeText(this, safeMessage(e), Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("انصراف", null)
                .show();
    }

    private void showVlessImportDialog() {
        EditText input = new EditText(this);
        input.setHint("vless://...");
        input.setTextSize(13);
        input.setSingleLine(false);
        input.setMinLines(2);
        input.setMaxLines(5);
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        new AlertDialog.Builder(this)
                .setTitle("افزودن لینک VLESS")
                .setMessage("لینک اشتراک VLESS را وارد کنید. فعلاً لینک‌های TCP، WebSocket و gRPC پشتیبانی می‌شوند.")
                .setView(input)
                .setPositiveButton("بررسی و ذخیره", (dialog, which) -> {
                    try {
                        String generated = SingBoxProfile.fromShareLink(
                                input.getText().toString().trim());
                        SingBoxProfile profile = SingBoxProfile.parse(generated);
                        pendingSingBoxJson = generated;
                        saveSingBoxProfile(generated, profile);
                        singBoxConnectButton.setEnabled(true);
                        setStatus("لینک VLESS بررسی و ذخیره شد: " + profile.getOutboundTag());
                    } catch (Exception e) {
                        setStatus("خطا در لینک VLESS: " + safeMessage(e));
                        Toast.makeText(this, safeMessage(e), Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("انصراف", null)
                .show();
    }

    private boolean canStartManualVpn() {
        boolean searching = "searching".equals(getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE)
                .getString("connection_lamp_state", ""));
        if (!searching && !smartBusy && !quickConnect && !wireGuardStopPending && !xrayBusy
                && !NativeCoreVpnService.isSessionRunning()
                && !hasActiveAndroidVpn()) return true;
        Toast.makeText(this, "اول اتصال یا آزمون فعلی را قطع کنید", Toast.LENGTH_SHORT).show();
        return false;
    }

    private void showXrayImport() {
        if (!canStartManualVpn()) return;
        EditText input = new EditText(this);
        input.setHint("لینک VLESS یا متن JSON");
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT |
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD |
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS |
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMaxLines(4);
        if (Build.VERSION.SDK_INT >= 26) input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Xray آزمایشی").setView(input)
                .setPositiveButton("اتصال", null).setNegativeButton("انصراف", null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            if (!canStartManualVpn()) return;
            try {
                pendingXrayConfig = XrayProfile.fromInput(input.getText().toString());
            } catch (Exception e) {
                String message = e instanceof XrayProfile.ImportError
                        ? e.getMessage() : "آماده‌سازی تنظیمات Xray ناموفق بود";
                input.setError(message);
                setStatus("ورود تنظیمات Xray: " + message);
                return;
            }
            dialog.dismiss();
            requestXrayPermission();
        });
    }

    private void importXrayFile(Uri uri) {
        if (!canStartManualVpn()) return;
        int attempt = smartAttempt;
        worker.execute(() -> {
            try (InputStream input = getContentResolver().openInputStream(uri);
                 ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                if (input == null) throw new java.io.IOException();
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (attempt != smartAttempt) return;
                    if (bytes.size() + count > 128 * 1024)
                        throw new XrayProfile.ImportError("حجم فایل بیشتر از ۱۲۸ کیلوبایت است");
                    bytes.write(buffer, 0, count);
                }
                String config = XrayProfile.fromInput(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                runOnUiThread(() -> {
                    if (isDestroyed() || attempt != smartAttempt || !canStartManualVpn()) return;
                    pendingXrayConfig = config;
                    requestXrayPermission();
                });
            } catch (Exception error) {
                String message = error instanceof XrayProfile.ImportError ? error.getMessage()
                        : "خواندن فایل Xray ناموفق بود";
                runOnUiThread(() -> {
                    if (!isDestroyed() && attempt == smartAttempt) setStatus(message);
                });
            }
        });
    }

    private void startXrayDiscovery() {
        if (!canStartManualVpn()) return;
        smartBusy = true;
        int attempt = ++smartAttempt;
        publishDiscoveryStatus("در حال جست‌وجوی سرور Xray…", "searching");
        worker.execute(() -> {
            try {
                PublicProxyProvider.XraySources feed = PublicProxyProvider.fetchXray(
                        url -> url.openConnection(java.net.Proxy.NO_PROXY), () -> attempt != smartAttempt,
                        java.util.Set.of(), 24);
                java.util.List<String> all = feed.candidates();
                java.util.List<String> candidates = new java.util.ArrayList<>();
                if (!all.isEmpty()) {
                    android.content.SharedPreferences settings = getPreferences(MODE_PRIVATE);
                    int start = Math.floorMod(settings.getInt("xray_catalog_cursor", 0), all.size());
                    settings.edit().putInt("xray_catalog_cursor", (start + 5) % all.size()).apply();
                    for (int offset = 0; offset < all.size() && candidates.size() < 5; offset++) {
                        candidates.add(all.get((start + offset) % all.size()));
                    }
                    // Old Xray HTTP-only favorites are intentionally not reused
                    // until there is evidence of actual media playback.
                }
                runOnUiThread(() -> {
                    if (isDestroyed() || attempt != smartAttempt) return;
                    if (candidates.isEmpty()) {
                        completeSmartAttempt("سرور سازگار با Xray در فهرست آنلاین پیدا نشد", false);
                        return;
                    }
                    appendAppDiagnostic("Xray", "منابع سازگار: " + feed.label()
                            + "؛ گزینه‌های آزمون: " + candidates.size());
                    xrayCandidates.addAll(candidates);
                    xrayTrialCount = candidates.size();
                    xrayTrialIndex = 0;
                    pendingXrayConfig = xrayCandidates.removeFirst();
                    requestXrayPermission();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (!isDestroyed() && attempt == smartAttempt)
                        completeSmartAttempt("دریافت فهرست آنلاین Xray ناموفق بود", false);
                });
            }
        });
    }

    private void retryXrayAfterTunnelCloses(int attempt, int waits) {
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (isDestroyed() || attempt != smartAttempt || xrayTrialCount == 0) return;
            if (hasActiveAndroidVpn()) {
                if (waits < 10) retryXrayAfterTunnelCloses(attempt, waits + 1);
                else {
                    clearXrayTrials();
                    completeSmartAttempt("تونل قبلی هنوز آزاد نشده است", false);
                }
                return;
            }
            pendingXrayConfig = xrayCandidates.removeFirst();
            startXray();
        }, 300);
    }

    private void clearXrayTrials() {
        xrayCandidates.clear();
        xrayTryingAlternative = false;
        xrayTrialCount = 0;
        xrayTrialIndex = 0;
    }

    private void requestXrayPermission() {
        Intent permission = VpnService.prepare(this);
        if (permission != null) startActivityForResult(permission, REQUEST_XRAY_PERMISSION);
        else startXray();
    }

    private void startXray() {
        String config = pendingXrayConfig;
        pendingXrayConfig = null;
        if (config == null) return;
        boolean automatic = xrayTrialCount > 0;
        if (automatic && hasActiveAndroidVpn()) {
            clearXrayTrials();
            completeSmartAttempt("ابتدا اتصال فعلی را قطع کنید", false);
            return;
        }
        if (!automatic) {
            if (!canStartManualVpn()) return;
            ++smartAttempt;
        }
        xrayBusy = true;
        try { activeXrayEndpointKey = XrayProfile.relayKey(config); }
        catch (org.json.JSONException ignored) { activeXrayEndpointKey = null; }
        getPreferences(MODE_PRIVATE).edit().putString("selected_engine", "Xray").apply();
        publishDiscoveryStatus(automatic
                ? "آزمون سرور Xray " + (++xrayTrialIndex) + " از " + xrayTrialCount
                : "در حال راه‌اندازی Xray آزمایشی…", "searching");
        try {
            startForegroundService(new Intent(this, XrayVpnService.class).putExtra("config", config)
                    .putExtra("measure_quality", automatic));
        } catch (RuntimeException ignored) {
            xrayBusy = false;
            getPreferences(MODE_PRIVATE).edit().remove("selected_engine").apply();
            if (automatic) {
                clearXrayTrials();
                smartBusy = false;
            }
            publishDiscoveryStatus("ارسال درخواست راه‌اندازی Xray ناموفق بود", "failed");
        }
    }

    private void requestSingBoxConnection() {
        if (!smartBusy && !canStartManualVpn()) return;
        if (pendingSingBoxJson == null) {
            setStatus("ابتدا فایل JSON سرور را وارد کنید");
            return;
        }
        Intent permission = VpnService.prepare(this);
        if (permission != null) {
            startActivityForResult(permission, REQUEST_SINGBOX_VPN_PERMISSION);
        } else {
            startSingBox();
        }
    }

    private void startSingBox() {
        if (!smartBusy && !canStartManualVpn()) return;
        getPreferences(MODE_PRIVATE).edit().putString("selected_engine", "sing-box").apply();
        if (pendingSingBoxJson == null) return;
        try {
            getSharedPreferences("rahyab_singbox_status", MODE_PRIVATE).edit()
                    .putString("verification_stage", "START_REQUESTED").apply();
            setStatus("درخواست راه‌اندازی موتور sing-box ارسال شد…");
            SingBoxVpnService.start(getApplicationContext(),
                    SingBoxProfile.prepareForLaunch(pendingSingBoxJson));
        } catch (Exception e) {
            if (smartBusy) completeSmartAttempt("شروع sing-box ناموفق بود", false);
            else setStatus("شروع sing-box ناموفق بود: " + safeMessage(e));
        }
    }

    private void beginSmartAttempt(String message) {
        smartBusy = true;
        ++smartAttempt;
        stopService(new Intent(this, RahYabVpnService.class));
        stopService(new Intent(this, kittoku.osc.service.SstpVpnService.class));
        SingBoxVpnService.stop(this);
        publishDiscoveryStatus(message, "searching");
    }

    private void completeSmartAttempt(String message, boolean verified) {
        smartBusy = false;
        publishDiscoveryStatus(message, verified ? "connected" : "failed");
    }

    private void startSmartSingBox() {
        recordAttemptNetwork("singbox");
        beginSmartAttempt("در حال دریافت فهرست VLESS و Trojan…");
        int attempt = smartAttempt;
        worker.execute(() -> {
            try {
                stopWireGuardTunnel();
                PublicProxyProvider.Result result = PublicProxyProvider.fetch(
                        url -> url.openConnection(java.net.Proxy.NO_PROXY),
                        () -> attempt != smartAttempt);
                ArrayList<String> batches = PublicProxyProvider.buildBatches(result.profile);
                runOnUiThread(() -> {
                    if (attempt != smartAttempt || isDestroyed()) return;
                    smartSingBoxBatches.clear();
                    smartSingBoxBatches.addAll(batches);
                    smartSingBoxBatch = 0;
                    singBoxAdvancePending = false;
                    appendAppDiagnostic("sing-box", "منابع: " + result.source
                            + " | سرورهای قابل آزمون: " + result.count);
                    launchSingBoxBatch();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (attempt == smartAttempt && !isDestroyed())
                        completeSmartAttempt("دریافت فهرست sing-box ناموفق بود: " + safeMessage(error), false);
                });
            }
        });
    }

    private void launchSingBoxBatch() {
        singBoxAdvancePending = false;
        pendingSingBoxJson = smartSingBoxBatches.get(smartSingBoxBatch);
        publishDiscoveryStatus("آزمون مرحلهٔ " + (smartSingBoxBatch + 1) + " از "
                + smartSingBoxBatches.size() + " sing-box", "searching");
        requestSingBoxConnection();
    }

    private void advanceSmartSingBox(String failure) {
        if (!smartBusy || singBoxAdvancePending) return;
        singBoxAdvancePending = true;
        final int attempt = smartAttempt;
        final int failedIndex = smartSingBoxBatch;
        appendAppDiagnostic("sing-box", "مرحلهٔ " + (failedIndex + 1)
                + " — " + failure);
        // The previous libbox service needs time to release its TUN/FD;
        // immediately starting the next one can produce a misleading cascade.
        SingBoxVpnService.stop(this);
        if (++smartSingBoxBatch < smartSingBoxBatches.size()) {
            statusRefreshHandler.postDelayed(() -> {
                if (attempt != smartAttempt || !smartBusy || isDestroyed()) return;
                launchSingBoxBatch();
            }, 1500L);
        } else {
            completeSmartAttempt("عبور اینترنت با sing-box تأیید نشد: " + failure, false);
        }
    }

    private void showWireGuardSources() {
        EditText links = new EditText(this);
        links.setHint("لینک مستقیم HTTPS فایل .conf (نه صفحهٔ وب)، هر خط یک لینک");
        links.setText(getPreferences(MODE_PRIVATE).getString("wireguard_sources", ""));
        new AlertDialog.Builder(this).setTitle("منابع WireGuard")
                .setView(links)
                .setNegativeButton("بستن", null)
                .setNeutralButton("انتخاب فایل از گوشی", (dialog, which) -> {
                    Intent files = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    startActivityForResult(files, REQUEST_SMART_WIREGUARD);
                })
                .setPositiveButton("ذخیره و دریافت", (dialog, which) -> {
                    String sources = links.getText().toString().trim();
                    getPreferences(MODE_PRIVATE).edit().putString("wireguard_sources", sources).apply();
                    if (!sources.isEmpty()) fetchWireGuardProfiles(sources);
                }).show();
    }

    private void fetchWireGuardProfiles(String sources) {
        recordAttemptNetwork("wireguard");
        beginSmartAttempt("در حال دریافت پروفایل‌های WireGuard…");
        int attempt = smartAttempt;
        worker.execute(() -> {
            ArrayList<Config> downloaded = new ArrayList<>();
            try { stopWireGuardTunnel(); }
            catch (Exception ignored) { }
            int checked = 0;
            ArrayList<String> sourceResults = new ArrayList<>();
            for (String line : sources.split("\\R")) {
                if (attempt != smartAttempt || checked == 6) break;
                String address = line.trim();
                if (address.isEmpty()) continue;
                checked++;
                try {
                    downloaded.add(fetchWireGuardProfile(address));
                    sourceResults.add("منبع " + checked + " — پروفایل معتبر");
                } catch (com.wireguard.config.BadConfigException error) {
                    sourceResults.add("منبع " + checked + " — قالب پروفایل نامعتبر");
                } catch (java.io.IOException | RuntimeException error) {
                    // Never include URL, private keys or profile text in diagnostics.
                    String code = error.getMessage();
                    String reason = error instanceof java.net.SocketTimeoutException ? "پایان مهلت دریافت"
                            : error instanceof java.net.UnknownHostException ? "خطای DNS"
                            : error instanceof javax.net.ssl.SSLException ? "خطای TLS"
                            : code != null && code.matches("HTTP [0-9]{3}") ? "خطای " + code
                            : "HTML_PROFILE".equals(code) ? "لینک صفحه وب است، نه فایل conf"
                            : "REDIRECT_LIMIT".equals(code) ? "تغییر مسیر بیش از حد"
                            : "HTTPS_REQUIRED".equals(code) ? "نشانی HTTPS معتبر لازم است"
                            : "دریافت فایل ناموفق";
                    sourceResults.add("منبع " + checked + " — " + reason);
                }
            }
            runOnUiThread(() -> {
                if (attempt != smartAttempt || isDestroyed() || isFinishing()) return;
                for (String result : sourceResults) appendAppDiagnostic("WireGuard", result);
                if (!downloaded.isEmpty()) {
                    smartWireGuardProfiles.clear();
                    smartWireGuardProfiles.addAll(downloaded);
                }
                if (smartWireGuardProfiles.isEmpty()) {
                    completeSmartAttempt("هیچ پروفایل معتبری از لینک‌های WireGuard دریافت نشد", false);
                } else {
                    requestSmartWireGuard();
                }
            });
        });
    }


    private Config fetchWireGuardProfile(String address)
            throws java.io.IOException, com.wireguard.config.BadConfigException {
        java.net.URL url = new java.net.URL(address);
        for (int redirect = 0; redirect <= 3; redirect++) {
            if (!"https".equalsIgnoreCase(url.getProtocol()) || url.getHost().isEmpty()
                    || url.getUserInfo() != null || url.getHost().endsWith(".local"))
                throw new java.io.IOException("HTTPS_REQUIRED");
            javax.net.ssl.HttpsURLConnection connection =
                    (javax.net.ssl.HttpsURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(5000);
                int code = connection.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || redirect == 3) throw new java.io.IOException("REDIRECT_LIMIT");
                    url = new java.net.URL(url, location);
                    continue;
                }
                if (code != 200) throw new java.io.IOException("HTTP " + code);
                try (InputStream input = connection.getInputStream();
                     ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[4096];
                    int count;
                    long deadline = android.os.SystemClock.elapsedRealtime() + 8000L;
                    while ((count = input.read(buffer)) != -1) {
                        if (output.size() + count > 64 * 1024
                                || android.os.SystemClock.elapsedRealtime() >= deadline)
                            throw new java.io.IOException("PROFILE_LIMIT");
                        output.write(buffer, 0, count);
                    }
                    byte[] body = output.toByteArray();
                    String prefix = new String(body, 0, Math.min(body.length, 256),
                            StandardCharsets.UTF_8).trim().toLowerCase(java.util.Locale.ROOT);
                    if (prefix.startsWith("<!doctype") || prefix.startsWith("<html"))
                        throw new java.io.IOException("HTML_PROFILE");
                    return Config.parse(new java.io.ByteArrayInputStream(body));
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new java.io.IOException("REDIRECT_LIMIT");
    }

    private void requestSmartWireGuard() {
        Intent permission = VpnService.prepare(this);
        if (!smartBusy) beginSmartAttempt("در حال آماده‌سازی WireGuard…");
        if (permission != null) startActivityForResult(permission, REQUEST_SMART_WIREGUARD_PERMISSION);
        else connectSmartWireGuard();
    }

    private void connectSmartWireGuard() {
        if (smartWireGuardProfiles.isEmpty()) return;
        recordAttemptNetwork("wireguard");
        getPreferences(MODE_PRIVATE).edit().putString("selected_engine", "WireGuard").apply();
        beginSmartAttempt("در حال آزمون پروفایل‌های WireGuard…");
        int attempt = smartAttempt;
        ArrayList<Config> profiles = new ArrayList<>(smartWireGuardProfiles);
        worker.execute(() -> {
            boolean verified = false;
            StringBuilder results = new StringBuilder();
            for (int i = 0; i < profiles.size(); i++) {
                Config profile = profiles.get(i);
                if (attempt != smartAttempt) break;
                try {
                    stopWireGuardTunnel();
                    synchronized (wireGuardStateLock) {
                        if (attempt != smartAttempt) break;
                        if (wireGuardBackend.setState(wireGuardTunnel, Tunnel.State.UP, profile) != Tunnel.State.UP) {
                            results.append(i + 1).append(" — تونل شروع نشد\n");
                            continue;
                        }
                    }
                    TunnelVerifier.Result result = TunnelVerifier.verify(this);
                    if (!result.verified && attempt == smartAttempt
                            && !Thread.currentThread().isInterrupted()) {
                        android.os.SystemClock.sleep(1200);
                        if (attempt == smartAttempt) result = TunnelVerifier.verify(this);
                    }
                    if (attempt != smartAttempt) break;
                    results.append(i + 1).append(" — ").append(result.verified
                            ? "HTTPS تأیید شد"
                            : wireGuardHandshakeStatus() + "؛ " + result.message).append('\n');
                    if (result.verified) {
                        verified = true;
                        break;
                    }
                } catch (Exception error) {
                    results.append(i + 1).append(" — ").append(error.getClass().getSimpleName()).append('\n');
                }
            }
            if (!verified || attempt != smartAttempt) {
                try { stopWireGuardTunnel(); }
                catch (Exception ignored) { }
            }
            final boolean connected = verified;
            runOnUiThread(() -> {
                if (attempt == smartAttempt && !isDestroyed()) {
                    getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE).edit()
                            .putString("wireguard_attempt_results", results.toString()).apply();
                    completeSmartAttempt(connected ? "عبور اینترنت با WireGuard تأیید شد"
                            : "اتصال WireGuard تأیید نشد", connected);
                }
            });
        });
    }

    private void stopWireGuardTunnel() throws Exception {
        synchronized (wireGuardStateLock) {
            wireGuardBackend.setState(wireGuardTunnel, Tunnel.State.DOWN, null);
        }
    }

    /**
     * Publish discovery state to the same shared status channel used by the
     * foreground service. The Activity's live refresh must not overwrite a
     * locally displayed discovery message with an old "disconnected" value.
     */
    private void publishDiscoveryStatus(String message, String lampState) {
        if (status != null) status.setText(message);
        getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE).edit()
                .putString("service_status_message", message)
                .putLong("service_status_updated_at", System.currentTimeMillis())
                .putString("connection_lamp_state", lampState)
                .apply();
    }

    private void beginFreshDiscoveryDiagnostics() {
        android.content.SharedPreferences diagnostics =
                getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE);
        diagnostics.edit()
                .putString("discovery_attempt_started_at",
                        new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS",
                                java.util.Locale.US).format(new java.util.Date()))
                .remove("native_last_event")
                .remove("native_event_history")
                .remove("native_last_event_at")
                .remove("native_last_event_name")
                .remove("native_last_event_detail")
                .remove("native_last_failure_class")
                .remove("native_last_failure_at")
                .remove("native_last_failure_event")
                .remove("native_last_failure_detail")
                .remove("native_connected_event_at")
                .remove("native_disconnected_event_at")
                .remove("native_disconnected_event_detail")
                .remove("auto_last_attempt_endpoint")
                .remove("auto_last_attempt_protocol")
                .remove("auto_last_attempt_started_at")
                .remove("auto_last_attempt_finished_at")
                .remove("auto_last_attempt_outcome")
                .remove("auto_last_attempt_connected_event")
                .remove("auto_last_attempt_callback_received")
                .remove("auto_current_endpoint")
                .remove("auto_current_protocol")
                .remove("auto_current_started_at")
                .remove("auto_current_wait_state")
                .remove("service_start_error")
                .remove("session_start_result")
                .commit();
    }

    private static final int SMART_PROFILE_LIMIT = 30;
    private static final long SMART_PROFILE_CACHE_MAX_AGE_MS = 6 * 60 * 60 * 1000L;

    private void cacheSmartProfiles(ArrayList<String> profiles) {
        JSONArray snapshot = new JSONArray();
        for (String profile : profiles) snapshot.put(profile);
        getSharedPreferences("rah_yab_discovery_cache", MODE_PRIVATE).edit()
                .putLong("saved_at_ms", System.currentTimeMillis())
                .putString("profiles_json", snapshot.toString())
                .apply();
    }

    private ArrayList<String> loadRecentSmartProfiles() {
        android.content.SharedPreferences cache =
                getSharedPreferences("rah_yab_discovery_cache", MODE_PRIVATE);
        ArrayList<String> profiles = new ArrayList<>();
        long age = System.currentTimeMillis() - cache.getLong("saved_at_ms", 0L);
        if (age < 0 || age >= SMART_PROFILE_CACHE_MAX_AGE_MS) return profiles;
        try {
            JSONArray snapshot = new JSONArray(cache.getString("profiles_json", "[]"));
            for (int i = 0; i < snapshot.length() && profiles.size() < SMART_PROFILE_LIMIT; i++) {
                String profile = snapshot.optString(i, "");
                if (!profile.isEmpty()) profiles.add(profile);
            }
        } catch (org.json.JSONException ignored) {
            // An unreadable snapshot cannot be used for discovery.
        }
        return profiles;
    }

    private void prepareSmartProfiles(ArrayList<String> profiles, String status, int attempt) {
        runOnUiThread(() -> {
            if (attempt != smartAttempt || isFinishing() || isDestroyed()) return;
            pendingOpenVpnProfiles = profiles;
            publishDiscoveryStatus(status, "searching");
            Intent permission = VpnService.prepare(this);
            if (permission != null) {
                startActivityForResult(permission, REQUEST_OPENVPN_VPN_PERMISSION);
            } else {
                startOpenVpnService();
            }
        });
    }

    private void startSmartOpenVpnSearch() {
        if (discoveryButton == null || (!discoveryButton.isEnabled() && !quickConnect)) return;
        pendingOpenVpnFile = false;
        int attempt = ++smartAttempt;
        discoveryButton.setEnabled(false);
        beginFreshDiscoveryDiagnostics();
        recordAttemptNetwork("openvpn");
        publishDiscoveryStatus("در حال جستجوی سرورهای رایگان و آماده‌سازی آزمون اتصال…", "searching");
        worker.execute(() -> {
            try {
                VpnGateProvider.Result result = VpnGateProvider.fetch();
                ArrayList<String> profiles = new ArrayList<>();
                java.util.HashSet<String> seen = new java.util.HashSet<>();
                for (VpnGateProvider.Server server : result.servers) {
                    if (profiles.size() >= SMART_PROFILE_LIMIT) break;
                    if (server.openVpnProfile != null && !server.openVpnProfile.isEmpty()
                            && seen.add(server.endpointKey())) {
                        profiles.add(server.openVpnProfile);
                    }
                }
                if (profiles.isEmpty()) throw new IllegalStateException("پروفایل قابل استفاده‌ای پیدا نشد");
                cacheSmartProfiles(profiles);
                prepareSmartProfiles(profiles,
                        profiles.size() + " پروفایل دریافت شد؛ برای اجازه VPN آماده‌اید", attempt);
            } catch (Exception error) {
                ArrayList<String> cachedProfiles = loadRecentSmartProfiles();
                if (cachedProfiles.isEmpty()) {
                    ir.emergencyconnect.engine.RecentRelayStore.Entry previous =
                            ir.emergencyconnect.engine.RecentRelayStore.load(this,
                                    ir.emergencyconnect.engine.RecentRelayStore.physicalTransport(this));
                    if (previous != null) cachedProfiles.add(previous.profile);
                }
                if (!cachedProfiles.isEmpty()) {
                    prepareSmartProfiles(cachedProfiles,
                            "دریافت فهرست تازه ناموفق بود؛ آزمون "
                                    + cachedProfiles.size() + " پروفایل ذخیره‌شده؛ "
                                    + safeMessage(error), attempt);
                    return;
                }
                runOnUiThread(() -> {
                    if (attempt != smartAttempt) return;
                    discoveryButton.setEnabled(true);
                    if (!isFinishing() && !isDestroyed())
                        publishDiscoveryStatus("جستجوی هوشمند ناموفق بود: " + safeMessage(error), "failed");
                });
            }
        });
    }

    private void startOpenVpnService() {
        final String protonUser = pendingProtonUser, protonPassword = pendingProtonPassword;
        pendingProtonUser = pendingProtonPassword = null;
        final boolean proton = protonUser != null && protonPassword != null;

        getPreferences(MODE_PRIVATE).edit().putString("selected_engine", "OpenVPN").apply();
        if (pendingOpenVpnProfiles == null || pendingOpenVpnProfiles.isEmpty()) {
            setStatus("فهرست سرورها آماده نیست؛ دوباره اتصال هوشمند را بزنید");
            return;
        }
        final int attempt = smartAttempt;
        final boolean fileOnly = pendingOpenVpnFile;
        final ArrayList<String> launchProfiles = new ArrayList<>(pendingOpenVpnProfiles);
        setStatus("در حال آماده‌سازی OpenVPN 3 و آزمون سرورها؛ اتصال تا تأیید اینترنت قطعی اعلام نمی‌شود…");
        discoveryButton.setEnabled(false);
        disconnectButton.setEnabled(true);
        // Android allows only one active VpnService tunnel. Stop the other engines
        // before starting OpenVPN, and serialize WireGuard teardown on the worker.
        SingBoxVpnService.stop(getApplicationContext());
        worker.execute(() -> {
            try {
                stopWireGuardTunnel();
            } catch (Exception ignored) { }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                Intent service = new Intent(this, RahYabVpnService.class);
                service.setAction(RahYabVpnService.ACTION_START);
                if (attempt != smartAttempt) return;
                String requestId = "rah-" + System.currentTimeMillis();
                service.putStringArrayListExtra(RahYabVpnService.EXTRA_PROFILES, launchProfiles);
                service.putExtra(RahYabVpnService.EXTRA_FILE_ONLY, fileOnly);
                service.putExtra(RahYabVpnService.EXTRA_PROTON, proton);
                service.putExtra(RahYabVpnService.EXTRA_REQUEST_ID, requestId);
                try {
                    // Start a fresh diagnostic attempt so old service/JNI events
                    // cannot be mistaken for the current launch.
                    android.content.SharedPreferences diagnostics =
                            getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE);
                    JSONArray pendingJson = new JSONArray();
                    for (String profile : launchProfiles) pendingJson.put(profile);
                    getSharedPreferences("rah_yab_pending_start", MODE_PRIVATE).edit()
                            .putString("request_id", requestId)
                            .putLong("created_at_ms", System.currentTimeMillis())
                            .putBoolean("file_only", fileOnly)
                            .putBoolean("proton", proton)
                            .putString("profiles_json", pendingJson.toString())
                            .commit();
                    diagnostics.edit()
                            .putString("service_launch_requested_at",
                                    new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                                            java.util.Locale.US).format(new java.util.Date()))
                            .putString("service_launch_request_id", requestId)
                            .remove("service_claimed_request_id")
                            .remove("service_start_claimed_at")
                            .remove("service_start_recovery")
                            .remove("service_start_recovery_error")
                            .remove("service_start_duplicate_ignored")
                            .remove("service_start_cancelled_request_id")
                            .remove("service_start_command_entered")
                            .remove("service_start_received")
                            .remove("native_bind_result")
                            .remove("foreground_service_type")
                            .remove("service_start_error")
                            .remove("session_start_result")
                            .remove("native_last_event")
                            .remove("native_event_history")
                            .remove("native_last_event_at")
                            .remove("native_last_event_name")
                            .remove("native_last_event_detail")
                            .remove("native_last_failure_class")
                            .remove("native_last_failure_at")
                            .remove("native_last_failure_event")
                            .remove("native_last_failure_detail")
                            .remove("native_connected_event_at")
                            .remove("native_disconnected_event_at")
                            .remove("native_disconnected_event_detail")
                            .remove("auto_last_attempt_endpoint")
                            .remove("auto_last_attempt_protocol")
                            .remove("auto_last_attempt_started_at")
                            .remove("auto_last_attempt_finished_at")
                            .remove("auto_last_attempt_outcome")
                            .remove("auto_last_attempt_connected_event")
                            .remove("auto_last_attempt_callback_received")
                            .remove("auto_current_endpoint")
                            .remove("auto_current_protocol")
                            .remove("auto_current_started_at")
                            .remove("auto_current_wait_state")
                            .remove("service_status_message")
                            .commit();
                    // This call is made from the visible Activity immediately after
                    // the VPN permission flow. RahYabVpnService promotes itself to
                    // foreground in onCreate(), so startService is valid here and
                    // ensures Android delivers the explicit ACTION_START command.
                    // startForegroundService previously created the service but the
                    // command was not observed in device diagnostics.
                    diagnostics.edit()
                            .putString("service_start_dispatch", "startService from visible Activity")
                            .commit();
                    if (proton) RahYabVpnService.stageProtonLogin(requestId, protonUser, protonPassword);
                    startService(service);
                    setStatus("درخواست شروع سرویس ارسال شد؛ منتظر ثبت onStartCommand هستیم…");
                } catch (RuntimeException error) {
                    if (proton) RahYabVpnService.clearPendingProtonLogin();
                    discoveryButton.setEnabled(true);
                    disconnectButton.setEnabled(false);
                    setStatus("شروع سرویس OpenVPN ناموفق بود: " + safeMessage(error));
                }
            });
        });
    }

    /** Stable, non-sensitive classification of the actual mobile data provider. */
    private String currentSstpMemoryKey() {
        int transport = ir.emergencyconnect.engine.RecentRelayStore.physicalTransport(this);
        if (transport != 2) return NetworkConnectionPolicy.sstpMemoryKey(transport, "");
        String operator = "";
        try {
            android.telephony.TelephonyManager phone =
                    getSystemService(android.telephony.TelephonyManager.class);
            if (phone != null) {
                phone = phone.createForSubscriptionId(
                        android.telephony.SubscriptionManager.getDefaultDataSubscriptionId());
                operator = phone.getNetworkOperatorName();
            }
        } catch (RuntimeException ignored) {
            // Unknown SIMs must not accidentally share the cached MCI relay.
        }
        return NetworkConnectionPolicy.sstpMemoryKey(transport, operator);
    }

    /**
     * Open SSTP-style manual connection to an exact host picked by the user
     * from VPN Gate. No server discovery, changing hosts or app-level engine
     * fallback for this explicit single-server request.
     */
    private void showVpnGateSstpDialog() {
        if (!canStartManualVpn()) return;
        EditText address = new EditText(this);
        address.setSingleLine(true);
        address.setHint("vpn123456.opengw.net:995");
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        address.setText(getPreferences(MODE_PRIVATE)
                .getString("vpngate_direct_sstp_host", ""));
        address.setSelectAllOnFocus(true);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(8), dp(18), dp(4));
        TextView instructions = label(
                "آدرس SSTP و پورت را از VPN Gate کپی کن. نام کاربری و رمز هر دو vpn هستند. "
                        + "برنامه فقط همین سرور را آزمایش می‌کند و خودکار عوضش نمی‌کند.",
                14, 0xff263c50, false);
        form.addView(instructions);
        form.addView(address, new LinearLayout.LayoutParams(-1, dp(58)));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("اتصال مستقیم با Open SSTP")
                .setView(form)
                .setPositiveButton("اتصال به همین سرور", null)
                .setNegativeButton("انصراف", null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String endpoint = NetworkConnectionPolicy.parseVpnGateSstp(
                    address.getText().toString());
            if (endpoint == null) {
                address.setError("فقط آدرس SSTP از VPN Gate مانند vpn123.opengw.net:995");
                return;
            }
            if (!canStartManualVpn()) return;
            dialog.dismiss();
            // Hostname is public VPN Gate data; never store credentials.
            getPreferences(MODE_PRIVATE).edit()
                    .putString("vpngate_direct_sstp_host", endpoint)
                    .putString("selected_engine", "SSTP").apply();
            recordAttemptNetwork("sstp");
            beginSmartAttempt("در حال اتصال مستقیم SSTP به " + endpoint);
            appendAppDiagnostic("SSTP",
                    "حالت دستی Open SSTP؛ فقط میزبان انتخابی " + endpoint
                            + "؛ بدون تعویض خودکار سرور");
            pendingSstpHosts = new ArrayList<>();
            pendingSstpHosts.add(endpoint);
            pendingSstpMemoryKey = "";
            Intent permission = VpnService.prepare(this);
            if (permission == null) launchSstp();
            else startActivityForResult(permission, REQUEST_SSTP_PERMISSION);
        });
    }

    private void discoverSstp() {
        recordAttemptNetwork("sstp");
        beginSmartAttempt("در حال دریافت فهرست سرورهای VPN Gate برای SSTP…");
        getPreferences(MODE_PRIVATE).edit().putString("selected_engine", "SSTP").apply();
        int attempt = smartAttempt;
        worker.execute(() -> {
            try {
                VpnGateProvider.SstpCandidates feed = VpnGateProvider.fetchSstpCandidates();
                if (feed.endpoints().isEmpty()) throw new java.io.IOException("نام میزبان مناسب پیدا نشد");
                runOnUiThread(() -> {
                    if (attempt != smartAttempt || isDestroyed()) return;
                    appendAppDiagnostic("SSTP", "میزبان‌های اعلام‌شده برای SSTP: "
                            + feed.advertisedCount() + "؛ کل گزینه‌ها: " + feed.endpoints().size());
                    pendingSstpMemoryKey = currentSstpMemoryKey();
                    android.content.SharedPreferences recent =
                            getSharedPreferences("sstp_recent_good", MODE_PRIVATE);
                    // Old versions stored Wi-Fi under key "1". Never reuse their
                    // generic cellular key "2" across different SIM operators.
                    String lookupKey = pendingSstpMemoryKey;
                    if ("wifi".equals(lookupKey) && !recent.contains("saved_at_wifi"))
                        lookupKey = "1";
                    long age = System.currentTimeMillis()
                            - recent.getLong("saved_at_" + lookupKey, 0L);
                    String previouslyVerified = !lookupKey.isEmpty() && age >= 0
                            && age < 6L * 60L * 60L * 1000L
                            ? recent.getString("host_" + lookupKey, "") : "";
                    pendingSstpHosts = NetworkConnectionPolicy.prioritizeSstp(
                            feed.endpoints(), previouslyVerified);
                    if (!previouslyVerified.isEmpty()) appendAppDiagnostic("SSTP",
                            "آخرین میزبان موفق همین نوع شبکه در اولویت قرار گرفت");
                    Intent permission = VpnService.prepare(this);
                    if (permission == null) launchSstp();
                    else startActivityForResult(permission, REQUEST_SSTP_PERMISSION);
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (attempt == smartAttempt && !isDestroyed())
                        completeSmartAttempt("آماده‌سازی فهرست SSTP ناموفق بود: " + safeMessage(error), false);
                });
            }
        });
    }

    private void launchSstp() {
        if (!smartBusy || pendingSstpHosts == null) return;
        Intent intent = new Intent(this, kittoku.osc.service.SstpVpnService.class)
                .setAction("sstp.start").putStringArrayListExtra("hosts", pendingSstpHosts)
                .putExtra("sstp_memory_key", pendingSstpMemoryKey);
        pendingSstpHosts = null;
        pendingSstpMemoryKey = "";
        smartBusy = false;
        publishDiscoveryStatus("در حال آماده‌سازی اتصال SSTP…", "searching");
        try {
            startForegroundService(intent);
        } catch (RuntimeException error) {
            completeSmartAttempt("شروع SSTP ناموفق بود", false);
        }
    }

    private void stopFromScreen() {
        if (quickConnect) {
            getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE).edit()
                    .putString("quick_connection_result", "توقف به درخواست کاربر — " + quickEngine)
                    .apply();
        }
        appendAppDiagnostic("فرمان اتصال", "درخواست قطع از صفحهٔ اصلی");
        disconnectAllEngines();
    }

    private void disconnectAllEngines() {
        pendingProtonUser = pendingProtonPassword = null;
        RahYabVpnService.clearPendingProtonLogin();
        pendingXrayConfig = null;
        if (xrayTrialCount > 0) {
            clearXrayTrials();
            smartBusy = false;
        }
        if (xrayBusy) {
            if (xrayStopping) return;
            xrayStopping = true;
            publishDiscoveryStatus("در حال قطع Xray…", "searching");
            try {
                startService(new Intent(this, XrayVpnService.class).setAction(XrayVpnService.STOP));
            } catch (RuntimeException ignored) {
                xrayStopping = false;
                setStatus("ارسال دستور قطع Xray ناموفق بود");
            }
            return;
        }
        if (wireGuardStopPending) return;
        quickConnect = false;
        wireGuardStopPending = true;
        disconnectButton.setEnabled(false);
        String selectedEngine = getPreferences(MODE_PRIVATE).getString("selected_engine", "");
        final int stopAttempt = ++smartAttempt;
        getPreferences(MODE_PRIVATE).edit().remove("selected_engine").apply();
        pendingOpenVpnProfiles = null;
        pendingSstpHosts = null;
        pendingSstpMemoryKey = "";
        pendingNativeCore = null;
        smartBusy = false;
        publishDiscoveryStatus("در حال قطع اتصال…", "disconnected");
        // A manual stop must invalidate any not-yet-consumed start request.
        getSharedPreferences("rah_yab_pending_start", MODE_PRIVATE).edit()
                .clear().commit();
        setStatus("در حال قطع همه موتورهای VPN…");
        Intent stopNative = new Intent(this, NativeCoreVpnService.class);
        if ("Fluxcore".equals(selectedEngine) || "Aether".equals(selectedEngine)) {
            try { startService(stopNative.setAction(NativeCoreVpnService.STOP)); }
            catch (RuntimeException ignored) { stopService(stopNative); }
        } else {
            stopService(stopNative);
        }
        Intent stopSstp = new Intent(this, kittoku.osc.service.SstpVpnService.class);
        if ("SSTP".equals(selectedEngine)) {
            try { startService(stopSstp.setAction("sstp.stop")); }
            catch (RuntimeException ignored) { stopService(stopSstp); }
        } else {
            stopService(stopSstp);
        }
        if ("sing-box".equals(selectedEngine)) SingBoxVpnService.requestDisconnect(this);
        else SingBoxVpnService.stop(this);
        if ("OpenVPN".equals(selectedEngine)) {
            Intent stop = new Intent(this, RahYabVpnService.class);
            stop.setAction(RahYabVpnService.ACTION_STOP);
            try { startService(stop); } catch (RuntimeException ignored) { }
        }
        wireGuardStopWorker.execute(() -> {
            try {
                stopWireGuardTunnel();
            } catch (Exception error) {
                runOnUiThread(() -> appendAppDiagnostic("توقف WireGuard", error.getClass().getSimpleName()));
            } finally {
                runOnUiThread(() -> {
                    wireGuardStopPending = false;
                    if (stopAttempt == smartAttempt && !isDestroyed()) refreshServiceStatusFromPreferences();
                });
            }
        });
    }

    private String safeMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.trim().isEmpty() ? e.getClass().getSimpleName() : message;
    }

    private boolean hasActiveAndroidVpn() {
        // A VpnService that excludes its own UID sees Wi-Fi/cellular as its
        // default network, even while all other apps use the native tunnel.
        if (NativeCoreVpnService.hasRunningTunnel()) return true;
        android.net.ConnectivityManager manager =
                getSystemService(android.net.ConnectivityManager.class);
        if (manager == null) return false;
        android.net.Network network = manager.getActiveNetwork();
        android.net.NetworkCapabilities capabilities =
                network == null ? null : manager.getNetworkCapabilities(network);
        return capabilities != null
                && capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN);
    }

    private TextView addOrbMetric(android.widget.FrameLayout frame, int gravity, String title, int width) {
        TextView metric = label(title, 12, 0xffe6fbff, true);
        metric.setBackground(gradientCard(0xff21385e, 0xff174e63, 14));
        metric.setVisibility(View.GONE);
        frame.addView(metric, new android.widget.FrameLayout.LayoutParams(dp(width), -2, gravity));
        return metric;
    }

    private String connectionEngine() {
        String nativeEngine = NativeCoreVpnService.runningEngine();
        return nativeEngine.isEmpty() ? getPreferences(MODE_PRIVATE).getString("selected_engine", "")
                : nativeEngine;
    }

    private void sampleLiveTunnelSpeed() {
        if (connectionRing.getVisibility() != View.VISIBLE) {
            previousTunnelBytes = null;
            previousSpeedEngine = null;
            return;
        }
        String engine = connectionEngine();
        activeEngineLabel.setText("موتور اتصال\n" + switch (engine) {
            case "Fluxcore" -> "فلاکس‌کور";
            case "Aether" -> "اِتِر";
            case "" -> "نامشخص";
            default -> engine;
        });
        if (!engine.equals(previousSpeedEngine)) previousTunnelBytes = null;
        previousSpeedEngine = engine;
        long[] current = switch (engine) {
            case "SSTP" -> kittoku.osc.service.SstpVpnService.tunnelBytes();
            case "Fluxcore", "Aether" -> NativeCoreVpnService.tunnelBytes();
            case "sing-box" -> SingBoxVpnService.tunnelBytes(this);
            case "OpenVPN" -> ir.emergencyconnect.engine.OpenVpn3Bridge.tunnelBytes();
            case "WireGuard" -> wireGuardTunnelBytes();
            default -> null;
        };
        if (current != null) {
            receivedBytes = current[0];
            sentBytes = current[1];
            usageAvailable = true;
        }
        tunnelUsage.setText("مصرف اتصال\n" + (current == null ? "در دسترس نیست"
                : android.text.format.Formatter.formatFileSize(this, receivedBytes + sentBytes)));
        long now = android.os.SystemClock.elapsedRealtime();
        long elapsed = now - previousTunnelSampleAt;
        if (current == null) {
            liveTunnelSpeed.setText("سرعت لحظه‌ای\nدر دسترس نیست");
        } else if (previousTunnelBytes != null && elapsed > 0
                && current[0] >= previousTunnelBytes[0] && current[1] >= previousTunnelBytes[1]) {
            long download = Math.round((current[0] - previousTunnelBytes[0]) * 8.0 / elapsed);
            long upload = Math.round((current[1] - previousTunnelBytes[1]) * 8.0 / elapsed);
            liveTunnelSpeed.setText("سرعت لحظه‌ای (kbps)\n↓ " + download + "    ↑ " + upload);
        } else {
            liveTunnelSpeed.setText("سرعت لحظه‌ای\nدر حال اندازه‌گیری");
        }
        previousTunnelBytes = current;
        previousTunnelSampleAt = now;
    }

    private String wireGuardHandshakeStatus() {
        try {
            var stats = wireGuardBackend.getStatistics(wireGuardTunnel);
            for (var key : stats.peers()) {
                var peer = stats.peer(key);
                if (peer != null && peer.latestHandshakeEpochMillis() > 0) {
                    return "پاسخ سرور ثبت شد";
                }
            }
            return "پاسخ سرور ثبت نشد";
        } catch (Exception error) {
            return "آمار پاسخ سرور در دسترس نیست";
        }
    }

    private long[] wireGuardTunnelBytes() {
        try {
            com.wireguard.android.backend.Statistics statistics =
                    wireGuardBackend.getStatistics(wireGuardTunnel);
            return new long[] { statistics.totalRx(), statistics.totalTx() };
        } catch (Exception ignored) {
            return null;
        }
    }

    private void refreshServiceStatusFromPreferences() {
        if (status == null) return;
        android.content.SharedPreferences diagnostics = statusPreferences != null
                ? statusPreferences
                : getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE);
        long updatedAt = diagnostics.getLong("service_status_updated_at", 0L);
        String savedStatus = diagnostics.getString("service_status_message", null);
        String lamp = diagnostics.getString("connection_lamp_state", "disconnected");
        long statusAge = updatedAt > 0L
                ? System.currentTimeMillis() - updatedAt : Long.MAX_VALUE;

        // Do not resurrect an abandoned search after the service heartbeat expires.
        boolean vpnPresent = hasActiveAndroidVpn();
        boolean connected = "connected".equals(lamp) && vpnPresent;
        boolean limited = "limited".equals(lamp) && vpnPresent;
        if (("connected".equals(lamp) && !connected)
                || ("limited".equals(lamp) && !limited)) lamp = "disconnected";
        boolean nativeBusy = NativeCoreVpnService.isSessionRunning();
        boolean searching = smartBusy || ("searching".equals(lamp)
                && (nativeBusy || quickConnect || (statusAge >= 0L && statusAge <= 90_000L)));
        if ("searching".equals(lamp) && !searching) {
            diagnostics.edit().putString("connection_lamp_state", "disconnected")
                    .putString("service_status_message",
                            "جست‌وجوی قبلی منقضی شد؛ برای شروع دوباره دایرهٔ اتصال را بزنید.")
                    .putLong("service_status_updated_at", System.currentTimeMillis())
                    .apply();
            lamp = "disconnected";
        }

        String visibleStatus = (connected || limited || searching || "failed".equals(lamp))
                && savedStatus != null && !savedStatus.trim().isEmpty()
                ? savedStatus
                : "اتصال برقرار نیست؛ یکی از دکمه‌های اتصال را بزنید.";
        boolean stopping = (wireGuardStopPending && !quickWaitingForStop) || xrayStopping;
        String displayLamp = stopping ? "stopping" : searching ? "searching"
                : "failed".equals(lamp) && vpnPresent ? "unverified" : lamp;
        if (!visibleStatus.equals(lastRenderedServiceStatus) || !displayLamp.equals(lastDisplayLamp)) {
            lastRenderedServiceStatus = visibleStatus;
            lastDisplayLamp = displayLamp;
            // The producer already recorded this status; rendering must not log it again.
            status.setText(visibleStatus);
            status.setVisibility("disconnected".equals(displayLamp)
                    || ("connected".equals(displayLamp) && !visibleStatus.contains("افت"))
                    ? View.GONE : View.VISIBLE);
        }
        renderConnectionOrb(displayLamp);
        boolean active = connected || limited || searching || vpnPresent || quickConnect
                || xrayBusy || nativeBusy || stopping;
        connectionOrb.setEnabled(!stopping && !wireGuardStopPending);
        connectionOrb.setContentDescription(connectionOrb.getText() + (active && !stopping ? "، لمس برای قطع" : ""));
        if (connectButton != null) connectButton.setEnabled(!active && !wireGuardStopPending);
        if (sstpButton != null) sstpButton.setEnabled(!active && !wireGuardStopPending);
        if (smartSingBoxButton != null) smartSingBoxButton.setEnabled(!active && !wireGuardStopPending);
        if (smartWireGuardButton != null) smartWireGuardButton.setEnabled(!active && !wireGuardStopPending);
        if (disconnectButton != null) disconnectButton.setEnabled(active && !wireGuardStopPending && !xrayStopping);
        if (discoveryButton != null) discoveryButton.setEnabled(!active && !wireGuardStopPending);
        if (nextEngineButton != null) {
            nextEngineButton.setVisibility(quickConnect && !quickWaitingForStop && connected
                    ? View.VISIBLE : View.GONE);
        }
        if (disconnectButton != null) {
            disconnectButton.setVisibility(active ? View.VISIBLE : View.GONE);
            disconnectButton.setText(searching ? "لغو اتصال" : "قطع اتصال");
        }
    }

    private void renderConnectionOrb(String lamp) {
        if (connectionOrb == null) return;
        boolean connected = "connected".equals(lamp);
        boolean limited = "limited".equals(lamp);
        int metricsVisibility = connected || limited || "unverified".equals(lamp) ? View.VISIBLE : View.GONE;
        if (connectionRing.getVisibility() != metricsVisibility) {
            connectionRing.setVisibility(metricsVisibility);
            activeEngineLabel.setVisibility(metricsVisibility);
            tunnelUsage.setVisibility(metricsVisibility);
            liveTunnelSpeed.setVisibility(metricsVisibility);
            if (metricsVisibility == View.VISIBLE) sampleLiveTunnelSpeed();
        }
        connectionSpinner.setVisibility("searching".equals(lamp) ? View.VISIBLE : View.GONE);
        String message;
        int start;
        int end;
        switch (lamp) {
            case "connected" -> {
                message = NativeCoreVpnService.runningEngine().isEmpty() ? "متصل" : "تونل فعال";
                start = 0xff087e6b;
                end = 0xff137e94;
            }
            case "limited", "searching", "stopping", "unverified" -> {
                message = switch (lamp) {
                    case "limited" -> "اینترنت محدود";
                    case "stopping" -> "در حال قطع";
                    case "unverified" -> "اینترنت تأیید نشد";
                    default -> "در حال اتصال";
                };
                start = 0xffa25e12;
                end = 0xff975335;
            }
            case "failed" -> {
                message = "تلاش دوباره";
                start = 0xffa64464;
                end = 0xff823e68;
            }
            default -> {
                message = "⏻\nاتصال خودکار";
                start = 0xff4562c9;
                end = 0xff2587ad;
            }
        }
        if (!message.contentEquals(connectionOrb.getText())) {
            connectionOrb.setText(message);
            connectionOrb.setBackground(gradientCard(start, end, 100));
        }
    }

    @Override protected void onResume() {
        super.onResume();
        statusPreferences = getSharedPreferences("rah_yab_diagnostics", MODE_PRIVATE);
        if (statusPreferenceListener == null) {
            statusPreferenceListener = (sharedPreferences, key) -> {
                if ("service_status_message".equals(key)
                        || "service_status_updated_at".equals(key)
                        || "connection_lamp_state".equals(key)) {
                    refreshServiceStatusFromPreferences();
                }
            };
        }
        // Service and Activity share this process. SharedPreferences notifies this
        // listener when the foreground VPN service publishes a new status, so the
        // screen refreshes immediately without leaving/reopening the app.
        statusPreferences.registerOnSharedPreferenceChangeListener(statusPreferenceListener);
        refreshServiceStatusFromPreferences();
        // Keep the visible status card and action buttons synchronized with the
        // foreground service even if SharedPreferences notifications are missed.
        statusRefreshHandler.removeCallbacks(statusRefreshRunnable);
        statusRefreshHandler.postDelayed(statusRefreshRunnable, 1000L);
    }

    @Override protected void onPause() {
        previousTunnelBytes = null;
        statusRefreshHandler.removeCallbacks(statusRefreshRunnable);
        if (statusPreferences != null && statusPreferenceListener != null) {
            statusPreferences.unregisterOnSharedPreferenceChangeListener(statusPreferenceListener);
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (xrayReceiverRegistered) unregisterReceiver(xrayReceiver);
        ++smartAttempt;
        if (isFinishing()) {
            openDiagnosticSessionStartedAt = 0L;
            resetDiagnosticHistory();
        }
        statusRefreshHandler.removeCallbacks(statusRefreshRunnable);
        statusRefreshHandler.removeCallbacks(quickRefreshRunnable);
        if (statusPreferences != null && statusPreferenceListener != null) {
            statusPreferences.unregisterOnSharedPreferenceChangeListener(statusPreferenceListener);
        }
        worker.shutdown();
        wireGuardStopWorker.shutdown();
        super.onDestroy();
    }
}
