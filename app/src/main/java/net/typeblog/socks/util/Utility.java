package net.typeblog.socks.util;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import net.typeblog.socks.R;
import net.typeblog.socks.SocksVpnService;
import static net.typeblog.socks.util.Constants.*;

public class Utility {
    private static final String TAG = Utility.class.getSimpleName();

    public static int exec(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(cmd);

            return p.waitFor();
        } catch (Exception e) {
            return -1;
        }
    }

    public static int exec(List<String> args) {
        Process p = null;
        try {
            p = new ProcessBuilder(args)
                    .redirectErrorStream(true)
                    .start();

            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[1024];
                while (in.read(buf) != -1) {
                    // Drain output to avoid blocking on full buffers.
                }
            }

            return p.waitFor();
        } catch (Exception e) {
            Log.e(TAG, "Error executing process", e);
            // Ensure process is properly destroyed on exception
            if (p != null) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        p.destroyForcibly();
                        p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                    } else {
                        p.destroy();
                        p.waitFor();
                    }
                } catch (Exception destroyException) {
                    Log.w(TAG, "Failed to destroy process on exception", destroyException);
                }
            }
            return -1;
        }
    }

    public static int exec(String... args) {
        return exec(Arrays.asList(args));
    }

    public static Integer readPidFile(String filePath) {
        File file = new File(filePath);

        if (!file.exists()) {
            return null;
        }

        try {
            String pidContent = readFileAsString(file);
            return Integer.parseInt(pidContent.trim().replace("\n", ""));
        } catch (NumberFormatException e) {
            Log.w(TAG, "Invalid PID in pidfile: " + filePath, e);
        } catch (Exception e) {
            Log.e(TAG, "Error reading pidfile: " + filePath, e);
        }

        return null;
    }

    public static boolean isProcessAlive(int pid) {
        if (pid <= 0) {
            return false;
        }

        // Zombies keep their /proc entry, so the State line is what tells us the
        // process is really gone. Format: "State:	S (sleeping)".
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/" + pid + "/status"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("State:")) {
                    String state = line.substring("State:".length()).trim();
                    return !state.isEmpty() && state.charAt(0) != 'Z' && state.charAt(0) != 'X';
                }
            }
            return true;
        } catch (FileNotFoundException e) {
            return false;
        } catch (IOException e) {
            Log.w(TAG, "Error checking process state for PID " + pid, e);
            return new File("/proc/" + pid).exists();
        }
    }

    /**
     * True if {@code pid} is running {@code binaryName}. Guards every signal we send: a
     * pidfile can outlive its process (crash, reboot, restore) and the PID be reused.
     */
    private static boolean isOurProcess(int pid, String binaryName) {
        try (FileInputStream in = new FileInputStream("/proc/" + pid + "/cmdline")) {
            byte[] buf = new byte[512];
            int len = in.read(buf);
            if (len <= 0) {
                return false;
            }
            // argv is NUL separated; argv[0] is the path we exec'd.
            int end = 0;
            while (end < len && buf[end] != 0) {
                end++;
            }
            return new String(buf, 0, end, StandardCharsets.UTF_8).endsWith(binaryName);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean sendSignal(int pid, int signal) {
        try {
            Os.kill(pid, signal);
            return true;
        } catch (ErrnoException e) {
            // ESRCH: already gone, which is what we wanted.
            if (e.errno != OsConstants.ESRCH) {
                Log.w(TAG, "kill(" + pid + ", " + signal + ") failed", e);
            }
            return false;
        }
    }

    /**
     * Asks the process in {@code pidPath} to exit and returns immediately; safe on the
     * main thread. The pidfile is kept so that {@link #terminatePidFile} can still find
     * a process that is slow to exit before the next start.
     */
    public static void signalPidFile(String pidPath, String binaryName) {
        Integer pid = readPidFile(pidPath);
        if (pid != null && isOurProcess(pid, binaryName)) {
            sendSignal(pid, OsConstants.SIGTERM);
        }
    }

    /**
     * Stops the process in {@code pidPath} and waits until it is gone, escalating to
     * SIGKILL after {@code graceMs}. Blocks: call from a background thread only. Used
     * before a (re)start, where a survivor would still hold port 8091 or the socket.
     */
    public static void terminatePidFile(String pidPath, String binaryName, long graceMs) {
        Integer pid = readPidFile(pidPath);
        if (pid != null && isOurProcess(pid, binaryName)) {
            if (sendSignal(pid, OsConstants.SIGTERM) && !waitForExit(pid, graceMs)) {
                Log.w(TAG, binaryName + " (" + pid + ") ignored SIGTERM; killing");
                sendSignal(pid, OsConstants.SIGKILL);
                waitForExit(pid, graceMs);
            }
        }

        File file = new File(pidPath);
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Failed to delete pidfile: " + pidPath);
        }
    }

    private static boolean waitForExit(int pid, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (isProcessAlive(pid)) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return !isProcessAlive(pid);
            }
        }
        return true;
    }

    private static String readFileAsString(File file) throws Exception {
        try (FileInputStream fis = new FileInputStream(file);
             InputStreamReader isr = new InputStreamReader(fis, StandardCharsets.UTF_8);
             BufferedReader reader = new BufferedReader(isr)) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            return sb.toString();
        }
    }

    public static String join(List<String> list, String separator) {
        if (list.isEmpty()) return "";

        StringBuilder ret = new StringBuilder();

        for (String s : list) {
            ret.append(s).append(separator);
        }

        return ret.substring(0, ret.length() - separator.length());
    }

    public static void makePdnsdConf(Context context, String dns, int port) {
        String conf = context.getString(R.string.pdnsd_conf)
                .replace("{DIR}", context.getFilesDir().toString())
                .replace("{IP}", dns)
                .replace("{PORT}", Integer.toString(port));

        File configFile = new File(context.getFilesDir(), "pdnsd.conf");

        if (configFile.exists()) {
            if (!configFile.delete()) {
                Log.w(TAG, "Failed to delete existing pdnsd.conf");
            }
        }

        try (OutputStream out = new FileOutputStream(configFile)) {
            out.write(conf.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception e) {
            Log.e(TAG, "Failed to write pdnsd.conf", e);
        }

        File cacheFile = new File(context.getFilesDir(), "pdnsd.cache");

        if (!cacheFile.exists()) {
            try {
                if (!cacheFile.createNewFile()) {
                    Log.w(TAG, "Failed to create pdnsd.cache");
                }
            } catch (Exception e) {
                Log.e(TAG, "Failed to create pdnsd.cache", e);
            }
        }
    }

    public static void startVpn(Context context, Profile profile) {
        if (!hasPostNotificationsPermission(context)) {
            Log.w(TAG, "POST_NOTIFICATIONS not granted; skipping VPN start");
            return;
        }

        Intent i = buildVpnIntent(context, profile);

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(i);
        } else {
            context.startService(i);
        }
    }

    /**
     * The single place a {@link Profile} is marshalled into the service's extras. Also
     * used by the service itself when it is started without them (sticky restart,
     * always-on VPN), so both paths always agree on the configuration.
     */
    public static Intent buildVpnIntent(Context context, Profile profile) {
        Intent i = new Intent(context, SocksVpnService.class)
                .putExtra(INTENT_NAME, profile.getName())
                .putExtra(INTENT_SERVER, profile.getServer())
                .putExtra(INTENT_PORT, profile.getPort())
                .putExtra(INTENT_PROXY_TYPE, profile.getProxyType())
                .putExtra(INTENT_ROUTE, profile.getRoute())
                .putExtra(INTENT_DNS, profile.getDns())
                .putExtra(INTENT_DNS_PORT, profile.getDnsPort())
                .putExtra(INTENT_PER_APP, profile.isPerApp())
                .putExtra(INTENT_IPV6_PROXY, profile.hasIPv6());

        if (profile.isUserPw()) {
            i.putExtra(INTENT_USERNAME, profile.getUsername())
                    .putExtra(INTENT_PASSWORD, profile.getPassword());
        }

        if (profile.isPerApp()) {
            i.putExtra(INTENT_APP_BYPASS, profile.isBypassApp())
                    .putExtra(INTENT_APP_LIST, profile.getAppList().split("\n"));
        }

        if (profile.hasUDP()) {
            i.putExtra(INTENT_UDP_GW, profile.getUDPGW());
        }

        return i;
    }

    public static boolean hasPostNotificationsPermission(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return true;
        }
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }
}
