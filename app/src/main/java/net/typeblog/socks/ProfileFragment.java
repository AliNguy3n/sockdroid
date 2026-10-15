package net.typeblog.socks;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MenuInflater;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.Toast;

import androidx.preference.CheckBoxPreference;
import androidx.preference.EditTextPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.ListPreference;

import net.typeblog.socks.util.Profile;
import net.typeblog.socks.util.ProfileManager;
import net.typeblog.socks.util.Utility;

import java.lang.ref.WeakReference;
import java.util.Locale;

import static net.typeblog.socks.util.Constants.*;

public class ProfileFragment extends PreferenceFragmentCompat implements Preference.OnPreferenceClickListener, Preference.OnPreferenceChangeListener,
        CompoundButton.OnCheckedChangeListener {
    private static final int REQ_POST_NOTIFICATIONS = 100;
    private static final int REQ_VPN_PREPARE = 101;
    private static final long STATE_UPDATE_INTERVAL_MS = 1000;
    // checkState() disables the switch until the state is known. Resolve that quickly on
    // the first tick so the switch is not dead to the touch right after the app opens;
    // steady-state polling stays at STATE_UPDATE_INTERVAL_MS.
    private static final long STATE_FIRST_UPDATE_DELAY_MS = 150;
    // A start/stop that never reports back must not leave the switch disabled forever.
    private static final long PENDING_STATE_TIMEOUT_MS = 20000;
    private static final String PROXY_TYPE_HTTP = "HTTP";
    private static final int DEFAULT_PORT_HTTP = 8080;
    private static final int DEFAULT_PORT_SOCKS5 = 1080;

    private ProfileManager mManager;
    private Profile mProfile;

    private WeakReference<Switch> mSwitchRef;
    private Handler mStateHandler;
    private SafeStateUpdateRunnable mStateRunnable;
    private boolean mRunning = false;
    private boolean mStarting = false, mStopping = false;
    private long mPendingSince = 0;
    private boolean mBound = false;
    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName p1, IBinder binder) {
            mBinder = IVpnService.Stub.asInterface(binder);

            try {
                mRunning = mBinder.isRunning();
            } catch (Exception e) {
                android.util.Log.e("ProfileFragment", "Error checking VPN running state", e);
            }

            if (mRunning) {
                updateState();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName p1) {
            // Only called when the :vpn process dies. The binding itself stays
            // registered and the system reconnects it, so mBound must stay true or the
            // connection is never unbound (leak) and checkState() binds a second time.
            mBinder = null;
        }
    };

    private IVpnService mBinder;

    private ListPreference mPrefProfile, mPrefRoutes, mPrefProxyType;
    private EditTextPreference mPrefServer, mPrefPort, mPrefUsername, mPrefPassword,
            mPrefDns, mPrefDnsPort, mPrefAppList, mPrefUDPGW;
    private CheckBoxPreference mPrefUserpw, mPrefPerApp, mPrefAppBypass, mPrefIPv6, mPrefUDP, mPrefAuto;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        addPreferencesFromResource(R.xml.settings);
        mManager = new ProfileManager(requireActivity().getApplicationContext());
        initPreferences();
        reload();
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHasOptionsMenu(true);
        mStateHandler = new Handler(Looper.getMainLooper());
    }

    @Override
    public void onCreateOptionsMenu(Menu menu, MenuInflater inflater) {
        super.onCreateOptionsMenu(menu, inflater);
        inflater.inflate(R.menu.main, menu);

        MenuItem s = menu.findItem(R.id.switch_main);
        View actionView = s != null ? s.getActionView() : null;
        if (actionView == null) {
            return;
        }

        Switch switchBtn = actionView.findViewById(R.id.switch_action_button);
        mSwitchRef = new WeakReference<>(switchBtn);
        switchBtn.setOnCheckedChangeListener(this);

        checkState();
        // The menu may be created after onResume, in which case polling is already
        // running; restarting it here is harmless and covers the reverse order too.
        startStatePolling();
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.prof_add) {
            addProfile();
            return true;
        } else if (id == R.id.prof_del) {
            removeProfile();
            return true;
        } else {
            return super.onOptionsItemSelected(item);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        startStatePolling();

        // Refresh right away when the binder is still live, so returning to the app
        // does not show a stale switch for a whole poll interval.
        if (mBinder != null) {
            updateState();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        stopStatePolling();
    }

    // Each start creates a fresh runnable: the cancelled flag is per-instance, so a
    // pause can never permanently kill polling for the rest of the fragment's life.
    private void startStatePolling() {
        if (mStateHandler == null) {
            return;
        }

        stopStatePolling();
        mStateRunnable = new SafeStateUpdateRunnable();
        mStateHandler.postDelayed(mStateRunnable, STATE_FIRST_UPDATE_DELAY_MS);
    }

    private void stopStatePolling() {
        if (mStateRunnable == null) {
            return;
        }

        if (mStateHandler != null) {
            mStateHandler.removeCallbacks(mStateRunnable);
        }
        // Guards against an instance already dispatched to the looper.
        mStateRunnable.cancel();
        mStateRunnable = null;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        stopStatePolling();
        mStateHandler = null;
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        stopStatePolling();

        if (mBound) {
            try {
                requireActivity().unbindService(mConnection);
            } catch (Exception e) {
                android.util.Log.w("ProfileFragment", "Error unbinding service", e);
            } finally {
                mBound = false;
                mBinder = null;
            }
        }

        mSwitchRef = null;
    }

    private class SafeStateUpdateRunnable implements Runnable {
        private volatile boolean cancelled = false;

        @Override
        public void run() {
            if (cancelled || isDetached()) {
                return;
            }

            // The switch only exists once the options menu has been created; keep
            // polling until then instead of stopping for good.
            if (getSwitch() != null) {
                updateState();
            }

            if (mStateHandler != null && !cancelled) {
                mStateHandler.postDelayed(this, STATE_UPDATE_INTERVAL_MS);
            }
        }

        void cancel() {
            cancelled = true;
        }
    }

    @Override
    public boolean onPreferenceClick(Preference p) {
        // TODO: Implement this method
        return false;
    }

    @Override
    public boolean onPreferenceChange(Preference p, Object newValue) {
        if (p == mPrefProfile) {
            String name = newValue.toString();
            mProfile = mManager.getProfile(name);
            mManager.switchDefault(name);
            reload();
            return true;
        } else if (p == mPrefProxyType) {
            String newType = newValue.toString();
            // Read the outgoing type first: it tells us which default was in effect, so
            // a port the user chose themselves is never silently replaced.
            int previousDefaultPort = defaultPortFor(mProfile.getProxyType());

            mProfile.setProxyType(newType);
            resetListN(mPrefProxyType, newValue);

            if (mProfile.getPort() == previousDefaultPort) {
                int port = defaultPortFor(newType);
                mProfile.setPort(port);
                mPrefPort.setText(String.valueOf(port));
                resetTextN(mPrefPort, String.valueOf(port));
            }
            return true;
        } else if (p == mPrefServer) {
            String server = newValue.toString().trim();
            if (!isValidHost(server)) {
                showToast(getString(R.string.err_invalid_server));
                return false;
            }
            mProfile.setServer(server);
            resetTextN(mPrefServer, newValue);
            return true;
        } else if (p == mPrefPort) {
            if (TextUtils.isEmpty(newValue.toString()))
                return false;

            Integer port = parsePort(newValue.toString());
            if (port == null) {
                showToast(getString(R.string.err_invalid_port));
                return false;
            }
            mProfile.setPort(port);
            resetTextN(mPrefPort, newValue);
            return true;
        } else if (p == mPrefUserpw) {
            mProfile.setIsUserpw(Boolean.parseBoolean(newValue.toString()));
            return true;
        } else if (p == mPrefUsername) {
            mProfile.setUsername(newValue.toString());
            resetTextN(mPrefUsername, newValue);
            return true;
        } else if (p == mPrefPassword) {
            mProfile.setPassword(newValue.toString());
            resetTextN(mPrefPassword, newValue);
            return true;
        } else if (p == mPrefRoutes) {
            mProfile.setRoute(newValue.toString());
            resetListN(mPrefRoutes, newValue);
            return true;
        } else if (p == mPrefDns) {
            String dns = newValue.toString().trim();
            if (!isValidHost(dns)) {
                showToast(getString(R.string.err_invalid_dns));
                return false;
            }
            mProfile.setDns(dns);
            resetTextN(mPrefDns, newValue);
            return true;
        } else if (p == mPrefDnsPort) {
            if (TextUtils.isEmpty(newValue.toString()))
                return false;

            Integer port = parsePort(newValue.toString());
            if (port == null) {
                showToast(getString(R.string.err_invalid_port));
                return false;
            }
            mProfile.setDnsPort(port);
            resetTextN(mPrefDnsPort, newValue);
            return true;
        } else if (p == mPrefPerApp) {
            mProfile.setIsPerApp(Boolean.parseBoolean(newValue.toString()));
            return true;
        } else if (p == mPrefAppBypass) {
            mProfile.setIsBypassApp(Boolean.parseBoolean(newValue.toString()));
            return true;
        } else if (p == mPrefAppList) {
            mProfile.setAppList(newValue.toString());
            return true;
        } else if (p == mPrefIPv6) {
            mProfile.setHasIPv6(Boolean.parseBoolean(newValue.toString()));
            return true;
        } else if (p == mPrefUDP) {
            mProfile.setHasUDP(Boolean.parseBoolean(newValue.toString()));
            return true;
        } else if (p == mPrefUDPGW) {
            String gw = newValue.toString().trim();
            if (!TextUtils.isEmpty(gw) && !isValidHostPort(gw)) {
                showToast(getString(R.string.err_invalid_udpgw));
                return false;
            }
            mProfile.setUDPGW(gw);
            resetTextN(mPrefUDPGW, newValue);
            return true;
        } else if (p == mPrefAuto) {
            mProfile.setAutoConnect(Boolean.parseBoolean(newValue.toString()));
            return true;
        } else {
            return false;
        }
    }

    private static int defaultPortFor(String proxyType) {
        return PROXY_TYPE_HTTP.equals(proxyType) ? DEFAULT_PORT_HTTP : DEFAULT_PORT_SOCKS5;
    }

    private Integer parsePort(String value) {
        try {
            int port = Integer.parseInt(value.trim());
            if (port < 1 || port > 65535) {
                return null;
            }
            return port;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean isValidHost(String host) {
        if (TextUtils.isEmpty(host)) {
            return false;
        }

        if (host.contains(" ") || host.contains("/")) {
            return false;
        }

        return true;
    }

    private boolean isValidHostPort(String value) {
        String host;
        String portPart;

        if (value.startsWith("[")) {
            int end = value.indexOf("]:");
            if (end <= 0) {
                return false;
            }
            host = value.substring(1, end);
            portPart = value.substring(end + 2);
        } else {
            int idx = value.lastIndexOf(":");
            if (idx <= 0) {
                return false;
            }
            host = value.substring(0, idx);
            portPart = value.substring(idx + 1);
        }

        return isValidHost(host) && parsePort(portPart) != null;
    }

    private void showToast(String message) {
        Toast.makeText(requireActivity(), message, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onCheckedChanged(CompoundButton p1, boolean checked) {
        if (checked) {
            startVpn();
        } else {
            stopVpn();
        }
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode != REQ_VPN_PREPARE) {
            return;
        }

        if (resultCode == Activity.RESULT_OK) {
            startPreparedVpn();
        } else {
            // Consent dialog dismissed: nothing is starting, so release the switch now
            // instead of leaving it disabled until the pending-state timeout.
            mStarting = false;
            setSwitchChecked(false);
            Switch switchBtn = getSwitch();
            if (switchBtn != null) {
                switchBtn.setEnabled(true);
            }
        }
    }

    private void startPreparedVpn() {
        Utility.startVpn(requireActivity(), mProfile);
        checkState();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startVpn();
            } else {
                showToast(getString(R.string.err_post_notifications));
                setSwitchChecked(false);
            }
            return;
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    private void initPreferences() {
        mPrefProfile = (ListPreference) findPreference(PREF_PROFILE);
        mPrefServer = (EditTextPreference) findPreference(PREF_SERVER_IP);
        mPrefPort = (EditTextPreference) findPreference(PREF_SERVER_PORT);
        mPrefProxyType = (ListPreference) findPreference("proxy_type");
        mPrefUserpw = (CheckBoxPreference) findPreference(PREF_AUTH_USERPW);
        mPrefUsername = (EditTextPreference) findPreference(PREF_AUTH_USERNAME);
        mPrefPassword = (EditTextPreference) findPreference(PREF_AUTH_PASSWORD);
        mPrefRoutes = (ListPreference) findPreference(PREF_ADV_ROUTE);
        mPrefDns = (EditTextPreference) findPreference(PREF_ADV_DNS);
        mPrefDnsPort = (EditTextPreference) findPreference(PREF_ADV_DNS_PORT);
        mPrefPerApp = (CheckBoxPreference) findPreference(PREF_ADV_PER_APP);
        mPrefAppBypass = (CheckBoxPreference) findPreference(PREF_ADV_APP_BYPASS);
        mPrefAppList = (EditTextPreference) findPreference(PREF_ADV_APP_LIST);
        mPrefIPv6 = (CheckBoxPreference) findPreference(PREF_IPV6_PROXY);
        mPrefUDP = (CheckBoxPreference) findPreference(PREF_UDP_PROXY);
        mPrefUDPGW = (EditTextPreference) findPreference(PREF_UDP_GW);
        mPrefAuto = (CheckBoxPreference) findPreference(PREF_ADV_AUTO_CONNECT);

        mPrefProfile.setOnPreferenceChangeListener(this);
        mPrefServer.setOnPreferenceChangeListener(this);
        mPrefPort.setOnPreferenceChangeListener(this);
        mPrefProxyType.setOnPreferenceChangeListener(this);
        mPrefUserpw.setOnPreferenceChangeListener(this);
        mPrefUsername.setOnPreferenceChangeListener(this);
        mPrefPassword.setOnPreferenceChangeListener(this);
        mPrefRoutes.setOnPreferenceChangeListener(this);
        mPrefDns.setOnPreferenceChangeListener(this);
        mPrefDnsPort.setOnPreferenceChangeListener(this);
        mPrefPerApp.setOnPreferenceChangeListener(this);
        mPrefAppBypass.setOnPreferenceChangeListener(this);
        mPrefAppList.setOnPreferenceChangeListener(this);
        mPrefIPv6.setOnPreferenceChangeListener(this);
        mPrefUDP.setOnPreferenceChangeListener(this);
        mPrefUDPGW.setOnPreferenceChangeListener(this);
        mPrefAuto.setOnPreferenceChangeListener(this);
    }

    private void reload() {
        if (mProfile == null) {
            mProfile = mManager.getDefault();
        }

        mPrefProfile.setEntries(mManager.getProfiles());
        mPrefProfile.setEntryValues(mManager.getProfiles());
        mPrefProfile.setValue(mProfile.getName());
        mPrefRoutes.setValue(mProfile.getRoute());
        resetList(mPrefProfile, mPrefRoutes);

        String proxyType = mProfile.getProxyType();
        mPrefProxyType.setValue(proxyType);
        mPrefProxyType.setSummary(proxyType);

        mPrefUserpw.setChecked(mProfile.isUserPw());
        mPrefPerApp.setChecked(mProfile.isPerApp());
        mPrefAppBypass.setChecked(mProfile.isBypassApp());
        mPrefIPv6.setChecked(mProfile.hasIPv6());
        mPrefUDP.setChecked(mProfile.hasUDP());
        mPrefAuto.setChecked(mProfile.autoConnect());

        mPrefServer.setText(mProfile.getServer());
        mPrefPort.setText(String.valueOf(mProfile.getPort()));
        mPrefUsername.setText(mProfile.getUsername());
        mPrefPassword.setText(mProfile.getPassword());
        mPrefDns.setText(mProfile.getDns());
        mPrefDnsPort.setText(String.valueOf(mProfile.getDnsPort()));
        mPrefUDPGW.setText(mProfile.getUDPGW());
        resetText(mPrefServer, mPrefPort, mPrefUsername, mPrefPassword, mPrefDns, mPrefDnsPort, mPrefUDPGW);

        mPrefAppList.setText(mProfile.getAppList());
    }

    private void resetList(ListPreference... pref) {
        for (ListPreference p : pref)
            p.setSummary(p.getEntry());
    }

    private void resetListN(ListPreference pref, Object newValue) {
        pref.setSummary(newValue.toString());
    }

    private void resetText(EditTextPreference... pref) {
        for (EditTextPreference p : pref) {
            String text = p.getText();
            if (text != null) {
                p.setSummary(text);
            } else {
                p.setSummary("");
            }
        }
    }

    private void resetTextN(EditTextPreference pref, Object newValue) {
        String text = newValue.toString();
        pref.setSummary(text);
    }

    private void addProfile() {
        final EditText e = new EditText(requireActivity());
        e.setSingleLine(true);

        new AlertDialog.Builder(requireActivity())
                .setTitle(R.string.prof_add)
                .setView(e)
                .setPositiveButton(android.R.string.ok, (d, which) -> {
                    String name = e.getText().toString().trim();

                    if (!TextUtils.isEmpty(name)) {
                        Profile p = mManager.addProfile(name);

                        if (p != null) {
                            mProfile = p;
                            reload();
                            return;
                        }
                    }

                    Toast.makeText(requireActivity(),
                            String.format(getString(R.string.err_add_prof), name),
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(android.R.string.cancel, (d, which) -> {

                })
                .create().show();
    }

    private void removeProfile() {
        new AlertDialog.Builder(requireActivity())
                .setTitle(R.string.prof_del)
                .setMessage(String.format(getString(R.string.prof_del_confirm), mProfile.getName()))
                .setPositiveButton(android.R.string.ok, (d, which) -> {
                    if (!mManager.removeProfile(mProfile.getName())) {
                        Toast.makeText(requireActivity(),
                                getString(R.string.err_del_prof, mProfile.getName()),
                                Toast.LENGTH_SHORT).show();
                    } else {
                        mProfile = mManager.getDefault();
                        reload();
                    }
                })
                .setNegativeButton(android.R.string.cancel, (d, which) -> {

                })
                .create().show();
    }

    private Switch getSwitch() {
        return mSwitchRef == null ? null : mSwitchRef.get();
    }

    private void checkState() {
        mRunning = false;

        // Disabled only until the next poll re-evaluates the real state; binding must
        // happen regardless of whether the switch view exists yet.
        Switch switchBtn = getSwitch();
        if (switchBtn != null) {
            switchBtn.setEnabled(false);
            switchBtn.setOnCheckedChangeListener(null);
        }

        if (mBinder == null && !mBound) {
            try {
                Activity activity = requireActivity();
                if (activity != null) {
                    try {
                        mBound = activity.bindService(new Intent(activity, SocksVpnService.class), mConnection, 0);
                    } catch (Exception e) {
                        android.util.Log.e("ProfileFragment", "Error binding to VPN service", e);
                        mBound = false;
                    }
                }
            } catch (IllegalStateException e) {
                // Fragment not attached to activity
            }
        }
    }

    private void updateState() {
        if (mBinder == null) {
            mRunning = false;
        } else {
            try {
                mRunning = mBinder.isRunning();
            } catch (android.os.RemoteException e) {
                android.util.Log.w("ProfileFragment", "Error checking running state", e);
                mRunning = false;
            } catch (Exception e) {
                android.util.Log.e("ProfileFragment", "Unexpected error checking running state", e);
                mRunning = false;
            }
        }

        Switch switchBtn = getSwitch();
        if (switchBtn == null) {
            return;
        }

        // A start or stop that never completes (native process failed to come up,
        // service killed) must not keep the switch disabled indefinitely.
        if ((mStarting || mStopping)
                && SystemClock.elapsedRealtime() - mPendingSince > PENDING_STATE_TIMEOUT_MS) {
            mStarting = false;
            mStopping = false;
        }

        // Detach first: setChecked() would otherwise fire onCheckedChanged and make the
        // poll itself request a start or stop whenever the state changed on its own.
        switchBtn.setOnCheckedChangeListener(null);
        switchBtn.setChecked(mRunning);

        if ((!mStarting && !mStopping) || (mStarting && mRunning) || (mStopping && !mRunning)) {
            switchBtn.setEnabled(true);
        }

        if (mStarting && mRunning) {
            mStarting = false;
        }

        if (mStopping && !mRunning) {
            mStopping = false;
        }

        switchBtn.setOnCheckedChangeListener(ProfileFragment.this);
    }

    private void startVpn() {
        mStarting = true;
        mPendingSince = SystemClock.elapsedRealtime();
        try {
            Activity activity = requireActivity();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && !Utility.hasPostNotificationsPermission(activity)) {
                mStarting = false;
                setSwitchChecked(false);
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
                return;
            }
            Intent i = VpnService.prepare(activity);

            if (i != null) {
                startActivityForResult(i, REQ_VPN_PREPARE);
            } else {
                startPreparedVpn();
            }
        } catch (IllegalStateException e) {
            mStarting = false;
        }
    }

    private void setSwitchChecked(boolean checked) {
        Switch switchBtn = getSwitch();
        if (switchBtn == null) {
            return;
        }
        switchBtn.setOnCheckedChangeListener(null);
        switchBtn.setChecked(checked);
        switchBtn.setOnCheckedChangeListener(ProfileFragment.this);
    }

    private void stopVpn() {
        if (mBinder == null)
            return;

        mStopping = true;
        mPendingSince = SystemClock.elapsedRealtime();

        try {
            mBinder.stop();
        } catch (android.os.RemoteException e) {
            android.util.Log.w("ProfileFragment", "Error stopping VPN service", e);
        } catch (Exception e) {
            android.util.Log.e("ProfileFragment", "Unexpected error stopping VPN", e);
        }

        mBinder = null;

        if (mBound) {
            try {
                Activity activity = getActivity();
                if (activity != null) {
                    try {
                        activity.unbindService(mConnection);
                    } catch (Exception e) {
                        android.util.Log.w("ProfileFragment", "Error unbinding service", e);
                    }
                }
            } catch (Exception e) {
                // Activity might not be available
            }
            mBound = false;
        }
        checkState();
    }
}
