package net.typeblog.socks;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.text.TextUtils;
import android.util.Log;

import net.typeblog.socks.util.Routes;
import net.typeblog.socks.util.Utility;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static net.typeblog.socks.util.Constants.*;
import static net.typeblog.socks.BuildConfig.DEBUG;

public class SocksVpnService extends VpnService {
    class VpnBinder extends IVpnService.Stub {
        @Override
        public boolean isRunning() {
            synchronized (SocksVpnService.this) {
                return mRunning;
            }
        }

        @Override
        public void stop() {
            stopMe();
        }
    }

    private static final String TAG = SocksVpnService.class.getSimpleName();
    private static final int SENDFD_MAX_RETRIES = 5;
    private static final long SENDFD_INITIAL_DELAY_MS = 1000;
    private static final long PROCESS_CHECK_INTERVAL_MS = 10000;

    private ParcelFileDescriptor mInterface;
    private volatile boolean mRunning = false;
    private final IBinder mBinder = new VpnBinder();
    private final ExecutorService mBackgroundExecutor = Executors.newSingleThreadExecutor();
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Runnable mProcessCheckRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (SocksVpnService.this) {
                if (!mRunning) {
                    return;
                }
            }

            if (!areProcessesAlive()) {
                Log.e(TAG, "Native process stopped; stopping VPN");
                stopMe();
                return;
            }

            mMainHandler.postDelayed(this, PROCESS_CHECK_INTERVAL_MS);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {

        if (DEBUG) {
            Log.d(TAG, "starting");
        }

        if (intent == null) {
            return START_STICKY;
        }

        if (mRunning) {
            return START_STICKY;
        }

        final String name = intent.getStringExtra(INTENT_NAME);
        final String server = intent.getStringExtra(INTENT_SERVER);
        final int port = intent.getIntExtra(INTENT_PORT, 1080);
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

        // Validate required parameters
        if (TextUtils.isEmpty(name) || TextUtils.isEmpty(server) || TextUtils.isEmpty(dns)) {
            Log.e(TAG, "Missing required VPN parameters");
            stopSelf();
            return START_NOT_STICKY;
        }

        // Notifications on Oreo and above need a channel
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            String NOTIFICATION_CHANNEL_ID = "net.typeblog.socks";
            NotificationChannel channel = new NotificationChannel(NOTIFICATION_CHANNEL_ID,
                    getString(R.string.channel_name), NotificationManager.IMPORTANCE_NONE);
            NotificationManager notificationManager = getSystemService(NotificationManager.class);
            if (notificationManager == null) {
                Log.e(TAG, "NotificationManager unavailable; stopping VPN");
                stopSelf();
                return START_NOT_STICKY;
            }
            notificationManager.createNotificationChannel(channel);
            builder = new Notification.Builder(this, NOTIFICATION_CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }

        // Create the notification
        int NOTIFICATION_ID = 1;
        int intentFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            intentFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent;
        contentIntent = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), intentFlags);
        Notification notification = builder
                .setContentTitle(getString(R.string.notify_title))
                .setContentText(String.format(getString(R.string.notify_msg), name))
                .setPriority(Notification.PRIORITY_MIN)
                .setSmallIcon(R.drawable.ic_vpn)
                .setContentIntent(contentIntent)
                .build();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        if (!System.isAvailable()) {
            Log.e(TAG, "Native library unavailable; stopping VPN");
            stopMe();
            return START_NOT_STICKY;
        }

        // Create an fd.
        configure(name, route, perApp, appBypass, appList, ipv6);

        if (mInterface == null) {
            stopMe();
            return START_NOT_STICKY;
        }

        if (DEBUG) {
            Log.d(TAG, "fd: " + mInterface.getFd());
        }

        startOnBackground(mInterface.getFd(), server, port, username, passwd, dns, dnsPort, ipv6, udpgw);

        return START_STICKY;
    }

    @Override
    public void onRevoke() {
        super.onRevoke();
        stopMe();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        stopMe();
        mBackgroundExecutor.shutdown();
        try {
            if (!mBackgroundExecutor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                Log.w(TAG, "Executor did not terminate, forcing shutdown");
                mBackgroundExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Log.w(TAG, "Interrupted waiting for executor shutdown", e);
            mBackgroundExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void stopMe() {
        synchronized (this) {
            mRunning = false;
        }
        stopProcessMonitor();
        stopForeground(true);

        Utility.killPidFile(getFilesDir() + "/tun2socks.pid");
        Utility.killPidFile(getFilesDir() + "/pdnsd.pid");

        if (mInterface != null) {
            int fd = -1;
            try {
                fd = mInterface.detachFd();
            } catch (Exception e) {
                Log.w(TAG, "Error detaching FD from ParcelFileDescriptor", e);
                try {
                    mInterface.close();
                } catch (Exception closeEx) {
                    Log.w(TAG, "Error closing ParcelFileDescriptor", closeEx);
                }
            } finally {
                mInterface = null;
            }

            if (fd != -1) {
                try {
                    if (System.isAvailable()) {
                        System.jniclose(fd);
                    } else {
                        Log.w(TAG, "Native library unavailable; skipping jniclose");
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Error closing JNI interface", e);
                }
            }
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

    private void configure(String name, String route, boolean perApp, boolean bypass, String[] apps, boolean ipv6) {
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
            mInterface = b.establish();
            if (mInterface == null) {
                Log.e(TAG, "Failed to establish VPN interface: establish() returned null");
            }
        } catch (Exception e) {
            Log.e(TAG, "Error establishing VPN interface", e);
            mInterface = null;
        }
    }

    private void startOnBackground(int fd, String server, int port, String user, String passwd, String dns, int dnsPort, boolean ipv6, String udpgw) {
        mBackgroundExecutor.execute(() -> startInternal(fd, server, port, user, passwd, dns, dnsPort, ipv6, udpgw));
    }

    private void startInternal(int fd, String server, int port, String user, String passwd, String dns, int dnsPort, boolean ipv6, String udpgw) {
        if (!System.isAvailable()) {
            Log.e(TAG, "Native library unavailable; stopping VPN");
            mMainHandler.post(this::stopMe);
            return;
        }

        try {
            // Start DNS daemon first
            Utility.makePdnsdConf(this, dns, dnsPort);

            List<String> pdnsd = new ArrayList<>();
            pdnsd.add(getApplicationInfo().nativeLibraryDir + "/libpdnsd.so");
            pdnsd.add("-c");
            pdnsd.add(getFilesDir() + "/pdnsd.conf");
            int pdnsdResult = Utility.exec(pdnsd);
            if (pdnsdResult != 0) {
                Log.e(TAG, "Failed to start pdnsd, exit code: " + pdnsdResult);
                mMainHandler.post(this::stopMe);
                return;
            }

            List<String> tun2socks = new ArrayList<>();
            tun2socks.add(getApplicationInfo().nativeLibraryDir + "/libtun2socks.so");
            tun2socks.add("--netif-ipaddr");
            tun2socks.add("26.26.26.2");
            tun2socks.add("--netif-netmask");
            tun2socks.add("255.255.255.0");
            tun2socks.add("--socks-server-addr");
            tun2socks.add(String.format(Locale.US, "%s:%d", server, port));
            tun2socks.add("--tunfd");
            tun2socks.add(Integer.toString(fd));
            tun2socks.add("--tunmtu");
            tun2socks.add("1500");
            tun2socks.add("--loglevel");
            tun2socks.add("3");
            tun2socks.add("--pid");
            tun2socks.add(getFilesDir() + "/tun2socks.pid");
            tun2socks.add("--sock");
            tun2socks.add(getApplicationInfo().dataDir + "/sock_path");

            if (!TextUtils.isEmpty(user) && passwd != null) {
                tun2socks.add("--username");
                tun2socks.add(user);
                tun2socks.add("--password");
                tun2socks.add(passwd);
            }

            if (ipv6) {
                tun2socks.add("--netif-ip6addr");
                tun2socks.add("fdfe:dcba:9876::2");
            }

            tun2socks.add("--dnsgw");
            tun2socks.add("26.26.26.1:8091");

            if (!TextUtils.isEmpty(udpgw)) {
                tun2socks.add("--udpgw-remote-server-addr");
                tun2socks.add(udpgw);
            }

            if (DEBUG) {
                Log.d(TAG, redactSecrets(tun2socks));
            }

            if (Utility.exec(tun2socks) != 0) {
                Log.e(TAG, "Failed to start tun2socks");
                mMainHandler.post(this::stopMe);
                return;
            }

            // Send FD from background thread
            String sockPath = getApplicationInfo().dataDir + "/sock_path";
            sendFdWithRetry(fd, sockPath);
        } catch (Exception e) {
            Log.e(TAG, "Error during VPN initialization", e);
            mMainHandler.post(this::stopMe);
        }
    }

    private void sendFdWithRetry(int fd, String socketPath) {
        for (int attempt = 0; attempt < SENDFD_MAX_RETRIES; attempt++) {
            try {
                if (System.sendfd(fd, socketPath) != -1) {
                    if (DEBUG) {
                        Log.d(TAG, "FD sent successfully on attempt " + (attempt + 1));
                    }
                    mMainHandler.post(() -> {
                        synchronized (SocksVpnService.this) {
                            mRunning = true;
                        }
                        startProcessMonitor();
                    });
                    return;
                }

                if (attempt < SENDFD_MAX_RETRIES - 1) {
                    long delayMs = SENDFD_INITIAL_DELAY_MS * (attempt + 1);
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        Log.w(TAG, "sendfd retry interrupted");
                        return;
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "Error sending FD on attempt " + (attempt + 1), e);
            }
        }

        // All retries failed
        Log.e(TAG, "Failed to send FD after " + SENDFD_MAX_RETRIES + " attempts");
        mMainHandler.post(this::stopMe);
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
