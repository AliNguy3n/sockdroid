package net.typeblog.socks.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.List;

import net.typeblog.socks.R;
import static net.typeblog.socks.util.Constants.*;

public class ProfileManager {

    private final SharedPreferences mPref;
    private final Context mContext;
    private final Object mPrefsLock = new Object();

    public ProfileManager(Context context) {
        this(context, false);
    }

    /**
     * @param fromOtherProcess true when reading from the {@code :vpn} process. The UI
     *     process writes the file, and without MODE_MULTI_PROCESS a long-lived :vpn
     *     process would keep serving the copy it first loaded.
     */
    @SuppressWarnings("deprecation")
    public ProfileManager(Context context, boolean fromOtherProcess) {
        mContext = context;
        mPref = mContext.getSharedPreferences(PREF,
                fromOtherProcess ? Context.MODE_MULTI_PROCESS : Context.MODE_PRIVATE);
    }

    private List<String> getProfileList() {
        synchronized (mPrefsLock) {
            List<String> mProfiles = new ArrayList<>();
            mProfiles.add(mContext.getString(R.string.prof_default));

            String[] profiles = mPref.getString(PREF_PROFILE, "").split("\n");

            for (String p : profiles) {
                if (!TextUtils.isEmpty(p)) {
                    mProfiles.add(p);
                }
            }
            return mProfiles;
        }
    }

    public String[] getProfiles() {
        return getProfileList().toArray(new String[0]);
    }

    public Profile getProfile(String name) {
        synchronized (mPrefsLock) {
            if (!getProfileList().contains(name)) {
                return null;
            } else {
                return new Profile(mPref, name);
            }
        }
    }

    public Profile getDefault() {
        synchronized (mPrefsLock) {
            List<String> profiles = getProfileList();
            return new Profile(mPref, mPref.getString(PREF_LAST_PROFILE, profiles.get(0)));
        }
    }

    public void switchDefault(String name) {
        synchronized (mPrefsLock) {
            if (getProfileList().contains(name)) {
                mPref.edit().putString(PREF_LAST_PROFILE, name).apply();
            }
        }
    }

    public Profile addProfile(String name) {
        synchronized (mPrefsLock) {
            List<String> mProfiles = getProfileList();
            if (mProfiles.contains(name)) {
                return null;
            } else {
                mProfiles.add(name);
                mProfiles.remove(0);
                mPref.edit().putString(PREF_PROFILE, Utility.join(mProfiles, "\n"))
                        .putString(PREF_LAST_PROFILE, name).apply();
                return getDefault();
            }
        }
    }

    public boolean removeProfile(String name) {
        synchronized (mPrefsLock) {
            List<String> mProfiles = getProfileList();
            if (name.equals(mProfiles.get(0)) || !mProfiles.contains(name)) {
                return false;
            }

            new Profile(mPref, name).delete();

            mProfiles.remove(0);
            mProfiles.remove(name);

            mPref.edit().putString(PREF_PROFILE, Utility.join(mProfiles, "\n"))
                    .remove(PREF_LAST_PROFILE).apply();

            return true;
        }
    }
}
