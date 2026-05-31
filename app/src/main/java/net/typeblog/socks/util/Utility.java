package net.typeblog.socks.util;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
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
        
        File procDir = new File("/proc/" + pid);
        if (!procDir.exists()) {
            return false;
        }

        // Try to read from /proc/[pid]/status to verify it's actually running
        // Zombie processes will still have a /proc/[pid] directory but stat will show 'Z'
        try {
            File statusFile = new File("/proc/" + pid + "/status");
            if (!statusFile.exists()) {
                return false;
            }
            
            BufferedReader reader = new BufferedReader(new FileReader(statusFile));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("State:")) {
                    reader.close();
                    // State format: "State:    S (sleeping)" or "State:    Z (zombie)"
                    // Check if it's not a zombie (Z) or defunct process
                    return !line.contains("Z") && !line.contains("X");
                }
            }
            reader.close();
        } catch (Exception e) {
            Log.w(TAG, "Error checking process state for PID " + pid, e);
        }
        
        return procDir.exists();
    }

    public static void killPidFile(String filePath) {
        File file = new File(filePath);

        if (!file.exists()) {
            return;
        }

        try {
            Integer pid = readPidFile(filePath);
            if (pid == null) {
                return;
            }

            try {
                Process killProcess = Runtime.getRuntime().exec("kill " + pid);
                killProcess.waitFor();
            } catch (Exception e) {
                Log.w(TAG, "Failed to kill process with PID: " + pid, e);
            }

            if (!file.delete()) {
                Log.w(TAG, "Failed to delete pidfile: " + filePath);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error killing pidfile: " + filePath, e);
        }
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

        Intent i = new Intent(context, SocksVpnService.class)
                .putExtra(INTENT_NAME, profile.getName())
                .putExtra(INTENT_SERVER, profile.getServer())
                .putExtra(INTENT_PORT, profile.getPort())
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

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(i);
        } else {
            context.startService(i);
        }
    }

    public static boolean hasPostNotificationsPermission(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return true;
        }
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }
}
