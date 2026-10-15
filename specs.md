# SocksDroid — Đặc tả, đánh giá và danh mục lỗi

> Tài liệu này mô tả dự án ở mức kiến trúc, đánh giá chất lượng, và liệt kê các lỗi đã được xác minh trực tiếp trong mã nguồn (có kèm `file:dòng`).
>
> Phạm vi rà soát: nhánh `feature/http-proxy`, gồm cả các thay đổi chưa commit.

---

## 1. Tổng quan dự án

SocksDroid là ứng dụng Android dùng `VpnService` để chuyển toàn bộ (hoặc một phần) lưu lượng thiết bị qua một proxy SOCKS5, xây trên `tun2socks` của badvpn kết hợp `pdnsd` làm DNS forwarder. Đây là bản fork hiện đại hoá của `PeterCxy/SocksDroid`.

| Hạng mục | Giá trị |
| --- | --- |
| Package | `net.typeblog.socks` |
| minSdk / targetSdk / compileSdk | 21 / 34 / 34 |
| Ngôn ngữ | Java 11 (không dùng Kotlin), C/C++ cho phần native |
| Build | Gradle 8.13, AGP 8.13.2, `ndk-build` qua `app/src/main/jni/Android.mk` |
| ABI | `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` |
| Kiểm thử | **Không có** — `app/src/` chỉ có thư mục `main/` |
| Phiên bản | versionCode 13 / versionName 1.0.4 |

### Thành phần chính

- **Tiến trình UI** — `MainActivity` chứa `ProfileFragment` (`PreferenceFragmentCompat` dựng từ `res/xml/settings.xml`).
- **Tiến trình `:vpn`** — `SocksVpnService extends VpnService`, khai báo riêng process trong manifest.
- **Cầu nối** — `IVpnService.aidl` chỉ có hai phương thức: `isRunning()` và `stop()`. Không có callback đẩy ngược; UI **poll mỗi 1 giây**.
- **Native** — `tun2socks` và `pdnsd` được biên dịch thành **file thực thi ELF** (`BUILD_EXECUTABLE`), đóng gói dưới tên `libtun2socks.so` / `libpdnsd.so` trong `jniLibs/` để Android giải nén vào `nativeLibraryDir` (một trong số ít nơi ứng dụng được phép `exec`). Chúng được chạy bằng `ProcessBuilder`, **không phải JNI**.
- **JNI thật sự** — chỉ có `libsystem.so` với hai hàm: `sendfd(int, String)` và `jniclose(int)`.

### Luồng khởi động (`SocksVpnService.startInternal`)

1. `configure()` dựng giao diện tun: MTU 1500, địa chỉ `26.26.26.1/24`, route theo `Routes.addRoutes()`, thêm route `/32` cho DNS giả `8.8.8.8`. IPv6 (nếu bật) thêm `fdfe:dcba:9876::1/126` và `::/0`.
2. Sinh `filesDir/pdnsd.conf` từ `R.string.pdnsd_conf`, chạy `pdnsd` — lắng nghe **cổng 8091**, chuyển tiếp tới DNS người dùng bằng **TCP** (`query_method=tcp_only`).
3. Chạy `tun2socks` với `--socks-server-addr`, `--tunfd`, `--sock <dataDir>/sock_path`, `--dnsgw 26.26.26.1:8091`, tuỳ chọn `--username/--password`, `--netif-ip6addr`, `--udpgw-remote-server-addr`.
4. `tun2socks` **fork và thoát tiến trình cha ngay** (`tun2socks.c:344-380`), ghi PID con vào pidfile. Java sau đó gửi file descriptor của tun qua Unix socket bằng `SCM_RIGHTS` (`System.sendfd`).
5. Vì tiến trình con có thể chưa kịp `bind()/listen()`, Java **thử lại 5 lần** với độ trễ tăng dần 1s → 2s → 3s → 4s (`SocksVpnService.java:446-480`). `mRunning` chỉ được đặt `true` sau khi gửi fd thành công.
6. `Handler` trên main thread kiểm tra `tun2socks.pid` / `pdnsd.pid` mỗi 10 giây; nếu một trong hai chết thì hạ VPN.

### Lưu trữ cấu hình

`ProfileManager` + `Profile` dùng chung một file `SharedPreferences` tên `profile`. Khoá của mỗi profile là tên khoá chung có tiền tố là tên profile đã mã hoá (`_` → `__`, dấu cách → `_`). Danh sách profile là một chuỗi nối bằng `\n`.

---

## 2. Đánh giá tổng thể

### Điểm mạnh

- **Kiến trúc tách tiến trình hợp lý.** Đặt `SocksVpnService` ở `:vpn` giúp sự cố ở phần VPN không kéo theo UI, và ngược lại.
- **Đã hiện đại hoá đúng chỗ.** POST_NOTIFICATIONS (API 33), `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` (API 29+), `PendingIntent.FLAG_IMMUTABLE`, namespace Gradle mới — các điểm gãy phổ biến khi nâng targetSdk đều đã xử lý.
- **Xử lý lỗi phòng thủ tốt hơn bản gốc rất nhiều.** `System.isAvailable()` bọc mọi lời gọi native, `sendfd` có retry, có giám sát tiến trình bằng pidfile, `redactSecrets()` che mật khẩu trong log debug.
- **Cách đóng gói binary native là giải pháp đúng.** Việc đổi tên file thực thi thành `lib*.so` là cách duy nhất còn khả thi để `exec` trên Android hiện đại.

### Điểm yếu

- **Không có bất kỳ bài kiểm thử nào.** Mọi thay đổi chỉ có thể xác minh thủ công trên thiết bị.
- **Vòng đời Fragment xử lý chưa đúng** — đây là nguồn gốc của phần lớn "lỗi vặt" mà bạn đang gặp (xem §3.1).
- **Không có kênh báo trạng thái/lỗi từ service về UI.** Khi kết nối thất bại, người dùng không nhận được thông báo nào; mọi nguyên nhân chỉ nằm trong `logcat`. Đây là khiếm khuyết thiết kế lớn nhất về mặt trải nghiệm.
- **Ba nguồn cấu hình song song, dễ lệch nhau**: file prefs `profile` (nguồn thật), prefs mặc định của framework Preference (bị ghi nhưng không ai đọc), và các hằng số trong `Constants.java`. Thêm một trường cấu hình mới đòi hỏi sửa **6 chỗ**.
- **`.so` prebuilt được commit vào git nhưng Gradle nay cũng chạy `ndk-build`.** Không có bước nào tự động chép/đổi tên kết quả build vào `jniLibs/` — nghĩa là bạn có thể sửa code C, build thành công, mà APK vẫn dùng binary cũ.
- **Tính năng HTTP proxy đang dở dang** và im lặng khi thất bại (xem lỗi #1).

### Kết luận ngắn

Phần Java đã được dọn dẹp khá kỹ và ổn định hơn bản gốc. Phần lõi native vẫn là badvpn tun2socks bản cũ, và lớp keo nối giữa hai phần (vòng đời UI ↔ service, phản hồi lỗi) là chỗ yếu nhất. Các lỗi bạn gặp gần như chắc chắn nằm ở §3.1 và §3.2 dưới đây.

---

## 3. Danh mục lỗi

Mức độ: 🔴 nghiêm trọng · 🟠 trung bình · 🟡 nhỏ

### 3.1. ✅ Lỗi #1 — Công tắc VPN bị kẹt ở trạng thái mờ (disabled), không bật/tắt được nữa

> **Trạng thái: ĐÃ SỬA** trong `ProfileFragment.java`. Xem §3.1.1 để biết nội dung sửa.

**Hiện tượng:** Sau khi rời ứng dụng rồi quay lại (hoặc ngay lần bật VPN đầu tiên khi hệ thống hiện hộp thoại xin quyền VPN), công tắc trên thanh công cụ chuyển sang màu xám và không bấm được nữa, dù VPN vẫn đang chạy bình thường. Phải thoát hẳn ứng dụng (force stop) rồi mở lại.

**Nguyên nhân:** `onPause()` huỷ vĩnh viễn vòng lặp cập nhật trạng thái nhưng **không có `onResume()` nào khởi động lại nó** — trong toàn bộ mã nguồn Java không tồn tại phương thức `onResume`.

```java
// ProfileFragment.java:131-140
public void onPause() {
    mStateHandler.removeCallbacks(mStateRunnable);
    ((SafeStateUpdateRunnable) mStateRunnable).cancel();   // cancelled = true, không thể đảo ngược
}
```

`SafeStateUpdateRunnable.cancel()` đặt cờ `cancelled = true` và cờ này không bao giờ được reset (`ProfileFragment.java:165-188`). Runnable chỉ được tạo mới trong `onCreateOptionsMenu()` — vốn không chạy lại khi quay về từ nền.

Trong khi đó `checkState()` **tắt công tắc và gỡ listener**, rồi trông cậy hoàn toàn vào `updateState()` (do vòng poll gọi) để bật lại:

```java
// ProfileFragment.java:539-563
private void checkState() {
    switchBtn.setEnabled(false);
    switchBtn.setOnCheckedChangeListener(null);
    ...  // bind service bất đồng bộ, không có gì bật lại switch
}
```

Vòng poll đã chết ⇒ `setEnabled(true)` (`ProfileFragment.java:588`) không bao giờ chạy ⇒ kẹt.

**Kịch bản tái hiện chắc chắn:** cài mới → bật công tắc → Android hiện hộp thoại xác nhận VPN → `onPause` kích hoạt, poll chết → đồng ý → `onActivityResult` gọi `checkState()` → công tắc xám vĩnh viễn.

#### 3.1.1. Nội dung đã sửa

1. **Tách vòng poll thành `startStatePolling()` / `stopStatePolling()`**, và bổ sung `onResume()` gọi `startStatePolling()`. Mỗi lần khởi động tạo **một instance `SafeStateUpdateRunnable` mới**, nên cờ `cancelled` chỉ còn tác dụng trong phạm vi một instance và không thể giết vòng poll vĩnh viễn nữa.
2. **Chuyển việc tạo `mStateHandler` sang `onCreate()`** thay vì `onCreateOptionsMenu()`, để `onResume()` không phụ thuộc vào thứ tự khởi tạo menu (hai callback này không có thứ tự đảm bảo).
3. **Runnable không còn tự dừng khi chưa có công tắc.** Trước đây nó `return` khi `mSwitchRef.get() == null` (menu chưa dựng xong) và không lên lịch lại — cùng một dạng lỗi. Nay nó bỏ qua lần cập nhật đó nhưng vẫn tiếp tục poll.
4. **Thêm timeout 20 giây cho trạng thái đang chờ.** Nếu một lần bật/tắt không bao giờ hoàn tất (tiến trình native không lên được, service bị hệ thống giết), `mStarting`/`mStopping` được tự động xoá để công tắc không kẹt mờ vĩnh viễn — đây là con đường thứ hai dẫn tới cùng triệu chứng.
5. **Gỡ listener trước `setChecked()` trong `updateState()`.** Trước đây listener vẫn đang gắn khi vòng poll đổi trạng thái công tắc, nên mỗi lần VPN tự đứt hoặc tự lên, poll sẽ **tự kích hoạt `startVpn()`/`stopVpn()` giả**. Việc thêm `onResume()` làm rủi ro này rõ rệt hơn nên phải chặn.
6. **Bổ sung kiểm tra null** cho `mSwitchRef` (`getSwitch()`), và tách việc bind service ra khỏi sự tồn tại của view trong `checkState()` — trước đây `checkState()` thoát sớm và **bỏ qua luôn việc bind** nếu view chưa sẵn sàng.

7. **Rút khoảng chết sau khi mở app từ 1000ms xuống 150ms.** Phát hiện thêm khi kiểm thử trên máy thật: `checkState()` vô hiệu hoá công tắc cho tới nhịp poll đầu tiên, nên trong ~1 giây đầu công tắc "chết" với thao tác chạm. Nhịp poll ổn định vẫn giữ 1 giây, chỉ lần cập nhật đầu tiên được đẩy sớm.

#### 3.1.2. Kiểm chứng trên thiết bị thật

Chạy trên máy người dùng (OPPO/MTK, Android 14), đúng kịch bản đã báo lỗi:

| Bước | checked | enabled |
| --- | --- | --- |
| Mở app (~0,9s) | false | ✅ true |
| Bấm bật VPN | ✅ true | true |
| Nhấn HOME rồi quay lại app | ✅ true | ✅ true |
| Bấm tắt VPN | ✅ false | ✅ true |
| Bấm bật lại | ✅ true | ✅ true |

Bước "HOME rồi quay lại" chính là thao tác làm công tắc mờ vĩnh viễn ở bản cũ. Nay công tắc phản hồi ở mọi bước.

---

### 3.2. ✅ Lỗi #2 — Chọn "HTTP" trong Proxy Type không có tác dụng gì

> **Trạng thái: ĐÃ SỬA** — xem §3.2.1. Đã build lại native cho cả 4 ABI và cập nhật `jniLibs/`.

**Hiện tượng:** Đặt Proxy Type = HTTP, nhập địa chỉ proxy HTTP, bật VPN → không có mạng. Không có thông báo lỗi nào.

**Nguyên nhân:** Phần Java đã nối đầy đủ nhưng **giá trị bị bỏ rơi ở bước cuối**. Service đọc biến rồi không dùng:

```java
// SocksVpnService.java:94
final String proxyType = intent.getStringExtra(INTENT_PROXY_TYPE);   // đọc xong… để đó
```

Trong toàn bộ `startInternal()` (`SocksVpnService.java:388-425`), `proxyType` không xuất hiện lần nào. Danh sách tham số luôn dùng `--socks-server-addr`.

Phía native cũng chưa nối: `httpclient/BHttpProxyClient.c`, `proxyclient/ProxyClient.c` và `tun2socks/tun2socks_proxy.c` đã được thêm vào `Android.mk` và biên dịch được, nhưng `tun2socks.c:1768` vẫn gọi thẳng `BSocksClient_Init` và **không có tuỳ chọn dòng lệnh `--proxy-type`** nào tồn tại.

Kết quả: ứng dụng gửi bắt tay SOCKS5 tới một máy chủ HTTP proxy → thất bại im lặng.

#### 3.2.1. Phát hiện khi bắt tay vào sửa

Đánh giá ban đầu của tôi ("chỉ còn thiếu bước nối cuối") là **sai, và sai theo hướng lạc quan**. Khi đọc kỹ, `BHttpProxyClient.c` cũ không phải một hiện thực chưa nối dây — nó là bộ khung rỗng:

- `// TODO: Actually send via connection` — yêu cầu CONNECT được `snprintf` vào buffer rồi **không bao giờ gửi đi**.
- `// TODO: Initialize connection... For now, simulate successful connection` — **không hề có kết nối TCP nào**. `Init` gọi thẳng `_connection_connected()` để giả lập thành công.
- `_parse_http_response()` không được gọi từ đâu cả; không tồn tại đường đọc dữ liệu.
- `recv_interface` / `send_interface` **không bao giờ được gán**, nên `GetRecvInterface()` trả về con trỏ rác.
- `"Proxy-Authorization: Basic %s:%s"` — Basic auth bắt buộc phải **base64**; gửi thẳng user:pass thì không proxy nào chấp nhận.
- Handler được gọi đồng bộ từ trong `Init`, vi phạm hợp đồng của badvpn (sự kiện phải phát qua job).

Một phát hiện phụ: ba file này **vẫn biên dịch được**, nhưng chỉ do tình cờ — `system/BTime.h` kéo theo một blog channel, nên `BLOG_CURRENT_CHANNEL` có giá trị và mọi log của chúng chảy nhầm vào kênh `BTime`.

Nói cách khác: phải **viết mới**, không phải nối dây.

#### 3.2.2. Nội dung đã sửa

1. **Viết lại `BHttpProxyClient` thành hiện thực thật**, dựng theo đúng khuôn của `BSocksClient`: `BConnector` mở kết nối TCP tới proxy → "control I/O" thực hiện bắt tay CONNECT → khi proxy trả 2xx thì tháo control I/O và bàn giao interface kết nối thô cho tầng trên. Vòng đời, cách báo lỗi (`DEBUGERROR`), và `Free()` đều theo cùng hợp đồng với `BSocksClient`, nên `tun2socks` điều khiển được cả hai bằng một đường code.
2. **Base64 đúng chuẩn** cho `Proxy-Authorization: Basic`.
3. **Bỏ `Connection: close`** mà bản cũ gửi — nó mâu thuẫn với chính mục đích của CONNECT là giữ kết nối làm đường hầm.
4. **Đọc header phản hồi từng byte một.** Đây là đánh đổi có chủ ý: proxy có thể gửi dữ liệu đường hầm ngay sau header, mà interface thô bàn giao cho tầng trên không có đường trả lại phần đã trót đọc dư. Đọc theo khối sẽ nuốt mất dữ liệu đó. Chi phí là vài chục lời gọi đọc mỗi kết nối, chỉ xảy ra một lần lúc bắt tay.
5. **`ProxyClient` bỏ kiểu vtable cấp phát động**, chuyển thành union nhúng trực tiếp (`BSocksClient` hoặc `BHttpProxyClient`). Nhờ vậy `struct tcp_client` giữ nguyên mô hình bộ nhớ cũ và diff trong `tun2socks.c` chỉ còn vài dòng.
6. **Đường SOCKS5 giữ nguyên từng chữ.** `ProxyClient_Init` nhận cả `auth_info[]` (cho SOCKS5) lẫn `username`/`password` (cho HTTP) thay vì hợp nhất chúng — cố tình chấp nhận chữ ký hơi rườm rà để đổi lấy việc **không đụng gì vào đường đang chạy tốt** mà người dùng đang phụ thuộc.
7. **Thêm `--proxy-type socks5|http`** vào `tun2socks.c` và truyền xuống từ `SocksVpnService.startInternal()`.
8. **Thêm kênh log riêng** `BHttpProxyClient` (`generated/blog_channels_defines.h`, `blog_channels_list.h`, `blog_channel_BHttpProxyClient.h`) thay vì để log chảy nhầm vào kênh `BTime`.

#### 3.2.3. Mức độ đã kiểm chứng

| Hạng mục | Trạng thái |
| --- | --- |
| Biên dịch 4 ABI, không cảnh báo nào từ code mới | ✅ Đã xác minh |
| `libtun2socks.so` mới đã vào `jniLibs/` và được đóng gói trong APK | ✅ Đã xác minh |
| `base64_encode` — 9 ca, gồm vector RFC 4648 | ✅ Đạt toàn bộ |
| `parse_status` — 8 ca (200/407/502/403 và các đầu vào hỏng) | ✅ Đạt toàn bộ |
| **Đường SOCKS5 sau khi refactor sang `ProxyClient`** | ✅ **Đã xác minh trên thiết bị thật** |
| **Chạy thật với proxy HTTP trên thiết bị** | ❌ **Chưa kiểm thử** |

Kiểm chứng SOCKS5 trên máy thật (proxy có xác thực user/password), đọc từ logcat với `--loglevel 5`:

```
--socks-server-addr <proxy> --proxy-type socks5 ...
tun2socks socket ready after 0ms
FD sent successfully on attempt 1
DEBUG(BSocksClient): connected / sent hello / received hello
DEBUG(BSocksClient): password authentication / send password / received password reply
DEBUG(BSocksClient): sent request / received reply header / received reply rest
INFO(tun2socks): 00006 (1.1.1.1:80 ...): SOCKS up
```

Lưu lượng TCP thật chảy qua đường hầm (nhận HTTP 301 từ Cloudflare) và DNS phân giải bình thường. Tức là việc bọc `BSocksClient` vào `ProxyClient` **không gây hồi quy** cho đường SOCKS5.

Hai hàm thuần tuý được kiểm thử bằng cách **trích thẳng từ file nguồn thật** (qua `sed`) rồi biên dịch trên host, chứ không chép lại — nên bài test bám theo code thật.

#### 3.2.4. Hạn chế còn lại của đường HTTP

- **CONNECT dùng địa chỉ IP, không dùng tên miền.** Đây là hệ quả cố hữu của mô hình tun2socks: nó chỉ nhìn thấy gói IP nên chỉ biết IP đích (SOCKS5 cũng vậy). Proxy nào lọc theo tên miền hoặc từ chối CONNECT tới IP literal sẽ từ chối kết nối.
- **`--password-file` không áp dụng cho HTTP auth**, chỉ `--username`/`--password`. Ứng dụng Android luôn dùng `--password` nên không ảnh hưởng.

---

### 3.3. ✅ Lỗi #3 — Đổi Proxy Type âm thầm ghi đè cổng người dùng đã đặt

> **Trạng thái: ĐÃ SỬA** trong `ProfileFragment.java`.

**Hiện tượng:** Đã đặt cổng 1085, chuyển Proxy Type qua lại → cổng tự nhảy về 1080 hoặc 8080.

```java
// ProfileFragment.java:204-218
} else if (p == mPrefProxyType) {
    if ("HTTP".equals(proxyType)) { mProfile.setPort(8080); ... }
    else                          { mProfile.setPort(1080); ... }
```

Không hề kiểm tra xem người dùng đã tuỳ chỉnh cổng hay chưa.

**Đã sửa:** chỉ áp cổng mặc định mới khi cổng hiện tại **đang bằng đúng mặc định của loại proxy cũ** — tức người dùng chưa từng tự đặt cổng. Loại proxy cũ phải được đọc **trước** khi gọi `setProxyType()`.

Các giá trị `1080` / `8080` / `"HTTP"` trước đây rải rác dạng literal, nay gom vào ba hằng số và một hàm `defaultPortFor(String)` duy nhất.

Hành vi sau khi sửa:

| Trạng thái trước | Thao tác | Kết quả |
| --- | --- | --- |
| SOCKS5, cổng 1080 (mặc định) | → HTTP | Cổng đổi thành 8080 |
| HTTP, cổng 8080 (mặc định) | → SOCKS5 | Cổng đổi về 1080 |
| SOCKS5, cổng **1085** (tự đặt) | → HTTP | **Giữ nguyên 1085** |
| HTTP, cổng **1080** (tự đặt) | → SOCKS5 | **Giữ nguyên 1080** |

---

### 3.4. ✅ Lỗi #4 — Cài đặt vừa sửa có thể chưa được ghi khi bật VPN ngay

> **Trạng thái: ĐÃ SỬA** trong `Profile.java`.

**Hiện tượng:** Sửa địa chỉ máy chủ / cổng rồi bật VPN ngay lập tức → thỉnh thoảng vẫn kết nối bằng giá trị cũ. Tắt đi bật lại thì đúng.

**Nguyên nhân:** Mọi setter của `Profile` đẩy việc ghi sang một executor nền:

```java
// Profile.java:183-193
private void asyncApply(EditorAction action) {
    WRITE_EXECUTOR.execute(() -> {
        SharedPreferences.Editor editor = mPref.edit();   // edit() cũng chạy ở luồng nền
        action.apply(editor);
        editor.apply();
    });
}
```

Bình thường `apply()` cập nhật bản đồ trong bộ nhớ **ngay tại thời điểm gọi**, nên đọc lại sẽ thấy giá trị mới. Nhưng ở đây chính lời gọi `apply()` bị hoãn sang luồng khác. `Utility.startVpn()` (`Utility.java:220-256`) đọc profile trên main thread và hoàn toàn có thể chạy trước khi executor kịp xử lý.

**Đã sửa:** bỏ hoàn toàn `WRITE_EXECUTOR`; `asyncApply` đổi tên thành `applyEdit` và gọi `mPref.edit()` / `editor.apply()` **đồng bộ trên luồng gọi**.

Điểm mấu chốt: `SharedPreferences.apply()` vốn đã cập nhật bản đồ trong bộ nhớ **ngay lập tức** và chỉ hoãn phần ghi đĩa. Lớp bọc executor không mang lại lợi ích hiệu năng nào (nó không loại bỏ được I/O nào cả) mà chỉ phá vỡ đảm bảo "đọc thấy thứ mình vừa ghi". Đổi tên phương thức là bắt buộc — giữ tên `asyncApply` cho một hàm đồng bộ sẽ gây hiểu nhầm cho người đọc sau này.

Tiện thể dọn 4 import chết trong cùng khối: `Handler`, `Looper`, `ExecutorService`, `Executors`.

---

### 3.5. 🟠 Lỗi #5 — DNS đi thẳng ra ngoài, không qua proxy (rò rỉ DNS)

**Hiện tượng:** Truy cập được web nhưng kết quả phân giải tên miền phản ánh vị trí thật, không phải vị trí proxy (CDN/geo sai). Nếu mạng đang dùng chặn hoặc chiếm quyền DNS, tên miền không phân giải được dù proxy vẫn thông.

**Nguyên nhân:** `pdnsd` chạy dưới cùng UID với ứng dụng, mà ứng dụng **luôn tự loại mình khỏi VPN**:

```java
// SocksVpnService.java:301
b.addDisallowedApplication("net.typeblog.socks");
```

Nên truy vấn TCP của `pdnsd` tới máy chủ DNS thượng nguồn đi thẳng qua giao diện mạng thật, **không đi qua SOCKS proxy**. Đây là hệ quả của kiến trúc chứ không phải một dòng code sai, nhưng hậu quả thực tế thì đúng như một lỗi.

**Cách sửa:** cần cho `pdnsd` trỏ tới một DNS được truy cập qua proxy, hoặc thay `pdnsd` bằng một trình chuyển tiếp DNS-over-SOCKS. Đây là thay đổi kiến trúc, không phải sửa vặt. Ngắn hạn: nên ghi rõ hạn chế này trong tài liệu người dùng.

---

### 3.6. 🟠 Lỗi #6 — IPv6 bị rò rỉ khi tuỳ chọn IPv6 tắt

**Hiện tượng:** Trên mạng dual-stack (đa số mạng di động hiện nay), các trang kiểm tra IP vẫn hiện IP thật qua IPv6 dù VPN đang bật.

**Nguyên nhân:** Khi `ipv6 == false`, `configure()` chỉ thêm địa chỉ và route IPv4 (`SocksVpnService.java:279-296`). VPN không nắm route IPv6 ⇒ toàn bộ lưu lượng IPv6 đi ra ngoài đường thật.

**Cách sửa:** ngay cả khi không proxy IPv6, vẫn nên thêm route `::/0` vào tun để **chặn** lưu lượng IPv6 (fail-closed), thay vì để nó thoát ra ngoài.

---

### 3.7. ✅ Lỗi #7 — Bật VPN mất tới 10 giây, giao diện trông như bị treo

> **Trạng thái: ĐÃ SỬA** trong `SocksVpnService.java`.

**Hiện tượng:** Bấm công tắc, nó bật lên rồi nhảy về OFF vài giây, sau đó mới lên ON. Trên máy yếu đôi khi không lên được, phải bấm lại.

**Nguyên nhân:** `tun2socks` fork rồi cha thoát ngay (`tun2socks.c:344-380`), nên `Utility.exec()` trả về 0 trước khi tiến trình con kịp `bind()` Unix socket. Java bù bằng retry:

```java
// SocksVpnService.java:446-480 — tổng thời gian chờ tối đa 1+2+3+4 = 10 giây
long delayMs = SENDFD_INITIAL_DELAY_MS * (attempt + 1);
```

`mRunning` chỉ `true` sau khi thành công, mà UI poll `isRunning()` mỗi giây ⇒ công tắc hiển thị OFF suốt khoảng thời gian đó.

**Đã sửa:** thay chờ theo thời gian bằng **chờ theo điều kiện**.

1. **Xoá file socket cũ trước khi chạy `tun2socks`.** Đây là điều kiện tiên quyết để phép chờ có ý nghĩa: `tun2socks` tự `unlink()` rồi `bind()` (`tun2socks.c:506-511`), nên nếu không xoá trước từ phía Java, file sót lại của lần chạy trước sẽ khiến "file tồn tại" trở thành tín hiệu giả ngay lập tức.
2. **`waitForSocket()` poll sự tồn tại của socket mỗi 20ms** (timeout 10 giây) rồi mới gửi fd.
3. **Phát hiện chết sớm.** Cứ mỗi ~200ms, hàm chờ kiểm tra `tun2socks.pid` bằng `isProcessAlive()`. Điều này quan trọng vì `daemonize()` được gọi **trước** `process_arguments()` (`tun2socks.c:458`) — nghĩa là tiến trình cha vẫn thoát với mã 0 và ghi pidfile ngay cả khi tiến trình con chết ngay sau đó do tham số sai. Trước đây các trường hợp này phải chờ đủ 10 giây mới báo lỗi; nay báo trong khoảng 200ms.
4. **Vòng retry `sendfd` rút xuống 5 lần × 100ms** — chỉ còn để che khe hở giữa `bind()` và `listen()` (hai lệnh gọi hệ thống liền nhau), thay vì để chờ cả quá trình khởi động.

Kết quả: thời gian bật giảm từ ~1–10 giây xuống còn vài chục mili-giây trong trường hợp bình thường, và lỗi cấu hình được báo trong ~200ms thay vì 10 giây.

---

### 3.8. 🟡 Lỗi #8 — Nguy cơ ANR khi dừng VPN

`onDestroy()` chặn main thread của tiến trình `:vpn` tối đa 5 giây:

```java
// SocksVpnService.java:188-203
if (!mBackgroundExecutor.awaitTermination(5, TimeUnit.SECONDS)) { ... }
```

Nếu executor đang nằm trong vòng retry `sendFdWithRetry` (có thể còn tới 4 giây `Thread.sleep`), main thread bị chặn gần trọn 5 giây → hệ thống có thể báo ANR.

**Cách sửa:** gọi `shutdownNow()` trực tiếp, hoặc đưa việc chờ ra khỏi main thread. Cũng nên đặt cờ huỷ để `sendFdWithRetry` thoát sớm khi VPN đã bị dừng.

---

### 3.9. ✅ Lỗi #9 — `startInternal` vẫn chạy tiếp sau khi VPN đã bị dừng

> **Trạng thái: ĐÃ SỬA** — bắt buộc phải làm cùng lỗi #7.

**Hiện tượng:** Bật rồi tắt thật nhanh → tiến trình `tun2socks`/`pdnsd` mồ côi còn sót lại, lần bật kế tiếp hoạt động bất thường.

**Nguyên nhân:** `stopMe()` không hề báo hiệu cho tác vụ nền đang chạy. `startInternal()` (`SocksVpnService.java:366-444`) không kiểm tra `mRunning` ở giữa các bước, nên vẫn tiếp tục khởi chạy `pdnsd` rồi `tun2socks` **sau khi** `stopMe()` đã dọn dẹp xong.

**Đã sửa:** thêm cờ `volatile boolean mStopped`, do `stopMe()` bật lên và `onStartCommand()` xoá đi trước mỗi lần khởi động mới. Cờ này được kiểm tra ở đầu `startInternal()`, trước khi chạy `tun2socks`, trong mỗi vòng lặp của `waitForSocket()` và của `sendFdWithRetry()`.

Việc sửa lỗi này là **bắt buộc** khi sửa #7: nếu không có cờ huỷ, vòng chờ mới sẽ quay vô ích suốt 10 giây sau khi người dùng đã tắt VPN.

---

### 3.10. 🟡 Lỗi #10 — Bất kỳ activity result nào cũng có thể khởi động VPN

```java
// ProfileFragment.java:369-376
public void onActivityResult(int requestCode, int resultCode, Intent data) {
    if (resultCode == -1) {          // không kiểm tra requestCode
        Utility.startVpn(requireActivity(), mProfile);
```

`requestCode` bị bỏ qua hoàn toàn, và `-1` được viết cứng thay vì `Activity.RESULT_OK`. Hiện tại chỉ có một `startActivityForResult` nên chưa gây hại, nhưng sẽ thành lỗi thật ngay khi thêm màn hình thứ hai (ví dụ trình chọn ứng dụng cho chế độ per-app).

---

### 3.11. ✅ Lỗi #11 — Xoá profile có thể để sót dữ liệu

> **Trạng thái: ĐÃ SỬA** — hệ quả trực tiếp của việc sửa lỗi #4.

`ProfileManager.removeProfile()` (`ProfileManager.java:84-101`) ghi danh sách profile **đồng bộ** bằng `apply()`, trong khi `Profile.delete()` xoá các khoá con **bất đồng bộ** qua `WRITE_EXECUTOR`. Thứ tự hai thao tác không được đảm bảo ⇒ các khoá cũ (bao gồm **mật khẩu proxy dạng văn bản thuần**) có thể còn nằm lại trong `shared_prefs`. Nếu sau đó tạo lại profile trùng tên, nó sẽ thừa hưởng cấu hình cũ.

**Đã sửa:** sau khi bỏ `asyncApply`, `Profile.delete()` chạy đồng bộ và hoàn tất **trước** lệnh ghi danh sách profile ở `ProfileManager.java:96`, nên không còn khả năng đảo thứ tự.

---

### 3.12. 🟡 Lỗi #12 — Giết tiến trình theo PID cũ có thể giết nhầm

`Utility.killPidFile()` (`Utility.java:133-159`) đọc PID từ file rồi chạy `kill <pid>` mà không xác minh đó có đúng là tiến trình của mình không. Sau khi khởi động lại máy hoặc phục hồi từ bản sao lưu, pidfile cũ có thể trỏ tới một PID đã được hệ thống cấp lại cho tiến trình khác.

Rủi ro thực tế thấp (chỉ giết được tiến trình cùng UID), nhưng nên kiểm tra `/proc/<pid>/cmdline` khớp tên trước khi gửi tín hiệu.

---

### 3.13. 🟡 Lỗi #13 — Mật khẩu proxy được sao lưu ở dạng văn bản thuần

`android:allowBackup="true"` (`AndroidManifest.xml:14`) kết hợp với `backup_descriptor.xml` **rỗng** (không có quy tắc include/exclude) ⇒ áp dụng mặc định: toàn bộ `shared_prefs` được sao lưu, trong đó có `<profile>password` lưu nguyên văn.

**Cách sửa:** loại trừ file prefs `profile` trong `backup_descriptor.xml` và `data_extraction_rules.xml`, hoặc mã hoá thông tin đăng nhập bằng `EncryptedSharedPreferences`.

---

### 3.14. 🟡 Lỗi #14 — Đường dẫn crash tiềm ẩn khi thiếu tham số

```java
// SocksVpnService.java:107-111
if (TextUtils.isEmpty(name) || TextUtils.isEmpty(server) || TextUtils.isEmpty(dns)) {
    stopSelf();                    // chưa từng gọi startForeground()
    return START_NOT_STICKY;
}
```

Service được khởi động bằng `startForegroundService()` (`Utility.java:251-253`), nên Android yêu cầu `startForeground()` trong vòng 5 giây, nếu không sẽ ném `RemoteServiceException`. Nhánh kiểm tra này nằm **trước** khối tạo notification.

Hiện khó kích hoạt vì UI đã chặn giá trị rỗng (`isValidHost` tại `ProfileFragment.java:320-330`), nhưng vẫn là bẫy chờ sẵn.

**Cách sửa:** chuyển khối `startForeground()` lên trước mọi nhánh `return`.

---

### 3.15. 🟡 Lỗi #15 — Không có phản hồi lỗi nào tới người dùng

Mọi thất bại — proxy sai địa chỉ, sai mật khẩu, `pdnsd` không khởi động, `sendfd` hết lượt thử — đều kết thúc bằng `Log.e(...)` rồi `stopMe()`. Người dùng chỉ thấy công tắc bật lên rồi tắt xuống, không biết vì sao.

**Cách sửa:** bổ sung mã lỗi cuối cùng vào `IVpnService.aidl` để UI đọc và hiển thị Toast/dialog.

---

## 4. Hạn chế cố hữu (không phải lỗi, nhưng ảnh hưởng trải nghiệm)

| Hạn chế | Hệ quả thực tế |
| --- | --- |
| **UDP không hoạt động nếu không cấu hình udpgw** | QUIC / HTTP-3 bị chặn ⇒ Chrome, YouTube phải chờ timeout rồi mới lùi về TCP (chậm rõ rệt); game online, WebRTC, gọi thoại không dùng được. Đây là nguyên nhân phổ biến nhất của cảm giác "mạng chậm bất thường". |
| **Không xử lý chuyển đổi mạng** | Không gọi `setUnderlyingNetworks()`, không kết nối lại khi đổi Wi-Fi ↔ 4G. Kết nối tới proxy đứt và VPN đứng im cho đến khi tắt/bật thủ công. |
| **DNS chỉ qua TCP** (`query_method=tcp_only`) | Phân giải tên miền chậm hơn đáng kể, và hỏng hoàn toàn nếu mạng chặn DNS qua cổng 53/TCP. |
| **Danh sách route "chn" đã lỗi thời** | `res/values/simpleroute.xml` là bản chụp dải IP Trung Quốc từ nhiều năm trước. |
| **Danh sách per-app là ô văn bản thô** | Gõ sai tên package chỉ bị ghi log rồi bỏ qua (`SocksVpnService.java:325-329`) — người dùng không biết mình gõ sai. |
| **Kênh thông báo dùng `IMPORTANCE_NONE`** | Thông báo VPN vẫn buộc phải hiển thị theo quy định của hệ thống; người dùng thường phàn nàn không tắt được. |
| **Không có chế độ chặn khi VPN rớt (kill switch)** | Khi tiến trình native chết, VPN bị hạ và lưu lượng quay về đường thật — rò rỉ trong khoảng thời gian tối đa 10 giây trước khi vòng giám sát phát hiện. |

---

## 5. Thứ tự ưu tiên khắc phục đề xuất

| # | Lỗi | Công sức | Lý do ưu tiên |
| --- | --- | --- | --- |
| ~~1~~ | ~~#1 — Công tắc kẹt disabled~~ | — | ✅ **Đã sửa** |
| ~~2~~ | ~~#4 — Race khi ghi cấu hình~~ | — | ✅ **Đã sửa** (kéo theo #11) |
| ~~3~~ | ~~#3 — Ghi đè cổng~~ | — | ✅ **Đã sửa** |
| ~~4~~ | ~~#7 — Chậm 10 giây khi bật~~ | — | ✅ **Đã sửa** (kéo theo #9) |
| ~~5~~ | ~~#2 — Hoàn tất HTTP proxy~~ | — | ✅ **Đã sửa** (cần kiểm thử thực tế) |
| 6 | #15 — Báo lỗi tới UI | Trung bình | Giảm mạnh chi phí chẩn đoán về sau |
| 7 | #6, #13 — Rò rỉ IPv6, sao lưu mật khẩu | Thấp | Vấn đề an toàn/riêng tư |
| 8 | #8, #14 — ANR, crash tiềm ẩn | Thấp | Ổn định, tần suất thấp |

**Đã sửa tính đến nay:** #1, #2, #3, #4, #7, #9, #11 (7/15).

---

## 6. Ghi chú khi sửa phần native

- **`Android.mk` là file build duy nhất có hiệu lực.** Các `CMakeLists.txt` trong `badvpn/**` chỉ để tham khảo/build độc lập; Gradle không bao giờ gọi chúng. Thêm file `.c` mới thì phải khai báo trong `Android.mk`.
- **Không có bước tự động cập nhật `jniLibs/`.** Sau khi `ndk-build`, phải tự chép file thực thi `tun2socks` / `pdnsd` sang `app/src/main/jniLibs/<abi>/` và đổi tên thành `libtun2socks.so` / `libpdnsd.so`. Bỏ qua bước này thì APK vẫn dùng binary cũ đã commit — và bạn sẽ debug một thay đổi chưa hề được đóng gói.
- **Các địa chỉ được viết cứng phải khớp nhau ở ba nơi**: `26.26.26.1` / `26.26.26.2`, cổng `8091`, DNS giả `8.8.8.8` xuất hiện trong `SocksVpnService.java`, `res/values/pdnsd.xml` và argv của tun2socks. Đổi một chỗ thì phải đổi cả ba.
- **`net.typeblog.socks.System` che khuất `java.lang.System`.** Trong package đó phải viết đầy đủ `java.lang.System` khi cần lớp chuẩn.
