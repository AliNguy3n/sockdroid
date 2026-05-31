package net.typeblog.socks.util;

import android.content.SharedPreferences;
import android.util.Log;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static net.typeblog.socks.util.Constants.*;

public class Profile {
    private static final String TAG = Profile.class.getSimpleName();
    private static final ExecutorService WRITE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ProfilePrefWriter");
        t.setDaemon(true);
        return t;
    });

    private final SharedPreferences mPref;
    private final String mName;
    private final String mPrefix;

    Profile(SharedPreferences pref, String name) {
        mPref = pref;
        mName = name;
        mPrefix = prefPrefix(name);
    }

    public String getName() {
        return mName;
    }

    public String getServer() {
        return mPref.getString(key("server"), "127.0.0.1");
    }

    public void setServer(String server) {
        asyncApply(editor -> editor.putString(key("server"), server));
    }

    public int getPort() {
        return mPref.getInt(key("port"), 1080);
    }

    public void setPort(int port) {
        asyncApply(editor -> editor.putInt(key("port"), port));
    }

    public boolean isUserPw() {
        return mPref.getBoolean(key("userpw"), false);
    }

    public void setIsUserpw(boolean is) {
        asyncApply(editor -> editor.putBoolean(key("userpw"), is));
    }

    public String getUsername() {
        return mPref.getString(key("username"), "");
    }

    public void setUsername(String username) {
        asyncApply(editor -> editor.putString(key("username"), username));
    }

    public String getPassword() {
        return mPref.getString(key("password"), "");
    }

    public void setPassword(String password) {
        asyncApply(editor -> editor.putString(key("password"), password));
    }

    public String getRoute() {
        return mPref.getString(key("route"), ROUTE_ALL);
    }

    public void setRoute(String route) {
        asyncApply(editor -> editor.putString(key("route"), route));
    }

    public String getDns() {
        return mPref.getString(key("dns"), "8.8.8.8");
    }

    public void setDns(String dns) {
        asyncApply(editor -> editor.putString(key("dns"), dns));
    }

    public int getDnsPort() {
        return mPref.getInt(key("dns_port"), 53);
    }

    public void setDnsPort(int port) {
        asyncApply(editor -> editor.putInt(key("dns_port"), port));
    }

    public boolean isPerApp() {
        return mPref.getBoolean(key("perapp"), false);
    }

    public void setIsPerApp(boolean is) {
        asyncApply(editor -> editor.putBoolean(key("perapp"), is));
    }

    public boolean isBypassApp() {
        return mPref.getBoolean(key("appbypass"), false);
    }

    public void setIsBypassApp(boolean is) {
        asyncApply(editor -> editor.putBoolean(key("appbypass"), is));
    }

    public String getAppList() {
        return mPref.getString(key("applist"), "");
    }

    public void setAppList(String list) {
        asyncApply(editor -> editor.putString(key("applist"), list));
    }

    public boolean hasIPv6() {
        return mPref.getBoolean(key("ipv6"), false);
    }

    public void setHasIPv6(boolean has) {
        asyncApply(editor -> editor.putBoolean(key("ipv6"), has));
    }

    public boolean hasUDP() {
        return mPref.getBoolean(key("udp"), false);
    }

    public void setHasUDP(boolean has) {
        asyncApply(editor -> editor.putBoolean(key("udp"), has));
    }

    public String getUDPGW() {
        return mPref.getString(key("udpgw"), "127.0.0.1:7300");
    }

    public void setUDPGW(String gw) {
        asyncApply(editor -> editor.putString(key("udpgw"), gw));
    }

    public boolean autoConnect() {
        return mPref.getBoolean(key("auto"), false);
    }

    public void setAutoConnect(boolean auto) {
        asyncApply(editor -> editor.putBoolean(key("auto"), auto));
    }

    void delete() {
        asyncApply(editor -> editor
                .remove(key("server"))
                .remove(key("port"))
                .remove(key("userpw"))
                .remove(key("username"))
                .remove(key("password"))
                .remove(key("route"))
                .remove(key("dns"))
                .remove(key("dns_port"))
                .remove(key("perapp"))
                .remove(key("appbypass"))
                .remove(key("applist"))
                .remove(key("ipv6"))
                .remove(key("udp"))
                .remove(key("udpgw"))
                .remove(key("auto")));
    }

    private void asyncApply(EditorAction action) {
        WRITE_EXECUTOR.execute(() -> {
            try {
                SharedPreferences.Editor editor = mPref.edit();
                action.apply(editor);
                editor.apply();
            } catch (Exception e) {
                Log.e(TAG, "Error writing profile preference", e);
            }
        });
    }

    @FunctionalInterface
    private interface EditorAction {
        void apply(SharedPreferences.Editor editor);
    }

    private String key(String k) {
        return mPrefix + k;
    }

    private static String prefPrefix(String name) {
        return name.replace("_", "__").replace(" ", "_");
    }
}
