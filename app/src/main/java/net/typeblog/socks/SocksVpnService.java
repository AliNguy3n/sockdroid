package net.typeblog.socks;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import net.typeblog.socks.util.ProfileManager;
import net.typeblog.socks.util.Routes;
import net.typeblog.socks.util.Utility;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import static net.typeblog.socks.util.Constants.*;
import static net.typeblog.socks.BuildConfig.DEBUG;

public class SocksVpnService extends VpnService {
    class VpnBinder extends IVpnService.Stub {
        @Override
        public boolean isRunning() {
            return mRunning;
        }

        @Override
        public void stop() {
            // Runs on a binder thread. Report "stopped" right away, but tear down on the
            // main thread like every other lifecycle path, so two threads can never be
            // closing the tun interface at the same time.
            mRunning = false;
            mMainHandler.post(() -> stopMe(null));
        }
    }

    private static final String TAG = SocksVpnService.class.getSimpleName();
    // tun2socks forks and its parent exits before the child has bound the unix socket,
    // so the socket file appearing is the signal that the child is ready for the fd.
    private static final long SOCKET_WAIT_TIMEOUT_MS = 10000;
    private static final long SOCKET_POLL_INTERVAL_MS = 20;
    private static final int SOCKET_LIVENESS_CHECK_EVERY = 10;
    // bind() and listen() are adjacent syscalls in tun2socks, but connect() can still
    // land between them and be refused.
    private static final int SENDFD_MAX_RETRIES = 5;
    private static final long SENDFD_RETRY_DELAY_MS = 100;
    private static final long PROCESS_CHECK_INTERVAL_MS = 5000;
    // How long a native process gets to exit on SIGTERM before it is SIGKILLed.
    private static final long PROCESS_EXIT_GRACE_MS = 1000;
    // A crashing native process is restarted with the tun interface kept up, so traffic
    // is held rather than leaked meanwhile. Past this budget the VPN gives up.
    private static final int MAX_CRASH_RESTARTS = 5;
    private static final long CRASH_RESTART_WINDOW_MS = 5 * 60 * 1000;
    private static final long CRASH_RESTART_DELAY_MS = 2000;
    // Network switches tend to come in bursts (Wi-Fi drops, cellular comes up, Wi-Fi
    // comes back); restart once things have settled.
    private static final long NETWORK_RESTART_DEBOUNCE_MS = 1500;
    private static final String PROXY_TYPE_HTTP = "HTTP";
    private static final String TUN2SOCKS_BINARY = "libtun2socks.so";
    private static final String PDNSD_BINARY = "libpdnsd.so";
    private static final String CHANNEL_ID = "net.typeblog.socks";
    private static final String STATUS_CHANNEL_ID = "net.typeblog.socks.status";
    private static final int NOTIFICATION_ID = 1;
    private static final int STATUS_NOTIFICATION_ID = 2;

    /** What the native processes are started with; kept so they can be restarted. */
    private static final class NativeConfig {
        final String server;
        final int port;
        final String proxyType;
        final String user;
        final String passwd;
        final String dns;
        final int dnsPort;
        final boolean ipv6;
        final String udpgw;

        NativeConfig(String server, int port, String proxyType, String user, String passwd,
                     String dns, int dnsPort, boolean ipv6, String udpgw) {
            this.server = server;
            this.port = port;
            this.proxyType = proxyType;
            this.user = user;
            this.passwd = passwd;
            this.dns = dns;
            this.dnsPort = dnsPort;
            this.ipv6 = ipv6;
            this.udpgw = udpgw;
        }
    }

    // Main thread only.
    private ParcelFileDescriptor mInterface;
    private NativeConfig mConfig;
    private String mProfileName;
    private boolean mRestartPending = false;
    private final ArrayDeque<Long> mCrashRestarts = new ArrayDeque<>();
    private ConnectivityManager.NetworkCallback mNetworkCallback;
    private Network mUnderlyingNetwork;

    private volatile boolean mRunning = false;
    // Bumped by every start, restart and stop. Background work remembers the session it
    // was started for and gives up once that is no longer current, so a stale task can
    // never act on behalf of a VPN that has since been torn down or restarted.
    private volatile int mSession = 0;

    private final IBinder mBinder = new VpnBinder();
    private final ExecutorService mBackgroundExecutor = Executors.newSingleThreadExecutor();
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Runnable mProcessCheckRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mRunning || mRestartPending) {
                return;
            }

            if (!areProcessesAlive()) {
                Log.e(TAG, "Native process stopped; restarting it");
                handleNativeFailure(getString(R.string.err_vpn_process_died));
                return;
            }

            mMainHandler.postDelayed(this, PROCESS_CHECK_INTERVAL_MS);
        }
    };
    private final Runnable mNetworkRestartRunnable = () -> {
        if (mInterface != null) {
            Log.i(TAG, "Underlying network changed; restarting native processes");
            restartNative(0);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {

        if (DEBUG) {
            Log.d(TAG, "starting");
        }

        // Already running, or starting: a second establish() would replace (and leak)
        // the interface and launch a duplicate set of native processes.
        if (mInterface != null) {
            // This start may still have come through startForegroundService(), which
            // requires a startForeground() call of its own.
            startForegroundNotification(mProfileName);
            return START_STICKY;
        }

        // A null intent is a sticky restart after our process was killed; an intent with
        // no extras comes from always-on VPN. Either way, bring up the default profile.
        if (intent == null || !intent.hasExtra(INTENT_NAME)) {
            intent = Utility.buildVpnIntent(this, new ProfileManager(this, true).getDefault());
        }

        final String name = intent.getStringExtra(INTENT_NAME);
        final String server = intent.getStringExtra(INTENT_SERVER);
        final int port = intent.getIntExtra(INTENT_PORT, 1080);
        final String proxyType = intent.getStringExtra(INTENT_PROXY_TYPE);
        final String username = intent.getStringExtra(INTENT_USERNAME);
        final String passwd = intent.getStringExtra(INTENT_PASSWORD);
        final String route = intent.getStringExtra(INTENT_ROUTE);
        final String dns = intent.getStringExtra(INTENT_DNS);
        final int dnsPort = intent.getIntExtra(INTENT_DNS_PORT, 53);
        final boolean perApp = intent.getBooleanExtra(INTENT_PER_APP, false);
        final boolean appBypass = intent.getBooleanExtra(INTENT_APP_BYPASS, false);
        final String[] appList = intent.getStringArrayExtra(INTENT_APP_LIST);
        final boolean ipv6 = intent.getBooleanExtra(INTENT_IPV6_PROXY, false);
        final String udpgw = intent.getStringExtra(INTENT_UDP_GW);

        // Must come before any early return: we may have been started with
        // startForegroundService(), which crashes the app if startForeground() is never
        // called.
        if (!startForegroundNotification(name)) {
            stopMe(null);
            return START_NOT_STICKY;
        }

        if (TextUtils.isEmpty(name) || TextUtils.isEmpty(server) || TextUtils.isEmpty(dns)) {
            Log.e(TAG, "Missing required VPN parameters");
            stopMe(getString(R.string.err_vpn_config));
            return START_NOT_STICKY;
        }

        if (!System.isAvailable()) {
            Log.e(TAG, "Native library unavailable; stopping VPN");
            stopMe(getString(R.string.err_vpn_native));
            return START_NOT_STICKY;
        }

        // The UI checks this before starting us, but restarts and always-on do not
        // go through the UI.
        if (VpnService.prepare(this) != null) {
            Log.e(TAG, "VPN permission not granted; stopping");
            stopMe(getString(R.string.err_vpn_permission));
            return START_NOT_STICKY;
        }

        mInterface = configure(name, route, perApp, appBypass, appList, ipv6);
        if (mInterface == null) {
            stopMe(getString(R.string.err_vpn_establish));
            return START_NOT_STICKY;
        }

        if (DEBUG) {
            Log.d(TAG, "fd: " + mInterface.getFd());
        }

        mProfileName = name;
        mConfig = new NativeConfig(server, port, proxyType, username, passwd, dns, dnsPort, ipv6, udpgw);
        mCrashRestarts.clear();
        cancelStoppedNotification();
        registerNetworkCallback();
        launchNative(++mSession, false);

        return START_STICKY;
    }

    @Override
    public void onRevoke() {
        super.onRevoke();
        stopMe(getString(R.string.err_vpn_revoked));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        stopMe(null);
        mMainHandler.removeCallbacksAndMessages(null);
        // No waiting here: this is the main thread, and background work notices the
        // session change and bails out on its own.
        mBackgroundExecutor.shutdownNow();
    }

    private boolean startForegroundNotification(String name) {
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager notificationManager = getSystemService(NotificationManager.class);
            if (notificationManager == null) {
                Log.e(TAG, "NotificationManager unavailable; stopping VPN");
                return false;
            }
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.channel_name), NotificationManager.IMPORTANCE_NONE);
            notificationManager.createNotificationChannel(channel);
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }

        Notification notification = builder
                .setContentTitle(getString(R.string.notify_title))
                .setContentText(String.format(getString(R.string.notify_msg), name))
                .setPriority(Notification.PRIORITY_MIN)
                .setSmallIcon(R.drawable.ic_vpn)
                .setContentIntent(mainActivityIntent())
                .build();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        return true;
    }

    private PendingIntent mainActivityIntent() {
        int intentFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            intentFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), intentFlags);
    }

    /**
     * Tells the user why the VPN went down. Without this a VPN that dies in the
     * background simply disappears, and the reason only ever reaches logcat.
     */
    private void notifyStopped(String reason) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(STATUS_CHANNEL_ID,
                    getString(R.string.channel_status_name), NotificationManager.IMPORTANCE_LOW));
            builder = new Notification.Builder(this, STATUS_CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }

        nm.notify(STATUS_NOTIFICATION_ID, builder
                .setContentTitle(getString(R.string.notify_stopped_title))
                .setContentText(reason)
                .setSmallIcon(R.drawable.ic_vpn)
                .setContentIntent(mainActivityIntent())
                .setAutoCancel(true)
                .build());
    }

    private void cancelStoppedNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(STATUS_NOTIFICATION_ID);
        }
    }

    /** Main thread only. {@code reason} is shown to the user; null for a normal stop. */
    private void stopMe(String reason) {
        mSession++;
        mRunning = false;
        mRestartPending = false;
        mMainHandler.removeCallbacks(mNetworkRestartRunnable);
        stopProcessMonitor();
        unregisterNetworkCallback();

        // Non-blocking on purpose; a process that is slow to exit is finished off by the
        // cleanup at the start of the next launch.
        Utility.signalPidFile(getFilesDir() + "/tun2socks.pid", TUN2SOCKS_BINARY);
        Utility.signalPidFile(getFilesDir() + "/pdnsd.pid", PDNSD_BINARY);

        if (mInterface != null) {
            try {
                mInterface.close();
            } catch (IOException e) {
                Log.w(TAG, "Error closing VPN interface", e);
            }
            mInterface = null;
        }
        mConfig = null;

        stopForeground(true);

        if (reason != null) {
            notifyStopped(reason);
        }

        stopSelf();
    }

    private void startProcessMonitor() {
        mMainHandler.removeCallbacks(mProcessCheckRunnable);
        mMainHandler.postDelayed(mProcessCheckRunnable, PROCESS_CHECK_INTERVAL_MS);
    }

    private void stopProcessMonitor() {
        mMainHandler.removeCallbacks(mProcessCheckRunnable);
    }

    private boolean areProcessesAlive() {
        String tunPidPath = getFilesDir() + "/tun2socks.pid";
        String dnsPidPath = getFilesDir() + "/pdnsd.pid";

        Integer tunPid = Utility.readPidFile(tunPidPath);
        Integer dnsPid = Utility.readPidFile(dnsPidPath);

        if (tunPid == null || dnsPid == null) {
            Log.e(TAG, "Missing or invalid pidfile; tun=" + tunPid + " dns=" + dnsPid);
            return false;
        }

        boolean tunAlive = Utility.isProcessAlive(tunPid);
        boolean dnsAlive = Utility.isProcessAlive(dnsPid);

        if (!tunAlive || !dnsAlive) {
            Log.e(TAG, "Process not alive; tun=" + tunPid + " dns=" + dnsPid);
        }

        return tunAlive && dnsAlive;
    }

    /**
     * A native process died or failed to come back. Restart it while the crash budget
     * lasts; the tun interface stays up throughout, so traffic is held, not leaked.
     */
    private void handleNativeFailure(String reason) {
        long now = SystemClock.elapsedRealtime();
        while (!mCrashRestarts.isEmpty() && now - mCrashRestarts.peekFirst() > CRASH_RESTART_WINDOW_MS) {
            mCrashRestarts.pollFirst();
        }

        if (mCrashRestarts.size() >= MAX_CRASH_RESTARTS) {
            Log.e(TAG, "Native processes failed " + MAX_CRASH_RESTARTS + " times in a row; stopping VPN");
            stopMe(reason);
            return;
        }

        mCrashRestarts.addLast(now);
        restartNative(CRASH_RESTART_DELAY_MS);
    }

    /** Restarts pdnsd and tun2socks on the existing tun interface. Main thread only. */
    private void restartNative(long delayMs) {
        if (mInterface == null) {
            return;
        }

        stopProcessMonitor();
        mRestartPending = true;
        // Invalidates whatever start is still in flight; the new launch cleans up after it.
        final int session = ++mSession;
        mMainHandler.postDelayed(() -> {
            if (session == mSession) {
                launchNative(session, true);
            }
        }, delayMs);
    }

    private void launchNative(final int session, final boolean isRestart) {
        final NativeConfig config = mConfig;
        final ParcelFileDescriptor tun;
        try {
            // The background task owns its own copy of the fd, so the number it sends to
            // tun2socks stays valid even if stopMe() closes mInterface in the meantime.
            tun = mInterface.dup();
        } catch (IOException e) {
            Log.e(TAG, "Failed to dup VPN interface", e);
            stopMe(getString(R.string.err_vpn_establish));
            return;
        }

        try {
            mBackgroundExecutor.execute(() -> {
                String error;
                try {
                    error = startNative(session, tun.getFd(), config);
                } catch (Exception e) {
                    Log.e(TAG, "Error during VPN initialization", e);
                    error = getString(R.string.err_vpn_tun2socks);
                } finally {
                    try {
                        tun.close();
                    } catch (IOException ignored) {
                    }
                }
                final String result = error;
                mMainHandler.post(() -> onNativeStarted(session, isRestart, result));
            });
        } catch (RejectedExecutionException e) {
            // Service is being destroyed.
            try {
                tun.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void onNativeStarted(int session, boolean isRestart, String error) {
        if (session != mSession) {
            return;
        }

        if (error == null) {
            mRestartPending = false;
            mRunning = true;
            startProcessMonitor();
        } else if (isRestart) {
            handleNativeFailure(error);
        } else {
            stopMe(error);
        }
    }

    private boolean isStale(int session) {
        return session != mSession;
    }

    private void registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || mNetworkCallback != null) {
            return;
        }

        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) {
            return;
        }

        // This app is excluded from its own VPN, so its default network is the
        // underlying one that tun2socks and pdnsd actually use.
        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                mMainHandler.post(() -> onDefaultNetworkChanged(network));
            }
        };

        try {
            cm.registerDefaultNetworkCallback(callback);
            mNetworkCallback = callback;
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to register network callback", e);
        }
    }

    private void unregisterNetworkCallback() {
        if (mNetworkCallback == null) {
            return;
        }

        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm != null) {
            try {
                cm.unregisterNetworkCallback(mNetworkCallback);
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to unregister network callback", e);
            }
        }
        mNetworkCallback = null;
        mUnderlyingNetwork = null;
    }

    private void onDefaultNetworkChanged(Network network) {
        if (mInterface == null || mNetworkCallback == null) {
            return;
        }

        Network previous = mUnderlyingNetwork;
        mUnderlyingNetwork = network;
        // Lets the system report the VPN as metered/unmetered etc. like the real network.
        // (Always true here, the callback is API 24+; spelled out for lint.)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            setUnderlyingNetworks(new Network[]{network});
        }

        // The first callback just reports the current network. Afterwards, a different
        // network means every connection tun2socks and pdnsd hold is on a dead path and
        // would otherwise hang until TCP gives up, which can take many minutes.
        if (previous != null && !previous.equals(network)) {
            mMainHandler.removeCallbacks(mNetworkRestartRunnable);
            mMainHandler.postDelayed(mNetworkRestartRunnable, NETWORK_RESTART_DEBOUNCE_MS);
        }
    }

    private ParcelFileDescriptor configure(String name, String route, boolean perApp, boolean bypass, String[] apps, boolean ipv6) {
        Builder b = new Builder();
        b.setMtu(1500)
                .setSession(name)
                .addAddress("26.26.26.1", 24)
                .addDnsServer("8.8.8.8");

        if (ipv6) {
            // Route all IPv6 traffic
            b.addAddress("fdfe:dcba:9876::1", 126)
                    .addRoute("::", 0);
        }

        Routes.addRoutes(this, b, route);

        // Add the default DNS
        // Note that this DNS is just a stub.
        // Actual DNS requests will be redirected through pdnsd.
        b.addRoute("8.8.8.8", 32);

        // Do app routing
        if (!perApp) {
            // Just bypass myself
            try {
                b.addDisallowedApplication("net.typeblog.socks");
            } catch (PackageManager.NameNotFoundException e) {
                Log.w(TAG, "Package net.typeblog.socks not found for disallow", e);
            } catch (Exception e) {
                Log.e(TAG, "Error adding disallowed application", e);
            }
        } else {
            if (bypass) {
                // First, bypass myself
                try {
                    b.addDisallowedApplication("net.typeblog.socks");
                } catch (PackageManager.NameNotFoundException e) {
                    Log.w(TAG, "Package net.typeblog.socks not found", e);
                } catch (Exception e) {
                    Log.e(TAG, "Error adding disallowed application", e);
                }

                if (apps != null) {
                    for (String p : apps) {
                        if (TextUtils.isEmpty(p))
                            continue;

                        try {
                            b.addDisallowedApplication(p.trim());
                        } catch (PackageManager.NameNotFoundException e) {
                            Log.w(TAG, "Package not found for bypass: " + p, e);
                        } catch (Exception e) {
                            Log.e(TAG, "Error adding disallowed app: " + p, e);
                        }
                    }
                }
            } else {
                if (apps != null) {
                    for (String p : apps) {
                        if (TextUtils.isEmpty(p) || p.trim().equals("net.typeblog.socks")) {
                            continue;
                        }

                        try {
                            b.addAllowedApplication(p.trim());
                        } catch (PackageManager.NameNotFoundException e) {
                            Log.w(TAG, "Package not found for allowed: " + p, e);
                        } catch (Exception e) {
                            Log.e(TAG, "Error adding allowed app: " + p, e);
                        }
                    }
                }
            }
        }

        try {
            ParcelFileDescriptor pfd = b.establish();
            if (pfd == null) {
                Log.e(TAG, "Failed to establish VPN interface: establish() returned null");
            }
            return pfd;
        } catch (Exception e) {
            Log.e(TAG, "Error establishing VPN interface", e);
            return null;
        }
    }

    /**
     * Brings up pdnsd and tun2socks and hands tun2socks the tun fd. Runs on the
     * background executor. Returns null on success, or a user-facing reason on
     * failure. Once {@code session} is stale the return value is ignored.
     */
    private String startNative(int session, int fd, NativeConfig c) {
        String tunPidPath = getFilesDir() + "/tun2socks.pid";
        String dnsPidPath = getFilesDir() + "/pdnsd.pid";

        // Leftovers from a previous run (our process killed, a crash, a restart) would
        // still hold port 8091 and run on the old fd. Make sure they are gone first.
        Utility.terminatePidFile(tunPidPath, TUN2SOCKS_BINARY, PROCESS_EXIT_GRACE_MS);
        Utility.terminatePidFile(dnsPidPath, PDNSD_BINARY, PROCESS_EXIT_GRACE_MS);

        if (isStale(session)) {
            return null;
        }

        // Start DNS daemon first
        Utility.makePdnsdConf(this, c.dns, c.dnsPort);

        List<String> pdnsd = new ArrayList<>();
        pdnsd.add(getApplicationInfo().nativeLibraryDir + "/" + PDNSD_BINARY);
        pdnsd.add("-c");
        pdnsd.add(getFilesDir() + "/pdnsd.conf");
        int pdnsdResult = Utility.exec(pdnsd);
        if (pdnsdResult != 0) {
            Log.e(TAG, "Failed to start pdnsd, exit code: " + pdnsdResult);
            return getString(R.string.err_vpn_pdnsd);
        }

        if (isStale(session)) {
            abandonNative();
            return null;
        }

        String sockPath = getApplicationInfo().dataDir + "/sock_path";
        File sockFile = new File(sockPath);

        // Drop any socket left behind by a previous run, so that its reappearance is
        // a reliable signal that *this* tun2socks instance has bound it.
        if (sockFile.exists() && !sockFile.delete()) {
            Log.w(TAG, "Failed to delete stale socket file");
        }

        List<String> tun2socks = new ArrayList<>();
        tun2socks.add(getApplicationInfo().nativeLibraryDir + "/" + TUN2SOCKS_BINARY);
        tun2socks.add("--netif-ipaddr");
        tun2socks.add("26.26.26.2");
        tun2socks.add("--netif-netmask");
        tun2socks.add("255.255.255.0");
        tun2socks.add("--socks-server-addr");
        tun2socks.add(String.format(Locale.US, "%s:%d", c.server, c.port));
        // Naming is historical: --socks-server-addr is the proxy address whatever
        // protocol is spoken to it.
        tun2socks.add("--proxy-type");
        tun2socks.add(PROXY_TYPE_HTTP.equalsIgnoreCase(c.proxyType) ? "http" : "socks5");
        tun2socks.add("--tunfd");
        tun2socks.add(Integer.toString(fd));
        tun2socks.add("--tunmtu");
        tun2socks.add("1500");
        tun2socks.add("--loglevel");
        tun2socks.add("3");
        tun2socks.add("--pid");
        tun2socks.add(tunPidPath);
        tun2socks.add("--sock");
        tun2socks.add(sockPath);

        if (!TextUtils.isEmpty(c.user) && c.passwd != null) {
            tun2socks.add("--username");
            tun2socks.add(c.user);
            tun2socks.add("--password");
            tun2socks.add(c.passwd);
        }

        if (c.ipv6) {
            tun2socks.add("--netif-ip6addr");
            tun2socks.add("fdfe:dcba:9876::2");
        }

        tun2socks.add("--dnsgw");
        tun2socks.add("26.26.26.1:8091");

        if (!TextUtils.isEmpty(c.udpgw)) {
            tun2socks.add("--udpgw-remote-server-addr");
            tun2socks.add(c.udpgw);
        }

        if (DEBUG) {
            Log.d(TAG, redactSecrets(tun2socks));
        }

        if (Utility.exec(tun2socks) != 0) {
            Log.e(TAG, "Failed to start tun2socks");
            return getString(R.string.err_vpn_tun2socks);
        }

        // The exec above only waits for the forked parent, so the daemon may not be
        // listening yet. Wait for the socket instead of guessing with fixed delays.
        if (!waitForSocket(session, sockFile, tunPidPath)) {
            if (isStale(session)) {
                abandonNative();
                return null;
            }
            return getString(R.string.err_vpn_tun2socks);
        }

        if (!sendFdWithRetry(session, fd, sockPath)) {
            if (isStale(session)) {
                abandonNative();
                return null;
            }
            return getString(R.string.err_vpn_sendfd);
        }

        if (isStale(session)) {
            abandonNative();
        }
        return null;
    }

    /**
     * Stops processes a stale start brought up. Safe because the executor is single
     * threaded: no newer start can have launched anything yet.
     */
    private void abandonNative() {
        Utility.terminatePidFile(getFilesDir() + "/tun2socks.pid", TUN2SOCKS_BINARY, PROCESS_EXIT_GRACE_MS);
        Utility.terminatePidFile(getFilesDir() + "/pdnsd.pid", PDNSD_BINARY, PROCESS_EXIT_GRACE_MS);
    }

    /**
     * Blocks until tun2socks has created its unix socket, i.e. until it is ready to
     * receive the tun fd. Returns false if it never appears, the daemon died, or the
     * session went stale while waiting.
     */
    private boolean waitForSocket(int session, File sockFile, String pidPath) {
        long deadline = SystemClock.elapsedRealtime() + SOCKET_WAIT_TIMEOUT_MS;
        int tick = 0;

        while (SystemClock.elapsedRealtime() < deadline) {
            if (isStale(session)) {
                return false;
            }

            if (sockFile.exists()) {
                if (DEBUG) {
                    Log.d(TAG, "tun2socks socket ready after " + (tick * SOCKET_POLL_INTERVAL_MS) + "ms");
                }
                return true;
            }

            // Fail fast rather than waiting out the whole timeout when the daemon is
            // already gone (bad proxy address, bad arguments, crash on startup).
            if (tick > 0 && tick % SOCKET_LIVENESS_CHECK_EVERY == 0) {
                Integer pid = Utility.readPidFile(pidPath);
                if (pid != null && !Utility.isProcessAlive(pid)) {
                    Log.e(TAG, "tun2socks exited before creating its socket");
                    return false;
                }
            }

            try {
                Thread.sleep(SOCKET_POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Log.w(TAG, "Interrupted while waiting for tun2socks socket");
                return false;
            }

            tick++;
        }

        Log.e(TAG, "Timed out waiting for tun2socks socket");
        return false;
    }

    private boolean sendFdWithRetry(int session, int fd, String socketPath) {
        for (int attempt = 0; attempt < SENDFD_MAX_RETRIES; attempt++) {
            if (isStale(session)) {
                return false;
            }

            try {
                if (System.sendfd(fd, socketPath) != -1) {
                    if (DEBUG) {
                        Log.d(TAG, "FD sent successfully on attempt " + (attempt + 1));
                    }
                    return true;
                }
            } catch (Exception e) {
                Log.e(TAG, "Error sending FD on attempt " + (attempt + 1), e);
            }

            if (attempt < SENDFD_MAX_RETRIES - 1) {
                try {
                    Thread.sleep(SENDFD_RETRY_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    Log.w(TAG, "sendfd retry interrupted");
                    return false;
                }
            }
        }

        Log.e(TAG, "Failed to send FD after " + SENDFD_MAX_RETRIES + " attempts");
        return false;
    }

    private String redactSecrets(List<String> args) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if ("--password".equals(arg) && i + 1 < args.size()) {
                sb.append(arg).append(" ***");
                i++;
            } else {
                sb.append(arg);
            }

            if (i + 1 < args.size()) {
                sb.append(" ");
            }
        }
        return sb.toString();
    }
}
