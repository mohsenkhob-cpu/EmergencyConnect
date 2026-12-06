package com.rahyab.next;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.VpnService;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;

import java.io.IOException;
import java.net.InetAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import libXray.LibXray;

public final class XrayVpnService extends VpnService {
    static final String EVENT = "com.mohsen.filter.separate.XRAY_EVENT";
    static final String STOP = "com.mohsen.filter.separate.XRAY_STOP";
    static final String STATUS = "com.mohsen.filter.separate.XRAY_STATUS";
    private static final long HEALTH_INTERVAL_MS = 40_000L;
    private static final long HEALTH_RECHECK_MS = 12_000L;
    private static final long QUALITY_INTERVAL_MS = 90_000L;
    private static final long RECOVERY_PAUSE_MS = 90_000L;
    private static final int MAX_RECOVERY_ROUNDS = 2;
    private static final int RECOVERY_CANDIDATES = 3;
    private String lastState = "starting";
    private String activeConfig;
    private Network underlyingNetwork;
    private int failedChecks;
    private int recoveryRounds;
    private int qualityRounds;
    private long firstSlowSpeed = -1;
    private long nextQualityCheckAt;
    private final java.util.Set<String> failedRelays = new java.util.HashSet<>();
    private final java.util.Set<String> slowRelays = new java.util.HashSet<>();
    private final Runnable healthCheck = this::checkMediaHealth;
    private Notification.Builder connectionNotification;
    private long downloadKbps = -1;
    private static final String CHANNEL = "xray_vpn";
    private final ExecutorService coreExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService verifier = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    // Xray appends process-global socket callbacks. Keep a single callback
    // and let it refer to the current service instance after each restart.
    private static volatile XrayVpnService socketOwner;
    private static boolean dialerRegistered;
    private ParcelFileDescriptor tun;
    private boolean starting;
    private volatile boolean stopping;
    private volatile boolean protectionFailed;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            shutdown("stopped");
            return START_NOT_STICKY;
        }
        if (STATUS.equals(intent.getAction())) {
            if (starting || stopping) event(lastState);
            else shutdown("stopped");
            return START_NOT_STICKY;
        }
        if (starting || stopping) return START_NOT_STICKY;
        String config = intent.getStringExtra("config");
        if (config == null || config.length() > 16_384) {
            shutdown("invalid");
            return START_NOT_STICKY;
        }
        starting = true;
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Xray", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 7401,
                new Intent(this, XrayVpnService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        try {
            connectionNotification = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_lock_lock)
                    .setContentTitle("فیلتر محسن • Xray آزمایشی")
                    .setContentText("اتصال آزمایشی")
                    .setOngoing(true).addAction(new Notification.Action.Builder(
                            null, "قطع", stop).build());
            startForeground(7401, connectionNotification.build());
            openTunnel(config, intent.getBooleanExtra("measure_quality", false));
        } catch (Exception error) {
            shutdown("tun_failed");
        }
        return START_NOT_STICKY;
    }

    private void openTunnel(String config, boolean measureQuality) throws IOException {
        if (prepare(this) != null) throw new IOException();
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        Network underlying = manager.getActiveNetwork();
        if (underlying == null || manager.getNetworkCapabilities(underlying) == null ||
                manager.getNetworkCapabilities(underlying).hasTransport(
                        android.net.NetworkCapabilities.TRANSPORT_VPN)) throw new IOException();
        underlyingNetwork = underlying;
        activeConfig = config;
        LinkProperties link = manager.getLinkProperties(underlying);
        if (link == null || link.getDnsServers().isEmpty()) throw new IOException();
        InetAddress resolver = link.getDnsServers().get(0);
        String dns = resolver.getHostAddress();
        final String endpoint = dns.contains(":") ? "[" + dns + "]:53" : dns + ":53";

        tun = new Builder().setSession("فیلتر محسن • Xray").setMtu(1400)
                .addAddress("172.28.91.1", 30).addRoute("0.0.0.0", 0)
                .addAddress("fd00:6d6f:6873::1", 126).addRoute("::", 0)
                .addDnsServer("1.1.1.1").setUnderlyingNetworks(new Network[]{underlying})
                .establish();
        if (tun == null) throw new IOException();
        int fd = tun.getFd();
        coreExecutor.execute(() -> {
            if (stopping) return;
            String stage = "core_binding_failed";
            try {
                registerSocketProtection();
                stage = "core_dns_failed";
                LibXray.setDNS(this::protectTransport, endpoint);
                stage = "core_failed";
                LibXray.startAndroidTun(config, fd);
                main.post(() -> {
                    if (stopping || protectionFailed) return;
                    event("engine_started");

                    verifier.execute(() -> {
                        boolean tunnelVerified = TunnelVerifier.verifyXray(this);
                        if (!tunnelVerified) broadcastState("probe_" + TunnelVerifier.lastXrayProbeStage());
                        String youtubeResult = tunnelVerified && !stopping
                                ? TunnelVerifier.probeYouTube(this) : "youtube_not_checked";
                        // Do not mark 204-only HTTPS probes as a verified web session.
                        boolean mediaVerified = tunnelVerified && "youtube_page_verified".equals(youtubeResult);
                        long speed = measureQuality && mediaVerified && !stopping
                                ? TunnelVerifier.sampleDownloadKbps(this) : -1L;
                        main.post(() -> {
                            if (stopping || protectionFailed) return;
                            broadcastState(youtubeResult);
                            if (!tunnelVerified) {
                                shutdown("https_failed");
                                return;
                            }
                            downloadKbps = speed;
                            nextQualityCheckAt = android.os.SystemClock.elapsedRealtime() + QUALITY_INTERVAL_MS;
                            if (mediaVerified) {
                                event("verified");
                                scheduleHealthCheck(HEALTH_INTERVAL_MS);
                            } else {
                                // Preserve partial HTTPS access for real Chrome testing.
                                event("limited");
                                scheduleHealthCheck(HEALTH_RECHECK_MS);
                            }
                        });
                    });
                });
            } catch (LinkageError error) {
                main.post(() -> shutdown("core_binding_failed"));
            } catch (Exception error) {
                String failure = "core_failed".equals(stage) ? classifyCoreFailure(error) : stage;
                main.post(() -> shutdown(failure));
            }
        });
    }

    private void scheduleHealthCheck(long delay) {
        main.removeCallbacks(healthCheck);
        if (!stopping) main.postDelayed(healthCheck, delay);
    }

    private void checkMediaHealth() {
        if (stopping) return;
        boolean measureSpeed = qualityRounds < MAX_RECOVERY_ROUNDS
                && android.os.SystemClock.elapsedRealtime() >= nextQualityCheckAt;
        verifier.execute(() -> {
            int media = TunnelVerifier.probeXrayMedia(this);
            long speed = measureSpeed && media != 0 && !stopping
                    ? TunnelVerifier.sampleDownloadKbps(this) : -1;
            main.post(() -> {
                if (stopping) return;
                if ((media & 1) != 0) {
                    failedChecks = 0;
                    if (speed > 0) downloadKbps = speed;
                    if ("limited".equals(lastState) || "health_retry".equals(lastState)
                            || "health_degraded".equals(lastState)) {
                        publishConnectionState("verified", "دسترسی دوباره برقرار شد");
                    }
                    if (measureSpeed && assessSpeed(speed, media)) return;
                    scheduleHealthCheck(HEALTH_INTERVAL_MS);
                } else if ("limited".equals(lastState)) {
                    // A limited tunnel is intentionally retained so the user can
                    // test real websites; do not destabilize it with core restarts.
                    failedChecks++;
                    scheduleHealthCheck(HEALTH_INTERVAL_MS);
                } else if (++failedChecks == 1) {
                    firstSlowSpeed = -1;
                    publishConnectionState("health_retry", "بارگذاری صفحهٔ یوتیوب ناموفق بود؛ بررسی دوباره");
                    scheduleHealthCheck(HEALTH_RECHECK_MS);
                } else if (recoveryRounds < MAX_RECOVERY_ROUNDS) {
                    recoverRelay(-1, 1);
                } else {
                    markDegraded();
                }
            });
        });
    }

    private boolean assessSpeed(long speed, int media) {
        if (speed > 0) downloadKbps = speed;
        broadcastState(speed > 0 ? "quality_sample" : "quality_sample_unavailable");
        if (isSlow(speed)) {
            // Switching the single native Xray core interrupts all active user traffic.
            // Preserve a working tunnel on slow speed; recover only after failed page probes.
            firstSlowSpeed = speed;
            nextQualityCheckAt = android.os.SystemClock.elapsedRealtime() + QUALITY_INTERVAL_MS;
            if (!"quality_low".equals(lastState)) {
                publishConnectionState("quality_low", "سرعت پایین است؛ اتصال فعال حفظ شد");
            }
            scheduleHealthCheck(HEALTH_INTERVAL_MS);
            return true;
        }
        firstSlowSpeed = -1;
        nextQualityCheckAt = android.os.SystemClock.elapsedRealtime() + QUALITY_INTERVAL_MS;
        if (speed > 0 && "quality_low".equals(lastState))
            publishConnectionState("verified", "سرعت اتصال Xray بهتر شد");
        return false;
    }

    private static boolean isSlow(long speed) {
        return speed > 0 && speed < TunnelVerifier.DOWNLOAD_TARGET_KBPS;
    }

    static boolean improvesSpeed(long baseline, long candidate) {
        return baseline > 0 && candidate >= baseline + Math.max(150L, (baseline + 3L) / 4L);
    }

    static boolean preservesMediaAccess(int required, int observed) {
        return (observed & required) == required;
    }

    private void recoverRelay(long baseline, int requiredMedia) {
        boolean qualitySearch = baseline > 0;
        if (qualitySearch) {
            qualityRounds++;
            publishConnectionState("quality_search", "سرعت پایین است؛ در حال آزمون سرور سریع‌تر Xray");
        } else {
            recoveryRounds++;
            publishConnectionState("recovering", "دسترسی قطع شده؛ در حال آزمون سرور جایگزین Xray");
        }
        String previous = activeConfig;
        int fd = tun.getFd();
        verifier.execute(() -> {
            boolean switched = false;
            try {
                java.util.Set<String> attempted = qualitySearch ? slowRelays : failedRelays;
                attempted.add(XrayProfile.relayKey(previous));
                java.util.Set<String> excluded = new java.util.HashSet<>(failedRelays);
                excluded.addAll(attempted);
                PublicProxyProvider.XraySources feed = PublicProxyProvider.fetchXray(
                        url -> underlyingNetwork.openConnection(url, java.net.Proxy.NO_PROXY),
                        () -> stopping, excluded, RECOVERY_CANDIDATES);
                reportRecovery("گزینه‌های جایگزین دریافت‌شده: " + feed.candidates().size());
                int attempt = 0;
                for (String candidate : feed.candidates()) {
                    if (stopping) return;
                    String label = "گزینه " + (++attempt) + " — ";
                    String relayKey = XrayProfile.relayKey(candidate);
                    attempted.add(relayKey);
                    switched = true;
                    if (!restartCore(candidate, fd)) {
                        reportRecovery(label + "راه‌اندازی موتور ناموفق");
                        continue;
                    }
                    if (stopping) return;
                    if (!TunnelVerifier.verifyXray(this)) {
                        reportRecovery(label + "آزمون HTTPS ناموفق");
                        continue;
                    }
                    long candidateSpeed = qualitySearch && !stopping
                            ? TunnelVerifier.sampleDownloadKbps(this) : -1;
                    if (qualitySearch && !improvesSpeed(baseline, candidateSpeed)) {
                        reportRecovery(label + (candidateSpeed > 0
                                ? "بهبود سرعت کافی نبود (" + candidateSpeed + " کیلوبیت‌برثانیه)"
                                : "نمونهٔ سرعت در دسترس نبود"));
                        continue;
                    }
                    if (stopping) return;
                    if (!preservesMediaAccess(requiredMedia, TunnelVerifier.probeXrayMedia(this))) {
                        reportRecovery(label + "دسترسی لازم به سرویس‌های ویدیو تأیید نشد");
                        continue;
                    }
                    attempted.remove(relayKey);
                    main.post(() -> {
                        if (stopping) return;
                        activeConfig = candidate;
                        failedChecks = 0;
                        downloadKbps = candidateSpeed;
                        nextQualityCheckAt = android.os.SystemClock.elapsedRealtime() + QUALITY_INTERVAL_MS;
                        publishConnectionState("recovered", "سرور جایگزین Xray وصل شد");
                        scheduleHealthCheck(HEALTH_INTERVAL_MS);
                    });
                    return;
                }
            } catch (Exception ignored) {
                reportRecovery("دریافت یا پردازش گزینه‌های جایگزین ناموفق بود");
            }
            if (stopping) return;
            boolean restored = !switched || restartCore(previous, fd);
            boolean previousVerified = restored && !stopping
                    && ((!switched && qualitySearch) || TunnelVerifier.verifyXray(this));
            if (switched) reportRecovery(previousVerified
                    ? "بازگشت به سرور قبلی؛ HTTPS تأیید شد"
                    : "بازگشت به سرور قبلی؛ HTTPS تأیید نشد");
            main.post(() -> {
                if (stopping) return;
                if (!restored) {
                    shutdown("recovery_failed");
                } else if (!qualitySearch || !previousVerified) {
                    markDegraded();
                } else {
                    downloadKbps = baseline;
                    nextQualityCheckAt = android.os.SystemClock.elapsedRealtime() + RECOVERY_PAUSE_MS;
                    publishConnectionState("quality_low", "سرعت پایین است؛ سرور سریع‌تری پیدا نشد");
                    scheduleHealthCheck(HEALTH_INTERVAL_MS);
                }
            });
        });
    }

    private void reportRecovery(String message) {
        if (!stopping) sendBroadcast(new Intent(EVENT).setPackage(getPackageName())
                .putExtra("state", "recovery_detail").putExtra("detail", message));
    }

    private boolean restartCore(String config, int fd) {
        try {
            return coreExecutor.submit(() -> {
                if (stopping) return false;
                LibXray.stopAndroidTun();
                if (stopping) return false;
                // Native Xray duplicates the Android descriptor, so the VPN stays established.
                LibXray.startAndroidTun(config, fd);
                return true;
            }).get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.RejectedExecutionException error) {
            return false;
        }
    }

    private void markDegraded() {
        failedChecks = 0;
        publishConnectionState("health_degraded", "دسترسی تأیید نشد؛ سرور جایگزین مناسب پیدا نشد");
        scheduleHealthCheck(RECOVERY_PAUSE_MS);
    }

    private void publishConnectionState(String state, String message) {
        event(state);
        getSystemService(NotificationManager.class).notify(7401,
                connectionNotification.setContentText(message).build());
    }

    private static String classifyCoreFailure(Exception error) {
        // Native errors may contain user settings. Only publish fixed categories.
        String message = error.getMessage();
        if (message == null) return "core_failed";
        if (message.contains("fail to get system interface information"))
            return "core_interface_query_failed";
        if (message.contains("bad file descriptor"))
            return "core_tun_fd_failed";
        if (message.contains("operation not permitted") || message.contains("permission denied"))
            return "core_permission_failed";
        if (message.contains("failed to build") || message.contains("failed to parse") ||
                message.contains("failed to load config"))
            return "core_config_failed";
        return "core_failed";
    }

    private void registerSocketProtection() {
        synchronized (XrayVpnService.class) {
            socketOwner = this;
            if (dialerRegistered) return;
            LibXray.registerDialerController(fd -> {
                XrayVpnService owner = socketOwner;
                return owner != null && owner.protectTransport(fd);
            });
            dialerRegistered = true;
        }
    }

    private boolean protectTransport(long fd) {
        boolean protectedSocket = !stopping && fd >= 0 && fd <= Integer.MAX_VALUE && protect((int) fd);
        if (!protectedSocket && !stopping) {
            protectionFailed = true;
            main.post(() -> shutdown("protect_failed"));
        }
        return protectedSocket;
    }

    private void shutdown(String reason) {
        if (stopping) return;
        stopping = true;
        main.removeCallbacks(healthCheck);
        verifier.shutdownNow();
        coreExecutor.execute(() -> {
            try {
                try { LibXray.stopAndroidTun(); }
                finally { LibXray.resetDNS(); }
            } catch (Exception | LinkageError ignored) {
                // Release the Android interface even if the native core failed.
            } finally {
                synchronized (XrayVpnService.class) {
                    if (socketOwner == this) socketOwner = null;
                }
                try {
                    if (tun != null) tun.close();
                } catch (IOException ignored) {
                    // Already closed by Android.
                }
                main.post(() -> {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    event(reason);
                    stopSelf();
                });
            }
        });
        coreExecutor.shutdown();
    }

    private void event(String state) {
        lastState = state;
        broadcastState(state);
    }

    private void broadcastState(String state) {
        sendBroadcast(new Intent(EVENT).setPackage(getPackageName()).putExtra("state", state)
                .putExtra("download_kbps", downloadKbps));
    }

    @Override public void onRevoke() {
        main.post(() -> shutdown("stopped"));
    }

    @Override public void onDestroy() {
        shutdown("stopped");
        super.onDestroy();
    }
}
