package io.openflux.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import io.openflux.bridge.mobile.Mobile;

import org.json.JSONObject;

public final class OpenFluxTunnelService extends VpnService {
    public static final String ACTION_START = "io.openflux.app.START";
    public static final String ACTION_STOP = "io.openflux.app.STOP";
    public static final String EXTRA_DOCUMENT_URL = "document_url";
    public static final String EXTRA_ENCRYPTION_SECRET = "encryption_secret";
    public static final String EXTRA_TRANSPORT_TYPE = "transport_type";
    public static final String EXTRA_DNS_SERVER = "dns_server";
    public static final String EXTRA_MTU = "mtu";
    public static final String EXTRA_CODEC = "codec";
    public static final String EXTRA_MAX_TOKEN = "max_token";
    public static final String EXTRA_MAX_UID = "max_uid";
    public static final String EXTRA_SESSION_TRANSPORTS = "session_transports";
    public static final String EXTRA_STREAM = "stream";
    public static final String EXTRA_TRANSPORT_PARAMS = "transport_params";
    public static final String EXTRA_PROFILE_ID = "profile_id";

    private static final String CHANNEL_ID = "openflux_tunnel";
    private static final int NOTIFICATION_ID = 7;
    private static volatile boolean running;
    private static volatile String status = Status.STOPPED;
    private static volatile String lastError = "";
    // Lives on the service, not the Activity: MainActivity can be destroyed
    // and recreated (low memory, long time away) while this foreground
    // service keeps running, and the uptime shown on Home must survive that.
    private static volatile long connectedAtMillis;
    // The profile actually running now (primary or its backup), not the
    // selected profile: a picked-but-not-started profile must not confuse
    // failover or the server's configuration offers.
    private static volatile long activeProfileId;
    private static volatile boolean backupActive;

    private final ExecutorService workers = Executors.newFixedThreadPool(3);
    private final Object outputLock = new Object();
    private final AtomicInteger generation = new AtomicInteger();
    // The intent the tunnel was last started with: a configuration the
    // server offers restarts it with this one's DNS and MTU.
    private volatile Intent lastStart;
    private final AtomicBoolean applyingOffer = new AtomicBoolean();
    // The extra channels (ExtraChannels): one round of starts at a time,
    // each tried again EXTRA_RETRY_MS after a failure.
    private final AtomicBoolean startingExtras = new AtomicBoolean();
    private final java.util.Map<Long, Long> extraTriedAt = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long EXTRA_RETRY_MS = 15_000;

    // The internet check through the tunnel (checkTunnel): when nothing came
    // in for PROBE_EVERY_MS (first PROBE_IDLE_SHORT_MS of silence) or
    // PROBE_EVERY_LONG_MS after that, two addresses are fetched through the
    // tunnel, one in Russia and one abroad; PROBE_FAILURES checks in a row
    // with neither answering bring the tunnel up again.
    private static final long PROBE_EVERY_MS = 3 * 60_000;
    private static final long PROBE_EVERY_LONG_MS = 15 * 60_000;
    private static final long PROBE_IDLE_SHORT_MS = 10 * 60_000;
    private static final long PROBE_RETRY_MS = 30_000;
    private static final int PROBE_FAILURES = 3;
    private static final String[] PROBE_URLS = {
            "http://ya.ru/", "http://connectivitycheck.gstatic.com/generate_204"};
    private final AtomicBoolean probing = new AtomicBoolean();
    private volatile long lastProbeAt;
    private volatile long lastTrafficAt;
    private volatile long lastProbeSent;
    private volatile long lastProbeReceived;
    private volatile int probeFailures;
    private final AtomicBoolean awaitingCaptcha = new AtomicBoolean();
    // Session mode (Mobile.startSession): the profile's transport list as
    // JSON, or empty for the classic single-transport mode.
    private volatile String sessionTransports = "";
    // The DNS server the core passes the device's questions to while it routes.
    private volatile String routingDnsUpstream = "";
    // Stream mode (Mobile.startStreamPacket, the PHP exit): its transport
    // type, or empty for the other modes.
    private volatile String streamType = "";
    // Carrier params of a classic profile as a JSON object (park_last for
    // Telemost); session profiles carry them in their transport specs.
    private volatile String transportParams = "";
    private volatile boolean active;
    private volatile ParcelFileDescriptor tunnel;
    private FileInputStream tunnelInput;
    private FileOutputStream tunnelOutput;

    private final AtomicLong bytesSent = new AtomicLong();
    private final AtomicLong bytesReceived = new AtomicLong();
    private final Handler notificationHandler = new Handler(Looper.getMainLooper());
    // 0 means "currently connected" - set the first time healthChecker
    // observes a drop, used to measure how long we've been down for the
    // Kill Switch off opt-out watchdog below.
    private volatile long disconnectedSinceMs;
    // 0 means "a Session is live now"; see SESSION_RESTART_MS.
    private long sessionDownSinceMs;
    private long sessionRestartPauseMs = SESSION_RESTART_MS;
    // When this live stretch of a Session began (SESSION_HEALTHY_MS).
    private long sessionUpSinceMs;
    // restartWith starts the service from inside: the growing pause must
    // survive it.
    private boolean restartingInternally;
    // Automatic switch to the profile's backup (FailoverController).
    private FailoverController failover;
    private static final long KILL_SWITCH_GRACE_MS = 30_000;
    // No Session for this long (while the tunnel is up) and the tunnel is
    // brought up again; each fruitless attempt adds SESSION_RESTART_MS to
    // the pause, up to SESSION_RESTART_MAX_MS (see healthChecker).
    private static final long SESSION_RESTART_MS = 45_000;
    private static final long SESSION_RESTART_MAX_MS = 5 * 60_000;
    // A Session up this long is a healthy tunnel: the pause goes back to
    // SESSION_RESTART_MS.
    private static final long SESSION_HEALTHY_MS = FailoverController.HEALTHY_MS;
    // Pauses between attempts to bring the tunnel up (startTunnel).
    private static final long CONNECT_RETRY_MIN_MS = 2_000;
    private static final long CONNECT_RETRY_MAX_MS = 60_000;
    private long lastSampledSent;
    private long lastSampledReceived;
    private long lastSampledAt;
    // Read by MainActivity's Home screen (getSentPerSec/getReceivedPerSec)
    // to show live speed there too, not just in the notification.
    private static volatile long sentPerSec;
    private static volatile long receivedPerSec;
    private final Runnable speedUpdater = new Runnable() {
        @Override public void run() {
            // The core's lines get their time now, with the screen closed too.
            LogBuffer.drain();
            long now = SystemClock.elapsedRealtime();
            long elapsedMs = Math.max(1, now - lastSampledAt);
            long sent = bytesSent.get();
            long received = bytesReceived.get();
            sentPerSec = (sent - lastSampledSent) * 1000 / elapsedMs;
            receivedPerSec = (received - lastSampledReceived) * 1000 / elapsedMs;
            lastSampledSent = sent;
            lastSampledReceived = received;
            lastSampledAt = now;
            String speeds = "↑ " + formatSpeed(OpenFluxTunnelService.this, sentPerSec) + "   ↓ " + formatSpeed(OpenFluxTunnelService.this, receivedPerSec);
            // The carrier traffic goes through right now; follows failover.
            String carrier = Profile.carriersLabel(OpenFluxTunnelService.this, Mobile.currentTransports(), streamType);
            String text = carrier.isEmpty() ? speeds : speeds + " · " + carrier;
            if (backupActive) text += " · " + getString(R.string.failover_backup_badge);
            updateNotification(text);
        }
    };

    // healthChecker keeps Status.CONNECTED honest: without it, status is set
    // once on initial connect and never revisited, so if the underlying
    // Yandex Docs transport drops and silently retries (it keeps retrying
    // on its own - see transport.DefaultConfig's MaxReconnectAttempts) the
    // UI would keep showing a green "connected" while every packet is
    // actually being dropped (Mobile.send fails silently, so nothing leaks
    // unencrypted - the TUN just stops passing data). This surfaces that
    // state honestly instead of just failing silently.
    //
    // It also implements the Kill Switch opt-out: with it on (default) the
    // above drop-not-leak behavior is simply left alone. With it off, a
    // watchdog here tears the tunnel down after KILL_SWITCH_GRACE_MS of
    // continuous disconnection, restoring normal device routing instead of
    // blocking network access indefinitely.
    private final Runnable healthChecker = new Runnable() {
        @Override public void run() {
            if (running && !standby && checkPending() && awaitingCaptcha.compareAndSet(false, true)) {
                // Captcha hit on a mid-session reconnect, not during the initial connect.
                int session = generation.get();
                new Thread(() -> {
                    try { awaitCaptcha(session); }
                    finally { awaitingCaptcha.set(false); }
                }).start();
            }
            boolean failoverSwitched = false;
            if (running && !standby) {
                boolean connected = Mobile.isConnected();
                long now = SystemClock.elapsedRealtime();
                boolean suppressed = awaitingCaptcha.get() || checkPending();
                failoverSwitched = failover != null && failover.tick(now, connected, suppressed);
                if (!failoverSwitched) {
                    if (!connected) {
                        sessionUpSinceMs = 0L;
                        if (disconnectedSinceMs == 0L) disconnectedSinceMs = now;
                        boolean killSwitch = getSharedPreferences(MainActivity.SETTINGS_PREFS_NAME, MODE_PRIVATE)
                                .getBoolean("kill_switch", true);
                        boolean failoverHolds = failover != null && failover.holdsKillSwitch();
                        if (!killSwitch && !failoverHolds && now - disconnectedSinceMs >= KILL_SWITCH_GRACE_MS) {
                            lastError = getString(R.string.tunnel_reconnect_failed);
                            stopTunnel();
                            return;
                        }
                        if (Status.CONNECTED.equals(status)) {
                            status = Status.CONNECTING;
                        }
                        lastError = killSwitch
                                ? getString(R.string.tunnel_killswitch_reconnecting)
                                : getString(R.string.transport_reconnecting);
                        // A Session that died does not always come back on its
                        // own: its hellos go into carriers whose far side is not
                        // there any more (a node restarted, the documents moved),
                        // and with the kill switch on that is a tunnel that
                        // blocks everything and never recovers. Bring the tunnel
                        // up again after sessionRestartPauseMs, and wait longer
                        // each time it does not help. A check the person is
                        // solving needs the session it arrived on: restarting now
                        // would throw it away, and the count starts afresh after it.
                        // The board is the out-of-band path: read it while the
                        // tunnel cannot carry anything (once a minute).
                        if (active) checkBoard();
                        if (active && (awaitingCaptcha.get() || checkPending())) {
                            sessionDownSinceMs = 0L;
                        } else if (active && connectedAtMillis != 0L && tunnel != null) {
                            // Only an established tunnel is restarted here: during
                            // the initial CONNECTING (and a start after an internal
                            // restart) startTunnel keeps its own retry loop, and
                            // restarting it would cut a working attempt short.
                            if (sessionDownSinceMs == 0L) {
                                sessionDownSinceMs = now;
                            } else if (now - sessionDownSinceMs >= sessionRestartPauseMs && lastStart != null) {
                                final long down = (now - sessionDownSinceMs) / 1000;
                                sessionDownSinceMs = now;
                                sessionRestartPauseMs = Math.min(sessionRestartPauseMs + SESSION_RESTART_MS, SESSION_RESTART_MAX_MS);
                                LogBuffer.add("[ANDROID] " + getString(R.string.log_session_restarted, down));
                                Intent next = new Intent(lastStart);
                                notificationHandler.post(() -> {
                                    restartWith(next);
                                    lastError = getString(R.string.tunnel_session_restarted);
                                });
                            }
                        } else {
                            sessionDownSinceMs = 0L;
                        }
                    } else {
                        disconnectedSinceMs = 0L;
                        sessionDownSinceMs = 0L;
                        // A Session that stays up for a while is a healthy tunnel:
                        // the next failure starts from the short pause again.
                        if (sessionUpSinceMs == 0L) {
                            sessionUpSinceMs = now;
                        } else if (now - sessionUpSinceMs >= SESSION_HEALTHY_MS) {
                            sessionRestartPauseMs = SESSION_RESTART_MS;
                        }
                        if (Status.CONNECTING.equals(status) && active) {
                            status = Status.CONNECTED;
                            lastError = getString(R.string.transport_restored);
                        }
                    }
                }
            }
            if (running && active && !standby && !failoverSwitched) checkConfigOffer();
            if (running && active && !standby && !failoverSwitched && Mobile.isConnected()) checkTunnel();
            if (running && active && !standby && !failoverSwitched && Mobile.isConnected()) checkExtraChannels();
        }
    };

    // With the screen off nobody sees the notification, and waking the CPU
    // every second for it drains the battery. One combined tick every 5 s
    // runs the speed update (with LogBuffer.drain) and the health check; with
    // the screen on they keep their 1 s and 2 s pace.
    private static final long IDLE_TICK_MS = 5_000;
    private volatile long lastHealthCheckAt;
    private PowerManager powerManager;
    // Standby (screen off / network asleep): the core pauses its idle
    // keepalives and keeps reporting the last connected state, so the health
    // checker must not touch the kill switch, the session restart timer or
    // the probes. Wake on screen-on and on every network change.
    private volatile boolean standby;
    private volatile long standbyHoldUntil;
    // After a wake on a network change, give the Session time to reconnect
    // (the health checker runs meanwhile) before the next screen-off tick
    // can put it back into standby.
    private static final long STANDBY_HOLD_MS = 30_000;
    private BroadcastReceiver screenReceiver;
    private ConnectivityManager.NetworkCallback networkCallback;
    // Non-VPN networks the callback currently reports available: an onLost
    // in standby tells "nothing left" from "another network (e.g. LTE) is
    // already up" and the Session can move to it.
    private final Set<Network> availableNetworks = Collections.synchronizedSet(new HashSet<>());
    // Whether the speed/health ticker is posted and drives FailoverController
    // itself (from CONNECTED until the next stop or restart).
    private volatile boolean tickerActive;
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!running) return;
            long now = SystemClock.elapsedRealtime();
            speedUpdater.run();
            boolean screenOn = screenInteractive();
            if (screenOn && standby) {
                // A missed screen-on broadcast: wake and resume the 1 s pace.
                Mobile.wake();
                standby = false;
                if (failover != null) failover.onScreenOn(now);
            } else if (!screenOn && !standby && now >= standbyHoldUntil) {
                enterStandby();
            }
            if (!screenOn || now - lastHealthCheckAt >= 2000) {
                lastHealthCheckAt = now;
                healthChecker.run();
            }
            if (running) {
                notificationHandler.postDelayed(this, screenOn ? 1000 : IDLE_TICK_MS);
            }
        }
    };

    // Drives FailoverController while the speed/health ticker is not running:
    // during CONNECTING (the initial start or a restart after a switch or a
    // failed probe) the health checker does not run, so CONNECT_TIMEOUT and
    // PROBE_CONNECT_TIMEOUT would never fire without this ticker. It stops
    // itself once the speed ticker takes over and is removed on stop/restart.
    private static final long FAILOVER_TICK_MS = 1_000;
    private final Runnable failoverTicker = new Runnable() {
        @Override public void run() {
            if (!running || !active || tickerActive) return;
            if (failover == null || !failover.isEnabled()) return;
            boolean connected = Mobile.isConnected();
            boolean suppressed = awaitingCaptcha.get() || checkPending();
            failover.tick(SystemClock.elapsedRealtime(), connected, suppressed);
            if (running && active && !tickerActive) notificationHandler.postDelayed(this, FAILOVER_TICK_MS);
        }
    };

    private boolean screenInteractive() {
        if (powerManager == null) powerManager = getSystemService(PowerManager.class);
        return powerManager == null || powerManager.isInteractive();
    }

    private void enterStandby() {
        if (standby || !running || !active || screenInteractive()) return;
        // Standby keeps the last connected state: only enter it while the
        // tunnel is actually up, never in the middle of connecting.
        if (!Status.CONNECTED.equals(status) || !Mobile.isConnected()) return;
        Mobile.standby();
        standby = true;
    }

    private void wakeCore(boolean refreshTicker) {
        Mobile.wake();
        standby = false;
        if (refreshTicker && running) {
            tickerActive = true;
            notificationHandler.removeCallbacks(failoverTicker);
            notificationHandler.removeCallbacks(ticker);
            notificationHandler.post(ticker);
        }
    }

    private void onScreenOn() {
        if (!screenInteractive()) return;
        wakeCore(true);
        if (failover != null) failover.onScreenOn(SystemClock.elapsedRealtime());
    }

    private void onScreenOff() {
        if (screenInteractive()) return;
        standbyHoldUntil = 0;
        enterStandby();
    }

    private void onNetworkChanged() {
        wakeCore(false);
        standbyHoldUntil = SystemClock.elapsedRealtime() + STANDBY_HOLD_MS;
        if (failover != null) failover.onNetworkChanged(SystemClock.elapsedRealtime());
    }

    // An underlying network went away. With the screen off in standby, a
    // loss with no other network stays in standby; when another non-VPN
    // network is already available (its onAvailable came earlier), wake the
    // Session as on any network change, respecting the 30 s hold so a
    // flapping network cannot wake it again and again.
    private void onNetworkLost(boolean anotherAvailable) {
        long now = SystemClock.elapsedRealtime();
        if (!screenInteractive() && standby) {
            if (!anotherAvailable || now < standbyHoldUntil) return;
        }
        onNetworkChanged();
    }

    // Defensive: the callback watches non-VPN networks only, but a VPN
    // network must never count as a change of the phone's connectivity.
    private static boolean isVpnNetwork(ConnectivityManager connectivity, Network network) {
        if (connectivity == null || network == null) return false;
        NetworkCapabilities capabilities = connectivity.getNetworkCapabilities(network);
        return capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    // The service side of FailoverController: profile lookup, completeness
    // checks and the actual restart with an intent built the same way as the
    // connect button (ConnectionStarter.tunnelIntent).
    private FailoverController.Host failoverHost() {
        return new FailoverController.Host() {
            @Override public String problem(long profileId) {
                Profile p = new ProfileStore(new SecureSettings(OpenFluxTunnelService.this)).byId(profileId);
                return ConnectionStarter.problem(OpenFluxTunnelService.this, p);
            }

            @Override public void warnInvalid(int target, long profileId, String problem) {
                String word = target == FailoverController.BACKUP ? "backup" : "primary";
                LogBuffer.add("[FAILOVER] " + word + " invalid: " + problem);
                lastError = getString(target == FailoverController.BACKUP
                        ? R.string.failover_backup_invalid : R.string.failover_primary_invalid, problem);
            }

            @Override public boolean switchTo(int target, long profileId, long now) {
                Profile p = new ProfileStore(new SecureSettings(OpenFluxTunnelService.this)).byId(profileId);
                if (p == null) return false;
                Intent next = ConnectionStarter.tunnelIntent(OpenFluxTunnelService.this, p);
                activeProfileId = profileId;
                backupActive = target == FailoverController.BACKUP;
                notificationHandler.post(() -> restartWith(next));
                return true;
            }

            @Override public void log(String line) {
                LogBuffer.add(line);
            }
        };
    }

    public static boolean isRunning() { return running; }
    public static String getStatus() { return status; }
    public static String getLastError() { return lastError; }
    public static long getConnectedAtMillis() { return connectedAtMillis; }
    public static long getSentPerSec() { return sentPerSec; }
    public static long getReceivedPerSec() { return receivedPerSec; }
    public static long getActiveProfileId() { return activeProfileId; }
    public static boolean isBackupActive() { return backupActive; }

    // Package-private so MainActivity's Home screen can format the same
    // numbers this service already tracks (getSentPerSec/getReceivedPerSec).
    static String formatSpeed(Context context, long bytesPerSecond) {
        if (bytesPerSecond < 1024) return context.getString(R.string.speed_bps, bytesPerSecond);
        if (bytesPerSecond < 1024 * 1024) return context.getString(R.string.speed_kbps, bytesPerSecond / 1024.0);
        return context.getString(R.string.speed_mbps, bytesPerSecond / (1024.0 * 1024.0));
    }

    private void startSpeedUpdates() {
        bytesSent.set(0);
        bytesReceived.set(0);
        lastSampledSent = 0;
        lastSampledReceived = 0;
        lastSampledAt = SystemClock.elapsedRealtime();
        disconnectedSinceMs = 0L;
        sessionDownSinceMs = 0L;
        lastProbeAt = 0L;
        lastTrafficAt = SystemClock.elapsedRealtime();
        lastProbeSent = 0L;
        lastProbeReceived = 0L;
        probeFailures = 0;
        lastHealthCheckAt = SystemClock.elapsedRealtime();
        standbyHoldUntil = 0;
        tickerActive = true;
        notificationHandler.removeCallbacks(failoverTicker);
        notificationHandler.removeCallbacks(ticker);
        notificationHandler.post(ticker);
    }

    private void stopSpeedUpdates() {
        tickerActive = false;
        notificationHandler.removeCallbacks(ticker);
        notificationHandler.removeCallbacks(failoverTicker);
        standby = false;
        sentPerSec = 0;
        receivedPerSec = 0;
    }

    private void startFailoverTicker() {
        notificationHandler.removeCallbacks(failoverTicker);
        notificationHandler.post(failoverTicker);
    }

    // The app's language on Android before 13 (see Lang).
    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    @Override public void onCreate() {
        super.onCreate();
        failover = new FailoverController(failoverHost());
        screenReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String action = intent == null ? null : intent.getAction();
                if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    onScreenOn();
                } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    onScreenOff();
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(screenReceiver, filter);
        }
        // Watch the phone's underlying (non-VPN) networks: this app's own
        // tunnel going down and up around a restart or a failover switch must
        // not look like a network change (which would probe the primary at
        // once), while a Wi-Fi <-> LTE switch still does. The default request
        // already requires NET_CAPABILITY_NOT_VPN; naming it keeps that clear.
        NetworkRequest request = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build();
        ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
        if (connectivity != null) {
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    if (isVpnNetwork(connectivity, network)) return;
                    availableNetworks.add(network);
                    notificationHandler.post(() -> onNetworkChanged());
                }

                @Override public void onLost(Network network) {
                    if (isVpnNetwork(connectivity, network)) return;
                    boolean anotherAvailable;
                    synchronized (availableNetworks) {
                        availableNetworks.remove(network);
                        anotherAvailable = !availableNetworks.isEmpty();
                    }
                    boolean another = anotherAvailable;
                    notificationHandler.post(() -> onNetworkLost(another));
                }
            };
            try {
                connectivity.registerNetworkCallback(request, networkCallback);
            } catch (RuntimeException ignored) {
                networkCallback = null;
            }
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopTunnel();
            return START_NOT_STICKY;
        }
        if (running) return START_STICKY;
        // A tunnel the person starts starts over: only a restart by the
        // health checker (which comes through here too, see restartWith)
        // keeps the growing pause.
        if (!restartingInternally) sessionRestartPauseMs = SESSION_RESTART_MS;

        // A foreground service started via startForegroundService() must call
        // startForeground() right away - any early stopSelf() before that
        // (e.g. on a validation error below) would otherwise crash the app
        // with ForegroundServiceDidNotStartInTimeException.
        if (!restartingInternally) backupActive = false;
        createNotificationChannel();
        String connecting = getString(R.string.status_connecting);
        if (backupActive) connecting += " · " + getString(R.string.failover_backup_badge);
        shownNotification = connecting;
        startForeground(NOTIFICATION_ID, notification(shownNotification));

        String transportTypeExtra = intent == null ? null : intent.getStringExtra(EXTRA_TRANSPORT_TYPE);
        final String transportType = transportTypeExtra == null || transportTypeExtra.isEmpty()
                ? "yandex" : transportTypeExtra;
        String sessionExtra = intent == null ? null : intent.getStringExtra(EXTRA_SESSION_TRANSPORTS);
        sessionTransports = sessionExtra == null ? "" : sessionExtra;
        boolean stream = intent != null && intent.getBooleanExtra(EXTRA_STREAM, false);
        streamType = stream ? transportType : "";
        activeProfileId = intent == null ? 0L : intent.getLongExtra(EXTRA_PROFILE_ID, 0L);
        String transportParamsExtra = intent == null ? null : intent.getStringExtra(EXTRA_TRANSPORT_PARAMS);
        transportParams = transportParamsExtra == null ? "" : transportParamsExtra;
        // MAX takes a token; Cups.online and Avito Code a base64 room code,
        // checked by the core.
        boolean needsUrl = !"oneme".equals(transportType) && !"cupsonline".equals(transportType)
                && !"avito".equals(transportType) && sessionTransports.isEmpty();

        String url = intent == null ? null : intent.getStringExtra(EXTRA_DOCUMENT_URL);
        if (needsUrl && (url == null || !url.startsWith("https://"))) {
            lastError = getString(R.string.err_bad_doc_url);
            status = Status.ERROR;
            running = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        if (url == null) url = "";
        String dnsServer = intent.getStringExtra(EXTRA_DNS_SERVER);
        String encryptionSecretExtra = intent.getStringExtra(EXTRA_ENCRYPTION_SECRET);
        final String encryptionSecret = encryptionSecretExtra == null ? "" : encryptionSecretExtra;
        if (!encryptionSecret.isEmpty() && encryptionSecret.length() < 16) {
            lastError = getString(R.string.err_short_secret);
            status = Status.ERROR;
            running = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        String codecExtra = intent.getStringExtra(EXTRA_CODEC);
        final String codec = codecExtra == null || codecExtra.isEmpty() ? "batched" : codecExtra;
        String maxTokenExtra = intent.getStringExtra(EXTRA_MAX_TOKEN);
        final String maxToken = maxTokenExtra == null ? "" : maxTokenExtra;
        String maxUidExtra = intent.getStringExtra(EXTRA_MAX_UID);
        final String maxUid = maxUidExtra == null ? "" : maxUidExtra;
        String selectedDns = DnsServer.effective(dnsServer);
        if (selectedDns == null) {
            lastError = getString(R.string.err_dns_ipv4);
            status = Status.ERROR;
            stopSelf();
            return START_NOT_STICKY;
        }
        int userMtu = Math.max(576, Math.min(1500, intent.getIntExtra(EXTRA_MTU, 1400)));
        // The core's tunnel MTU rule (mobile.TunMTU / ClassicTunMTU): when
        // Telemost is the top-priority carrier the VPN interface gets at
        // most 1150, so one IPv4 packet fits one Telemost piece. A zero rule
        // keeps the user's MTU.
        int mtuRule = 0;
        try {
            mtuRule = (int) (sessionTransports.isEmpty()
                    ? Mobile.classicTunMTU(transportType)
                    : Mobile.tunMTU(sessionTransports));
        } catch (RuntimeException ignored) {
            mtuRule = 0;
        }
        int mtu = mtuRule > 0 ? Math.min(userMtu, mtuRule) : userMtu;

        if (!restartingInternally) {
            ProfileStore store = new ProfileStore(new SecureSettings(this));
            Profile p = activeProfileId != 0 ? store.byId(activeProfileId) : null;
            if (p == null && activeProfileId == 0) {
                p = store.byId(store.getSelectedId());
                if (p != null) activeProfileId = p.id;
            }
            boolean auto = p != null && p.autoFailover && p.backupId != 0 && p.backupId != p.id
                    && !stream && !ConnectionStarter.isProxyMode(this) && !ConnectionStarter.isExitMode(this);
            failover.reset(SystemClock.elapsedRealtime(), auto, p != null ? p.id : 0, auto ? p.backupId : 0);
            backupActive = false;
        }

        active = true;
        running = true;
        status = Status.CONNECTING;
        lastError = "";
        tickerActive = false;
        startFailoverTicker();
        int session = generation.incrementAndGet();
        int selectedMtu = mtu;
        String finalUrl = url;
        lastStart = new Intent(intent);
        workers.execute(() -> startTunnel(transportType, finalUrl, encryptionSecret, codec, maxToken, maxUid, selectedDns, selectedMtu, session));
        return START_STICKY;
    }

    private String startCarrier(String transportType, String url, String encryptionSecret, String codec, String maxToken, String maxUid) {
        LogBuffer.applyCoreLevel(this);
        if (!streamType.isEmpty()) return Mobile.startStreamPacket(streamType, url);
        // The routing settings for this start (the core reads them in Start).
        String routingError = RoutingSettings.apply(this, routingDnsUpstream);
        if (!routingError.isEmpty()) return routingError;
        String specs = sessionTransports;
        return specs.isEmpty()
                ? Mobile.startWithParams(transportType, url, encryptionSecret, codec, maxToken, maxUid, transportParams)
                : Mobile.startSession(specs, encryptionSecret);
    }

    private void startTunnel(String transportType, String url, String encryptionSecret, String codec, String maxToken, String maxUid, String dnsServerParam, int mtu, int session) {
        if (!isCurrent(session)) return;
        routingDnsUpstream = dnsServerParam;
        CaptchaActivity.initCookieStore(this);
        // A start that fails, or a carrier that does not come up, is tried
        // again after a growing pause (CONNECT_RETRY_MIN_MS up to
        // CONNECT_RETRY_MAX_MS) for as long as the tunnel is on: no
        // network at the moment, a document the server is slow to open or
        // a node restarting must not leave the user with a stopped tunnel.
        // Only a check the person did not pass stops it.
        long retryMs = CONNECT_RETRY_MIN_MS;
        while (true) {
            String error = startCarrier(transportType, url, encryptionSecret, codec, maxToken, maxUid);
            // Some transports (Volga) fail Start outright on a captcha; retry
            // with the solved cookies, which the next Start replays.
            while (error != null && !error.isEmpty() && awaitCaptcha(session)) {
                error = startCarrier(transportType, url, encryptionSecret, codec, maxToken, maxUid);
            }
            if (error == null || error.isEmpty()) {
                for (int attempt = 0; isCurrent(session) && !Mobile.isConnected() && attempt < 120; attempt++) {
                    // Only the phone's own checks block connecting; the node's are
                    // handled by the health checker once the tunnel is up.
                    if (checkPending() && Mobile.pendingCaptchaProxy().isEmpty()) {
                        if (!awaitCaptcha(session)) {
                            if (isCurrent(session)) fail(session, getString(R.string.check_failed));
                            return;
                        }
                        attempt = 0;
                    }
                    try { Thread.sleep(250); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (!isCurrent(session)) return;
                if (Mobile.isConnected()) break;
                error = getString(R.string.transport_timeout);
            }
            if (!isCurrent(session)) return;
            stopCore();
            lastError = getString(R.string.retry_in, error, retryMs / 1000);
            status = Status.CONNECTING;
            for (long waited = 0; waited < retryMs && isCurrent(session); waited += 250) {
                try { Thread.sleep(250); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (!isCurrent(session)) return;
            retryMs = Math.min(retryMs * 2, CONNECT_RETRY_MAX_MS);
        }
        lastError = "";

        try {
            Builder builder = new Builder()
                    .setSession("ReFlux")
                    .setMtu(mtu)
                    .addAddress("10.10.10.2", 24)
                    .addRoute("0.0.0.0", 0)
                    // With routing on the core answers DNS itself (and
                    // passes it on to dnsServerParam through the tunnel).
                    .addDnsServer(streamType.isEmpty() && Mobile.routingActive() ? Mobile.routingDNS() : dnsServerParam);
            applyAppFilter(builder);
            ParcelFileDescriptor established = builder.establish();
            if (established == null) throw new IOException(getString(R.string.err_no_tun));
            synchronized (outputLock) {
                if (!isCurrent(session)) {
                    established.close();
                    return;
                }
                tunnel = established;
                tunnelInput = new FileInputStream(established.getFileDescriptor());
                tunnelOutput = new FileOutputStream(established.getFileDescriptor());
            }
        } catch (IOException | IllegalArgumentException exception) {
            fail(session, exception.getMessage());
            return;
        }

        if (!isCurrent(session)) return;
        status = Status.CONNECTED;
        if (connectedAtMillis == 0L) connectedAtMillis = System.currentTimeMillis();
        startSpeedUpdates();
        FileInputStream input = tunnelInput;
        FileOutputStream output = tunnelOutput;
        workers.execute(() -> readOutgoingPackets(session, input));
        workers.execute(() -> writeIncomingPackets(session, output));
    }

    // applyAppFilter routes traffic per the user's "Приложения" settings tab:
    // whitelist mode tunnels only the selected apps, blacklist mode tunnels
    // everything except the selected apps, and "off" tunnels everything.
    // Android forbids calling both addAllowedApplication and
    // addDisallowedApplication on the same Builder, so the two modes are
    // mutually exclusive branches below. Our own package must never enter
    // the tunnel: Go opens the Yandex connection inside this process, so
    // routing our own traffic through TUN would loop it back on itself.
    private void applyAppFilter(Builder builder) {
        SharedPreferences prefs = getSharedPreferences(AppFilter.PREFS_NAME, MODE_PRIVATE);
        String mode = prefs.getString(AppFilter.KEY_MODE, AppFilter.MODE_OFF);
        Set<String> packages = prefs.getStringSet(AppFilter.KEY_PACKAGES, Collections.emptySet());

        if (AppFilter.MODE_WHITELIST.equals(mode) && !packages.isEmpty()) {
            for (String packageName : packages) {
                if (packageName.equals(getPackageName())) continue;
                try {
                    builder.addAllowedApplication(packageName);
                } catch (PackageManager.NameNotFoundException ignored) {
                    // App was uninstalled since it was selected; skip it.
                }
            }
            return;
        }

        try {
            builder.addDisallowedApplication(getPackageName());
        } catch (PackageManager.NameNotFoundException neverThrown) {
            // We are this package; it always exists.
            throw new AssertionError(neverThrown);
        }
        if (AppFilter.MODE_BLACKLIST.equals(mode)) {
            for (String packageName : packages) {
                if (packageName.equals(getPackageName())) continue;
                try {
                    builder.addDisallowedApplication(packageName);
                } catch (PackageManager.NameNotFoundException ignored) {
                    // App was uninstalled since it was selected; skip it.
                }
            }
        }
    }

    private void readOutgoingPackets(int session, FileInputStream input) {
        byte[] buffer = new byte[32767];
        try {
            while (isCurrent(session)) {
                int length = input.read(buffer);
                if (length <= 0) {
                    awaitReadable(input.getFD());
                    continue;
                }
                byte[] packet = Arrays.copyOf(buffer, length);
                if (isIpv4Tcp(packet) || isIpv4Udp(packet)) {
                    String error = Mobile.send(packet);
                    if (error != null && !error.isEmpty() && isCurrent(session)) {
                        lastError = getString(R.string.err_send_packet, error);
                    } else {
                        bytesSent.addAndGet(packet.length);
                    }
                }
            }
        } catch (IOException exception) {
            if (isCurrent(session)) fail(session, getString(R.string.err_read_tun, exception.getMessage()));
        }
    }

    // The TUN descriptor establish() returns is non-blocking: with nothing to
    // send, read() returns 0 at once and the loop above would spin a whole
    // core. Waits until the device has a packet (or a second passes, so a
    // stopped session is noticed).
    private static void awaitReadable(FileDescriptor fd) {
        StructPollfd poll = new StructPollfd();
        poll.fd = fd;
        poll.events = (short) OsConstants.POLLIN;
        try {
            Os.poll(new StructPollfd[]{poll}, 1000);
        } catch (ErrnoException ignored) {
            // EINTR and the like: the loop reads again.
        }
    }

    private void writeIncomingPackets(int session, FileOutputStream output) {
        try {
            while (isCurrent(session)) {
                // Blocks until a packet arrives; polling read() with a 2ms sleep
                // woke the CPU ~500 times a second and drained the battery.
                byte[] packet = Mobile.readTimeout(1000);
                if (packet == null || packet.length == 0) {
                    // readTimeout returns at once before the core is started.
                    Thread.sleep(2);
                    continue;
                }
                inject(session, output, packet);
                bytesReceived.addAndGet(packet.length);
            }
        } catch (IOException exception) {
            if (isCurrent(session)) fail(session, getString(R.string.err_write_tun, exception.getMessage()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void inject(int session, FileOutputStream output, byte[] packet) throws IOException {
        if (!isCurrent(session) || output == null || packet == null) return;
        synchronized (outputLock) {
            if (isCurrent(session)) output.write(packet);
        }
    }

    private boolean isCurrent(int session) {
        return active && generation.get() == session;
    }

    // A check the person must pass now. A mail.ru sign-in waits while the
    // profile's other carriers connect without it: no status, no
    // notification, the home screen tells instead (MailruNotice).
    private boolean checkPending() {
        return CaptchaActivity.pending() && !MailruLogin.canWait(sessionTransports);
    }

    private boolean awaitCaptcha(int session) {
        if (!checkPending()) return false;
        if (!Mobile.pendingCaptchaProxy().isEmpty()) {
            // The node's own document carrier is stuck; the tunnel itself
            // keeps working over another transport, so the status stays.
            lastError = getString(R.string.node_yandex_check);
            boolean solved = CaptchaActivity.awaitIfPending(this, () -> isCurrent(session));
            lastError = solved ? getString(R.string.cookies_sent) : "";
            return solved;
        }
        status = Status.CHECK;
        lastError = MailruLogin.pending() ? getString(R.string.err_mailru_login)
                : Mobile.pendingCaptchaOwn() || !Mobile.pendingCaptchaHTML().isEmpty()
                ? getString(R.string.err_transport_setup)
                : getString(R.string.err_yandex_check);
        boolean solved = CaptchaActivity.awaitIfPending(this, () -> isCurrent(session));
        if (solved) {
            status = Status.CONNECTING;
            lastError = "";
        }
        return solved;
    }

    private static boolean isIpv4Tcp(byte[] packet) {
        return packet.length >= 20 && (packet[0] >>> 4) == 4 && (packet[9] & 0xff) == 6;
    }

    // DNS and other IPv4 UDP take the same transport path to the exit node.
    private static boolean isIpv4Udp(byte[] packet) {
        return packet.length >= 20 && (packet[0] >>> 4) == 4 && (packet[9] & 0xff) == 17;
    }

    private synchronized void fail(int session, String message) {
        if (!isCurrent(session)) return;
        lastError = message == null ? getString(R.string.err_unknown) : message;
        status = Status.ERROR;
        connectedAtMillis = 0L;
        generation.incrementAndGet();
        active = false;
        stopSpeedUpdates();
        closeTunnel();
        stopCore();
        running = false;
        if (failover != null) failover.clear();
        backupActive = false;
        activeProfileId = 0L;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    // A ReFlux exit tells the client its current configuration (the core's
    // ConfigOffer) on every connection and after every change. A newer one
    // than the active profile's goes into the profile, and when it connects
    // differently (a dead document replaced on the server, a backup added)
    // the tunnel comes up again with it: the offer came over a document that
    // still works, so nobody has to send the person a new link.
    // The channel's board: the server leaves its config there, so while the
    // tunnel will not come up the app can still learn that the documents
    // moved, the key rotated or the access ended (docs/reflux/BULLETIN.md).
    // Read at most once a minute, and only when disconnected.
    private static final long BOARD_CHECK_EVERY_MS = 60_000;
    private volatile long boardCheckedAt;
    private final java.util.concurrent.atomic.AtomicBoolean checkingBoard = new java.util.concurrent.atomic.AtomicBoolean();

    private void checkBoard() {
        if (!running || !active || checkingBoard.get()) return;
        long now = SystemClock.elapsedRealtime();
        if (boardCheckedAt != 0 && now - boardCheckedAt < BOARD_CHECK_EVERY_MS) return;
        ProfileStore store = new ProfileStore(new SecureSettings(this));
        List<Profile> profiles = store.load();
        long runningId = activeProfileId != 0 ? activeProfileId : store.getSelectedId();
        Profile profile = null;
        for (Profile p : profiles) if (p.id == runningId) profile = p;
        if (profile == null || !profile.hasBoard() || profile.encryptionSecret.isEmpty()) return;
        boardCheckedAt = now;
        if (!checkingBoard.compareAndSet(false, true)) return;
        final Profile p = profile;
        workers.execute(() -> {
            try {
                applyBoardRecord(p);
            } catch (Exception e) {
                LogBuffer.add("[ANDROID] " + getString(R.string.log_board_failed, String.valueOf(e.getMessage())));
            } finally {
                checkingBoard.set(false);
            }
        });
    }

    private void applyBoardRecord(Profile profile) throws Exception {
        BoardSync.Result result = BoardSync.sync(this);
        if (!result.applied) return;
        ProfileStore store = new ProfileStore(new SecureSettings(this));
        List<Profile> profiles = store.load();
        long runningId = activeProfileId != 0 ? activeProfileId : store.getSelectedId();
        Intent started = lastStart;
        for (Profile p : profiles) {
            if (p.id != runningId || started == null) continue;
            Intent next = new Intent(started);
            p.putConnectionExtras(next, new ScriptStore(this));
            notificationHandler.post(() -> {
                restartWith(next);
                lastError = getString(R.string.tunnel_board_applied);
            });
            return;
        }
    }

    private void checkConfigOffer() {
        String offer = Mobile.pendingConfigOffer();
        if (offer == null || offer.isEmpty() || !applyingOffer.compareAndSet(false, true)) return;
        workers.execute(() -> {
            try { applyConfigOffer(offer); }
            catch (Exception e) { lastError = getString(R.string.err_apply_offer, e.getMessage()); }
            finally { applyingOffer.set(false); }
        });
    }

    private void applyConfigOffer(String offer) throws Exception {
        JSONObject o = new JSONObject(offer);
        long version = o.getLong("version");
        ProfileStore store = new ProfileStore(new SecureSettings(this));
        List<Profile> profiles = store.load();
        long runningId = activeProfileId != 0 ? activeProfileId : store.getSelectedId();
        Profile profile = null;
        for (Profile p : profiles) if (p.id == runningId) profile = p;
        Intent started = lastStart;
        if (profile == null || started == null || version <= profile.configVersion) return;
        // The selected profile may not be the one running (picked while
        // connected): the offer belongs to the channel with this key.
        if (!profile.encryptionSecret.equals(started.getStringExtra(EXTRA_ENCRYPTION_SECRET))) return;

        // The core applies document-only offers to the live Session and
        // hot-swaps the changed carriers; a key, context or mode change (or
        // no live Session) answers "restart" for the old full restart.
        JSONObject result = new JSONObject(Mobile.applyConfigOffer(offer));
        String status = result.optString("status", "");
        if (!"applied".equals(status) && !"restart".equals(status)) return;
        long newVersion = result.optLong("version", version);
        String link = result.optString("link", o.optString("link"));
        String secret = result.optString("secret", profile.encryptionSecret);
        Profile offered = Profile.fromShare(new JSONObject(Mobile.parseShareLink(Links.toCore(link))));
        offered.encryptionSecret = secret;
        boolean same = profile.sameConnection(offered);
        profile.takeConnection(offered);
        profile.configVersion = newVersion;
        store.save(profiles);
        ProfileStore.markChanged(this);
        if ("applied".equals(status) || same) return;
        Intent next = new Intent(started);
        profile.putConnectionExtras(next, new ScriptStore(this));
        // On the main thread, where the service is started normally.
        notificationHandler.post(() -> {
            restartWith(next);
            lastError = getString(R.string.tunnel_offer_applied);
        });
    }

    // Keeps the extra channels (ExtraChannels) up next to the tunnel: the
    // chosen ones are started once the tunnel is connected (and again after
    // it restarts, which stops them), the others stopped. Not for the PHP
    // stream mode, whose packets do not go through the core's router.
    private void checkExtraChannels() {
        if (!streamType.isEmpty()) return;
        java.util.Set<Long> want = ExtraChannels.ids(this);
        java.util.Set<Long> up = ExtraChannels.running();
        for (Long id : up) {
            if (!want.contains(id)) workers.execute(() -> Mobile.stopExtra(String.valueOf(id)));
        }
        long now = SystemClock.elapsedRealtime();
        java.util.Set<Long> missing = new java.util.HashSet<>();
        for (Long id : want) {
            Long tried = extraTriedAt.get(id);
            if (!up.contains(id) && (tried == null || now - tried >= EXTRA_RETRY_MS)) missing.add(id);
        }
        if (missing.isEmpty() || !startingExtras.compareAndSet(false, true)) return;
        for (Long id : missing) extraTriedAt.put(id, now);
        Intent started = lastStart;
        String mainSecret = started == null ? null : started.getStringExtra(EXTRA_ENCRYPTION_SECRET);
        workers.execute(() -> {
            try {
                // The profiles are read here, off the tick, and only to start.
                for (Profile p : ExtraChannels.chosen(this, mainSecret)) {
                    if (!missing.contains(p.id)) continue;
                    String error = ExtraChannels.start(this, p);
                    if (Mobile.ExtraNoTunnel.equals(error)) {
                        // The tunnel is restarting: next tick, not an error.
                        extraTriedAt.remove(p.id);
                    } else if (!error.isEmpty()) {
                        lastError = getString(R.string.extra_failed, p.name, error);
                    }
                }
            } finally {
                startingExtras.set(false);
            }
        });
    }

    // The carrier being attached says the channel is up, not that the
    // internet answers through it. While traffic comes in or goes out, it
    // does; when nothing passed for a while, the tunnel is asked to fetch a
    // page (the core's ProbeTunnel, through the exit), and a tunnel that
    // stopped carrying traffic is brought up again. Traffic in either
    // direction means the tunnel is in use: probes that fail meanwhile do
    // not tear down a live TUN.
    private void checkTunnel() {
        long now = SystemClock.elapsedRealtime();
        long sent = bytesSent.get();
        long received = bytesReceived.get();
        if (received != lastProbeReceived || sent != lastProbeSent) {
            // Traffic either way: the tunnel works.
            lastProbeAt = now;
            lastTrafficAt = now;
            lastProbeSent = sent;
            lastProbeReceived = received;
            probeFailures = 0;
            return;
        }
        long wait = probeFailures > 0 ? PROBE_RETRY_MS
                : now - lastTrafficAt >= PROBE_IDLE_SHORT_MS ? PROBE_EVERY_LONG_MS : PROBE_EVERY_MS;
        if (lastProbeAt == 0) lastProbeAt = now;
        if (now - lastProbeAt < wait) return;
        if (!probing.compareAndSet(false, true)) return;
        lastProbeAt = now;
        workers.execute(() -> {
            try { probeTunnel(); }
            finally { probing.set(false); }
        });
    }

    private void probeTunnel() {
        boolean unavailable = true;
        for (String url : PROBE_URLS) {
            try {
                JSONObject r = new JSONObject(Mobile.probeTunnel(url, 10_000));
                if (r.optBoolean("ok")) {
                    probeFailures = 0;
                    long sent = bytesSent.get();
                    long received = bytesReceived.get();
                    if (sent != lastProbeSent || received != lastProbeReceived) {
                        lastTrafficAt = SystemClock.elapsedRealtime();
                    }
                    lastProbeSent = sent;
                    lastProbeReceived = received;
                    return;
                }
                if (!r.optBoolean("unavailable")) unavailable = false;
            } catch (Exception e) {
                unavailable = false;
            }
        }
        if (unavailable) return; // no Session tunnel to check with
        long sent = bytesSent.get();
        long received = bytesReceived.get();
        if (Mobile.isConnected() && (sent != lastProbeSent || received != lastProbeReceived)) {
            // Traffic moved while probing: the tunnel is in use, keep it.
            probeFailures = 0;
            lastProbeSent = sent;
            lastProbeReceived = received;
            lastTrafficAt = SystemClock.elapsedRealtime();
            return;
        }
        if (++probeFailures < PROBE_FAILURES) return;
        probeFailures = 0;
        Intent next = lastStart;
        if (next == null) return;
        notificationHandler.post(() -> {
            restartWith(new Intent(next));
            lastError = getString(R.string.tunnel_probe_failed);
        });
    }

    // Brings the tunnel down and up again with next, without stopping the
    // service: the notification and the foreground state stay.
    private synchronized void restartWith(Intent next) {
        if (!running) return;
        generation.incrementAndGet();
        active = false;
        stopSpeedUpdates();
        closeTunnel();
        stopCore();
        running = false;
        restartingInternally = true;
        try {
            onStartCommand(next, 0, 0);
        } finally {
            restartingInternally = false;
        }
    }

    private synchronized void stopTunnel() {
        status = Status.STOPPING;
        generation.incrementAndGet();
        active = false;
        stopSpeedUpdates();
        closeTunnel();
        stopCore();
        running = false;
        if (failover != null) failover.clear();
        backupActive = false;
        activeProfileId = 0L;
        status = Status.STOPPED;
        lastError = "";
        connectedAtMillis = 0L;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    // Android runs one VPN at a time and takes ours away when another app
    // starts one. The default only stopped the service: the log said nothing
    // and the button went back to idle, as if the tunnel had never run.
    @Override public void onRevoke() {
        LogBuffer.add("[ANDROID] " + getString(R.string.log_tunnel_revoked));
        stopTunnel();
        status = Status.REVOKED;
    }

    // Stops the core and takes its last lines in: the next start clears
    // what the app has not read.
    private static void stopCore() {
        Mobile.stop();
        LogBuffer.drain();
    }

    @Override public void onDestroy() {
        if (screenReceiver != null) {
            try { unregisterReceiver(screenReceiver); } catch (RuntimeException ignored) { }
            screenReceiver = null;
        }
        if (networkCallback != null) {
            ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
            if (connectivity != null) {
                try { connectivity.unregisterNetworkCallback(networkCallback); } catch (RuntimeException ignored) { }
            }
            networkCallback = null;
        }
        generation.incrementAndGet();
        active = false;
        stopSpeedUpdates();
        closeTunnel();
        stopCore();
        running = false;
        if (failover != null) failover.clear();
        backupActive = false;
        activeProfileId = 0L;
        if (!Status.ERROR.equals(status) && !Status.REVOKED.equals(status)) status = Status.STOPPED;
        connectedAtMillis = 0L;
        workers.shutdownNow();
        super.onDestroy();
    }

    private void closeTunnel() {
        synchronized (outputLock) {
            if (tunnel != null) {
                try { tunnel.close(); } catch (IOException ignored) { }
                tunnel = null;
            }
            tunnelInput = null;
            tunnelOutput = null;
        }
    }

    private void createNotificationChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "ReFlux Tunnel", NotificationManager.IMPORTANCE_LOW));
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent content = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(this, OpenFluxTunnelService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(
                this, 0, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("ReFlux")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_openflux_notification)
                .setOngoing(true)
                .setContentIntent(content)
                .addAction(R.drawable.ic_power, getString(R.string.disconnect), stopIntent)
                .build();
    }

    // Re-posting an unchanged notification every second still wakes
    // SystemUI to redraw it; idle speeds stay the same text.
    private String shownNotification = "";

    private void updateNotification(String text) {
        if (text.equals(shownNotification)) return;
        shownNotification = text;
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(text));
    }
}
