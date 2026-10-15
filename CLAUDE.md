# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project

SocksDroid — an Android SOCKS5 client that uses `VpnService` to route device traffic through a proxy, implemented on top of badvpn's `tun2socks` plus `pdnsd`. A modernized fork of PeterCxy/SocksDroid; upstream is described as maintenance-only (bug fixes / compatibility), but this checkout carries in-progress feature work (see "In-progress work").

## Build

```bash
./gradlew assembleDebug          # build APK (runs ndk-build for the native modules)
./gradlew installDebug           # build + install on a connected device
./gradlew lint                   # Android Lint (no custom lint config in repo)
./gradlew clean
```

Requires `local.properties` with `sdk.dir` and `ndk.dir` (ndk-build, not CMake, is what Gradle drives — see `externalNativeBuild { ndkBuild { path "src/main/jni/Android.mk" } }`).

There are **no unit or instrumentation tests** — `app/src/` contains only `main/`. Don't invent a test command; verify changes by building and running on a device/emulator.

The `badvpn/**/CMakeLists.txt` files are upstream badvpn build files. They are kept in sync by hand for reference/standalone builds but Gradle never invokes them; **`app/src/main/jni/Android.mk` is the file that actually matters** — a new native source must be added there.

## Architecture

### Two processes, one AIDL interface

- UI process: `MainActivity` hosts `ProfileFragment` (a `PreferenceFragmentCompat` over `res/xml/settings.xml`).
- `:vpn` process (declared in the manifest): `SocksVpnService extends VpnService`.
- They communicate over `IVpnService.aidl` (`isRunning()` / `stop()`). The fragment binds to the service and polls `isRunning()` every second to drive the toolbar switch — there is no push/callback channel.
- `BootReceiver` starts the default profile on boot when auto-connect is set.

### Native binaries are launched as processes, not linked as JNI

This is the central non-obvious design point:

- `Android.mk` builds `tun2socks` and `pdnsd` with `BUILD_EXECUTABLE`, and only `system` (`system.cpp` + `libancillary`) with `BUILD_SHARED_LIBRARY`.
- The executables ship in `app/src/main/jniLibs/<abi>/` renamed to `libtun2socks.so` / `libpdnsd.so` (these prebuilts are committed to git). Android extracts anything named `lib*.so` into `nativeLibraryDir`, which is one of the few places an app may exec from on modern Android. Rebuilding the native side therefore requires copying/renaming the ndk-build output into `jniLibs/` — the Gradle build does not do this for you.
- `Utility.exec(List<String>)` runs them via `ProcessBuilder` from `SocksVpnService.startNative()`, on a single-thread background executor.
- `net.typeblog.socks.System` is the only JNI surface: `sendfd(int, String)` and `jniclose(int)`. **This class shadows `java.lang.System`** inside the `net.typeblog.socks` package — code there must write `java.lang.System` explicitly. `System.isAvailable()` guards every use because `loadLibrary` failure is handled, not fatal.

### Startup sequence (`SocksVpnService`)

1. `configure()` builds the tun interface: MTU 1500, address `26.26.26.1/24`, routes from `Routes.addRoutes()` (`all` = `0.0.0.0/0`, `chn` = `R.array.simple_route`), plus a `/32` route for the stub DNS `8.8.8.8`. IPv6 adds `fdfe:dcba:9876::1/126` and `::/0`. Per-app mode maps to `addAllowedApplication` / `addDisallowedApplication`; the app always excludes itself.
2. `Utility.makePdnsdConf()` renders `R.string.pdnsd_conf` (in `res/values/pdnsd.xml`) into `filesDir/pdnsd.conf`, then pdnsd is exec'd. pdnsd listens on **port 8091** and forwards to the user's DNS server over TCP.
3. tun2socks is exec'd with `--netif-ipaddr 26.26.26.2`, `--socks-server-addr <server:port>`, `--tunfd <fd>`, `--sock <dataDir>/sock_path`, `--dnsgw 26.26.26.1:8091`, optional `--username/--password`, `--netif-ip6addr`, `--udpgw-remote-server-addr`.
4. The tun file descriptor is handed to the already-running tun2socks over the unix socket at `sock_path` using `SCM_RIGHTS` (`System.sendfd`, libancillary). tun2socks daemonizes before binding, so `waitForSocket()` polls for the socket file, then `sendFdWithRetry()` covers the bind/listen gap (5 × 100ms); `mRunning` is only set true after it succeeds.
5. A main-thread `Handler` polls `tun2socks.pid` / `pdnsd.pid` every 5s (`Utility.isProcessAlive`). A dead process is **restarted on the same tun interface** (traffic is held, not leaked) — at most 5 times per 5 minutes, then the VPN stops with a "VPN status" notification giving the reason.

Concurrency model: `mInterface`, `mConfig` and all teardown are main-thread only (`VpnBinder.stop()` posts). Native startup (`startNative`) runs on a single-thread executor with its own `dup()` of the tun fd, and carries a `mSession` id; every start/restart/stop bumps it and a task whose session is stale abandons its work. `startNative` always first stops leftovers from the pidfiles (`Utility.terminatePidFile`, which checks `/proc/<pid>/cmdline` before signalling).

Starts without extras (sticky restart with a null intent, always-on VPN) build the config from the default profile via `Utility.buildVpnIntent()` — the same function the UI uses. A default-network callback (API 24+) calls `setUnderlyingNetworks()` and restarts the native processes when the underlying network changes.

Teardown (`stopMe`) SIGTERMs both processes without waiting (the next start finishes off survivors), closes the interface, and stops the foreground service. The hardcoded addresses (`26.26.26.1/2`, port 8091, stub `8.8.8.8`) are coupled across `SocksVpnService`, `pdnsd.xml`, and the tun2socks argv — changing one means changing all of them.

### Profiles

`ProfileManager` + `Profile` sit on a single `SharedPreferences` file named `profile`. Every profile's keys are the shared key name prefixed by the profile name mangled as `_` → `__` and space → `_` (`Profile.prefPrefix`); the profile list itself is a newline-joined string under `PREF_PROFILE`. Preference keys are string constants in `util/Constants.java` and must match the `android:key` values in `res/xml/settings.xml`. `Profile` setters call `apply()` on the calling thread, so a write is visible to the next read in the same process. The `:vpn` process reads prefs through `new ProfileManager(ctx, true)` (MODE_MULTI_PROCESS) so it does not serve a stale cached copy.

`Utility.buildVpnIntent()` (used by `startVpn()` and by the service's no-extras fallback) is the single place where a `Profile` is marshalled into the service `Intent` (`INTENT_*` constants) — a new profile field needs: a `Profile` getter/setter, a `Constants` key + intent extra, a `settings.xml` preference, a `ProfileFragment` wiring in `initPreferences()`/`onPreferenceChange()`/`reload()`, the `putExtra` in `buildVpnIntent()`, and the read in `SocksVpnService.onStartCommand()`.

## In-progress work (branch `feature/http-proxy`)

Adding HTTP `CONNECT` proxy support alongside SOCKS5. Current state:

- **Java side is wired end to end**: `proxy_type` list preference, `Profile.getProxyType()` (default `SOCKS5`), `INTENT_PROXY_TYPE`, and `SocksVpnService` reads `proxyType` from the intent.
- **Native side is wired**: `tun2socks.c` takes `--proxy-type socks5|http` and drives connections through `ProxyClient` (a union over `BSocksClient` / `BHttpProxyClient`). The SOCKS5 path has been verified on a device; the HTTP path has not.
- Each tun2socks client has a 30s proxy-handshake timer (`CLIENT_HANDSHAKE_TIMEOUT_MS`), and the DNS-gateway NAT table expires unanswered entries after 30s.

See `UPGRADE.md` for the long-running-stability bug list and what still needs on-device testing.

Also unstaged: `iOSSwitch` (custom `Switch` subclass) with `switch_track_*` / `switch_thumb_ios` drawables replacing the plain toolbar `Switch`.
