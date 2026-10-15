package net.typeblog.socks.util;

import android.content.SharedPreferences;
import android.util.Log;

import static net.typeblog.socks.util.Constants.*;

public class Profile {
    private static final String TAG = Profile.class.getSimpleName();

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
        applyEdit(editor -> editor.putString(key("server"), server));
    }

    public int getPort() {
        return mPref.getInt(key("port"), 1080);
    }

    public void setPort(int port) {
        applyEdit(editor -> editor.putInt(key("port"), port));
    }

    public String getProxyType() {
        return mPref.getString(key("proxy_type"), "SOCKS5");
    }

    public void setProxyType(String type) {
        applyEdit(editor -> editor.putString(key("proxy_type"), type));
    }

    public boolean isUserPw() {
        return mPref.getBoolean(key("userpw"), false);
    }

    public void setIsUserpw(boolean is) {
        applyEdit(editor -> editor.putBoolean(key("userpw"), is));
    }

    public String getUsername() {
        return mPref.getString(key("username"), "");
    }

    public void setUsername(String username) {
        applyEdit(editor -> editor.putString(key("username"), username));
    }

    public String getPassword() {
        return mPref.getString(key("password"), "");
    }

    public void setPassword(String password) {
        applyEdit(editor -> editor.putString(key("password"), password));
    }

    public String getRoute() {
        return mPref.getString(key("route"), ROUTE_ALL);
    }

    public void setRoute(String route) {
        applyEdit(editor -> editor.putString(key("route"), route));
    }

    public String getDns() {
        return mPref.getString(key("dns"), "8.8.8.8");
    }

    public void setDns(String dns) {
        applyEdit(editor -> editor.putString(key("dns"), dns));
    }

    public int getDnsPort() {
        return mPref.getInt(key("dns_port"), 53);
    }

    public void setDnsPort(int port) {
        applyEdit(editor -> editor.putInt(key("dns_port"), port));
    }

    public boolean isPerApp() {
        return mPref.getBoolean(key("perapp"), false);
    }

    public void setIsPerApp(boolean is) {
        applyEdit(editor -> editor.putBoolean(key("perapp"), is));
    }

    public boolean isBypassApp() {
        return mPref.getBoolean(key("appbypass"), false);
    }

    public void setIsBypassApp(boolean is) {
        applyEdit(editor -> editor.putBoolean(key("appbypass"), is));
    }

    public String getAppList() {
        return mPref.getString(key("applist"), "");
    }

    public void setAppList(String list) {
        applyEdit(editor -> editor.putString(key("applist"), list));
    }

    public boolean hasIPv6() {
        return mPref.getBoolean(key("ipv6"), false);
    }

    public void setHasIPv6(boolean has) {
        applyEdit(editor -> editor.putBoolean(key("ipv6"), has));
    }

    public boolean hasUDP() {
        return mPref.getBoolean(key("udp"), false);
    }

    public void setHasUDP(boolean has) {
        applyEdit(editor -> editor.putBoolean(key("udp"), has));
    }

    public String getUDPGW() {
        return mPref.getString(key("udpgw"), "127.0.0.1:7300");
    }

    public void setUDPGW(String gw) {
        applyEdit(editor -> editor.putString(key("udpgw"), gw));
    }

    public boolean autoConnect() {
        return mPref.getBoolean(key("auto"), false);
    }

    public void setAutoConnect(boolean auto) {
        applyEdit(editor -> editor.putBoolean(key("auto"), auto));
    }

    void delete() {
        applyEdit(editor -> editor
                .remove(key("server"))
                .remove(key("port"))
                .remove(key("proxy_type"))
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

    // Applied on the calling thread on purpose. SharedPreferences.apply() already
    // updates the in-memory map synchronously and only the disk write is deferred, so
    // this keeps read-your-writes. Pushing the apply() call itself onto another thread
    // broke that: starting the VPN right after editing a field could read stale values.
    private void applyEdit(EditorAction action) {
        try {
            SharedPreferences.Editor editor = mPref.edit();
            action.apply(editor);
            editor.apply();
        } catch (Exception e) {
            Log.e(TAG, "Error writing profile preference", e);
        }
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
