# SocksDroid — Kế hoạch nâng cấp độ ổn định khi chạy liên tục

> Phạm vi: nhánh `feature/http-proxy`, gồm cả thay đổi chưa commit. Bổ sung cho `specs.md`
> (các lỗi #1–#4, #7, #9, #11 trong đó đã sửa trước đây). Tài liệu này tập trung vào các lỗi
> **còn tồn tại**, đặc biệt các lỗi chỉ lộ ra khi VPN chạy **nhiều giờ/nhiều ngày liên tục**.
>
> Mức độ: 🔴 nghiêm trọng · 🟠 trung bình · 🟡 nhỏ

---

## 1. Danh mục lỗi

### 🔴 L1 — Bảng NAT DNS trong tun2socks không bao giờ hết hạn, phản hồi DNS bị gửi sai địa chỉ

**Vị trí:** `jni/badvpn/tun2socks/tun2socks.c` — `insert_connection()` / `remove_connection()` / `free_connections()`.

**Cơ chế:** Mỗi truy vấn DNS (UDP/53) đi vào tun được ghi một bản ghi khoá theo **cổng nguồn**, lưu địa chỉ
gốc để viết lại phản hồi. Bản ghi chỉ bị xoá khi có phản hồi.

- Truy vấn **không được trả lời** (pdnsd timeout, upstream lỗi, mạng đổi) ⇒ bản ghi sống mãi.
- Khi cổng nguồn bị tái sử dụng, `insert_connection()` chỉ tăng `count`, **giữ nguyên địa chỉ cũ**. Nếu lần
  này ứng dụng hỏi một DNS khác (vd. 1.1.1.1 thay vì 8.8.8.8), phản hồi được gửi về với **địa chỉ nguồn sai**
  ⇒ resolver của ứng dụng loại bỏ gói ⇒ timeout.
- `count` của bản ghi mồ côi không bao giờ về 0, nên lỗi tự duy trì.
- `free_connections()` gỡ node khỏi cây nhưng **không `free()`** bộ nhớ.

**Hậu quả khi chạy lâu:** số bản ghi rác tăng dần theo thời gian ⇒ tỷ lệ phân giải DNS thất bại tăng dần —
đúng triệu chứng "chạy vài giờ thì web bắt đầu chập chờn, tắt/bật VPN lại thì hết".

**Cách sửa:** luôn ghi đè địa chỉ bằng truy vấn mới nhất, gắn dấu thời gian, quét và xoá bản ghi quá 30 giây
(định kỳ, khi có truy vấn mới); `free()` đúng trong `free_connections()`.

---

### 🔴 L2 — Tiến trình native cũ không được dọn trước khi khởi động

**Vị trí:** `SocksVpnService.startInternal()`.

Nếu tiến trình `:vpn` chết (bị hệ thống giết, crash, cập nhật app) thì `pdnsd` và `tun2socks` — vốn đã
`daemonize()` — **vẫn sống** vì không còn ai gọi `stopMe()`. Lần khởi động kế tiếp chạy thêm một cặp mới:
`pdnsd` mới không bind được cổng 8091 (cặp cũ đang giữ), tiến trình mồ côi tiêu tốn RAM/pin vô thời hạn.

**Cách sửa:** trước khi khởi chạy, đọc pidfile cũ, xác minh tiến trình đúng là của mình, gửi `SIGTERM`, chờ
thoát (tối đa ~1 giây), nếu không thì `SIGKILL`.

---

### 🔴 L3 — Một tiến trình native chết là VPN tắt hẳn, không tự phục hồi

**Vị trí:** `SocksVpnService.mProcessCheckRunnable`.

Vòng giám sát phát hiện `pdnsd`/`tun2socks` chết rồi gọi `stopMe()`: VPN bị gỡ, lưu lượng **quay về đường
thật** (rò rỉ) và người dùng không hề hay biết. Với thời gian chạy tính bằng ngày, khả năng một trong hai tiến
trình bị low-memory-killer giết hoặc crash là đáng kể.

**Cách sửa:** giữ nguyên giao diện tun (lưu lượng bị chặn chứ không rò — *fail-closed*) và khởi động lại hai
tiến trình native với cùng fd. Có ngân sách: tối đa 5 lần khởi động lại do lỗi trong 5 phút, quá ngưỡng mới
dừng hẳn và báo lỗi. Rút chu kỳ giám sát từ 10 giây xuống 5 giây.

---

### 🔴 L4 — Service được hệ thống khởi động lại (hoặc Always-on VPN) thì không làm gì cả

**Vị trí:** `SocksVpnService.onStartCommand()`.

- `START_STICKY` ⇒ khi tiến trình `:vpn` bị giết, Android tạo lại service với `intent == null`. Mã hiện tại
  `return START_STICKY` ngay ⇒ service treo rỗng, VPN mất im lặng.
- **Always-on VPN** (Cài đặt → VPN → Luôn bật) khởi động service bằng intent **không có extras** ⇒ rơi vào
  nhánh "Missing required VPN parameters" ⇒ `stopSelf()` **trước khi** gọi `startForeground()` (lỗi #14 cũ —
  có thể gây `ForegroundServiceDidNotStartInTimeException`).

**Cách sửa:** khi intent thiếu cấu hình, dựng cấu hình từ profile mặc định (dùng chung một hàm
`Utility.buildVpnIntent()` với UI để không lệch nhau), kiểm tra `VpnService.prepare()`, và **luôn gọi
`startForeground()` trước mọi nhánh thoát**.

---

### 🟠 L5 — Không xử lý chuyển đổi mạng (Wi-Fi ↔ 4G)

Kết nối từ `tun2socks`/`pdnsd` tới proxy/DNS gắn với mạng cũ. Khi mạng đổi, các kết nối đó **treo** cho tới
khi TCP tự hết hạn (có thể hàng chục phút, badvpn không bật keepalive); phía ứng dụng chỉ thấy "đang tải…".
Ngoài ra service không gọi `setUnderlyingNetworks()`, nên hệ thống không biết VPN đang đi qua mạng nào
(trạng thái metered/không metered sai).

**Cách sửa:** đăng ký `ConnectivityManager.registerDefaultNetworkCallback()` (API 24+). Khi mạng nền đổi sang
mạng khác: cập nhật `setUnderlyingNetworks()` và khởi động lại tiến trình native (debounce 1,5 giây) để dọn
sạch kết nối chết. Lần khởi động lại này không tính vào ngân sách lỗi của L3.

---

### 🟠 L6 — Kết nối kẹt ở bước bắt tay proxy không bao giờ được giải phóng

**Vị trí:** `tun2socks.c` — `listener_accept_func()`; `BSocksClient` và `BHttpProxyClient` đều không có timeout.

Nếu proxy nhận kết nối TCP nhưng không trả lời bắt tay (proxy quá tải, middlebox nuốt gói), `tcp_client`
giữ nguyên PCB lwIP và ~2 bộ đệm cỡ `TCP_WND` mãi mãi. Giới hạn là `MEMP_NUM_TCP_PCB = 1024`; khi cạn, mọi
kết nối mới bị từ chối ⇒ "mạng chết hẳn sau thời gian dài".

**Cách sửa:** thêm `BTimer` 30 giây cho mỗi client, khởi động lúc accept, huỷ khi proxy báo `UP`; hết giờ thì
xử lý như lỗi proxy (đóng client). Áp dụng chung cho cả SOCKS5 và HTTP qua `ProxyClient`.

---

### 🟠 L7 — Race trong vòng đời service

**Vị trí:** `SocksVpnService`.

1. `VpnBinder.stop()` chạy trên **binder thread** và gọi thẳng `stopMe()`, trong khi `stopMe()` cũng chạy trên
   main thread (giám sát, `onRevoke`, `onDestroy`). Hai luồng cùng `detachFd()`/`jniclose()` ⇒ có thể đóng
   **hai lần** cùng một số fd (lần hai đóng nhầm fd khác vừa được cấp lại).
2. `onStartCommand()` chỉ chặn khi `mRunning == true`. Trong lúc **đang khởi động** (`mRunning` còn false), một
   lệnh start thứ hai (bấm nhanh, BootReceiver + UI, Always-on) gọi `establish()` lần nữa, **ghi đè
   `mInterface` mà không đóng** (rò fd) và xếp thêm một lượt khởi chạy native trùng lặp.
3. Cờ `mStopped` là boolean dùng chung: lượt start mới đặt lại `false` ⇒ tác vụ nền của lượt **cũ** (đang chờ
   socket) chạy tiếp và có thể `sendfd` một số fd đã đóng/đã bị tái sử dụng.

**Cách sửa:** mọi thao tác dỡ bỏ chạy trên main thread; dùng **mã phiên (session id)** tăng dần thay cho
boolean — tác vụ nền chỉ tiếp tục khi phiên của nó vẫn là phiên hiện tại; chặn start khi `mInterface != null`.

---

### 🟡 L8 — Nguy cơ ANR khi dừng service (lỗi #8 cũ)

`onDestroy()` chặn main thread tới 5 giây bằng `awaitTermination()`. **Sửa:** `shutdownNow()` không chờ — tác
vụ nền đã tự thoát nhờ mã phiên (L7).

---

### 🟡 L9 — Ràng buộc service ở UI bị rò khi tiến trình `:vpn` chết

**Vị trí:** `ProfileFragment.mConnection.onServiceDisconnected()`.

`onServiceDisconnected()` chỉ được gọi khi tiến trình service **chết**; ràng buộc vẫn còn hiệu lực (hệ thống
sẽ tự nối lại). Mã hiện tại đặt `mBound = false` ⇒ `onDestroyView()` không `unbindService()` (rò
`ServiceConnection`), và `checkState()` gọi `bindService()` lặp lại. Thêm vào đó `checkState()` gọi
`bindService()` mỗi lần mà không kiểm tra `mBound`.

---

### 🟡 L10 — Huỷ hộp thoại cấp quyền VPN làm công tắc bị khoá 20 giây

**Vị trí:** `ProfileFragment.onActivityResult()`.

Khi người dùng bấm "Huỷ" ở hộp thoại VPN, `mStarting` vẫn `true` ⇒ `updateState()` không bật lại công tắc
cho tới khi hết timeout 20 giây. Đồng thời `requestCode` không được kiểm tra và `-1` được viết cứng (lỗi #10 cũ).

---

### 🟡 L11 — `MainActivity` tạo lại fragment khi xoay màn hình / khôi phục

`onCreate()` luôn `replace(...)` bằng một `ProfileFragment` mới, kể cả khi `savedInstanceState != null` (hệ
thống đã tự khôi phục fragment cũ) ⇒ khởi tạo hai lần, bind/unbind thừa, mất trạng thái.

---

### 🟡 L12 — Dừng tiến trình theo PID không an toàn và tốn kém (lỗi #12 cũ)

**Vị trí:** `Utility.killPidFile()`, `Utility.isProcessAlive()`.

- Gửi `kill` tới PID trong file mà không xác minh — PID có thể đã được cấp cho tiến trình khác.
- Mỗi lần dừng **fork một tiến trình shell** (`Runtime.exec("kill …")`) chỉ để gửi tín hiệu.
- Không chờ tiến trình thoát ⇒ lần khởi động ngay sau đó có thể đụng cổng 8091 còn bị giữ.
- `isProcessAlive()` không đóng `BufferedReader` khi có ngoại lệ; so khớp `contains("Z")` trên cả dòng.

**Cách sửa:** `android.system.Os.kill()`; kiểm tra `/proc/<pid>/cmdline` khớp tên binary; phân biệt bản
không chặn (dùng trên main thread) và bản chờ-rồi-`SIGKILL` (dùng trên luồng nền); try-with-resources.

---

### 🟡 L13 — pdnsd lắng nghe trên mọi giao diện mạng

**Vị trí:** `res/values/pdnsd.xml` — `server_ip = 0.0.0.0`.

Bất kỳ máy nào cùng mạng Wi-Fi (kể cả Wi-Fi công cộng) đều dùng được điện thoại làm **DNS resolver mở** ở cổng
8091, tiêu tốn kết nối upstream của pdnsd. tun2socks chuyển gói DNS tới `26.26.26.1:8091` **qua giao diện tun**,
nên chỉ cần pdnsd nghe trên `26.26.26.1`.

---

### 🟡 L14 — Người dùng không biết vì sao VPN tắt (lỗi #15 cũ)

Mọi thất bại chỉ có `Log.e()`. Khi chạy nền lâu, VPN tắt mà không có dấu hiệu gì. **Sửa:** khi VPN dừng bất
thường, đăng một thông báo nêu lý do (kênh thông báo riêng, mức LOW).

---

### 🟡 L15 — Mật khẩu proxy bị sao lưu ở dạng văn bản thuần (lỗi #13 cũ)

`backup_descriptor.xml` và `data_extraction_rules.xml` rỗng ⇒ `shared_prefs/profile.xml` (chứa mật khẩu) được
đưa vào bản sao lưu đám mây và chuyển thiết bị. **Sửa:** loại trừ file prefs `profile`. *Đánh đổi:* cấu hình
profile không còn được sao lưu.

---

## 2. Tối ưu & khuyến nghị (chưa thực hiện trong đợt này)

| # | Đề xuất | Lý do chưa làm |
| --- | --- | --- |
| O1 | Giảm `min_ttl=15m` của pdnsd xuống 1–5 phút | Đánh đổi giữa độ tươi của DNS và số truy vấn TCP chậm; nên đo trên máy thật trước. |
| O2 | Thay polling `isRunning()` 1 giây bằng callback AIDL | Cải thiện pin không đáng kể (chỉ poll khi UI hiển thị); tốn công thay đổi giao thức. |
| O3 | Chặn IPv6 khi tắt IPv6 (lỗi #6) và DNS đi qua proxy (lỗi #5) | Thay đổi kiến trúc; chặn IPv6 sai cách sẽ khiến ứng dụng chờ timeout IPv6 rất lâu. Cần thử nghiệm trên thiết bị. |
| O4 | Tự động chép binary `ndk-build` vào `jniLibs/` trong Gradle | Tránh tình trạng sửa C nhưng APK vẫn dùng binary cũ. |
| O5 | Bật TCP keepalive cho socket tới proxy trong badvpn | L5 đã xử lý trường hợp phổ biến nhất (đổi mạng). |
| O6 | Đổi tiêu đề thông báo "SOCKS5 proxy activated" theo loại proxy | Thuần thẩm mỹ. |

---

## 3. Danh sách task

| Task | Nội dung | Lỗi | Trạng thái |
| --- | --- | --- | --- |
| T1 | Native: bảng NAT DNS có hạn sống, ghi đè địa chỉ, `free()` đúng | L1 | ✅ |
| T2 | Native: timeout bắt tay proxy 30 giây cho mỗi client | L6 | ✅ |
| T3 | Native: build lại 4 ABI, cập nhật `jniLibs/` | L1, L6 | ✅ |
| T4 | `Utility`: điều khiển tiến trình an toàn (`Os.kill`, xác minh cmdline, chờ/SIGKILL) | L12 | ✅ |
| T5 | `SocksVpnService`: mã phiên, dỡ bỏ trên main thread, chặn start trùng, `startForeground` trước, bỏ chờ trong `onDestroy` | L7, L8 | ✅ |
| T6 | `SocksVpnService`: dọn tiến trình cũ trước khi khởi chạy | L2 | ✅ |
| T7 | `SocksVpnService`: tự khởi động lại native có ngân sách, giám sát 5 giây | L3 | ✅ |
| T8 | `Utility.buildVpnIntent()` + dựng cấu hình từ profile khi intent rỗng (sticky / Always-on) | L4 | ✅ |
| T9 | `SocksVpnService`: theo dõi mạng nền, `setUnderlyingNetworks`, khởi động lại khi đổi mạng | L5 | ✅ |
| T10 | Thông báo lý do khi VPN dừng bất thường | L14 | ✅ |
| T11 | UI: sửa ràng buộc service, huỷ hộp thoại VPN, `requestCode`, fragment khi khôi phục | L9, L10, L11 | ✅ |
| T12 | pdnsd chỉ nghe trên `26.26.26.1` | L13 | ✅ |
| T13 | Loại trừ prefs `profile` khỏi sao lưu | L15 | ✅ |
| T14 | Build toàn bộ, cập nhật `CLAUDE.md` | — | ✅ |

---

## 4. Kết quả thực hiện và kiểm chứng

| Hạng mục | Kết quả |
| --- | --- |
| `./gradlew assembleDebug assembleRelease` | ✅ Thành công |
| `./gradlew lintDebug` | ✅ 0 lỗi (13 cảnh báo, đều có từ trước). Lint bắt được 2 lỗi trong lúc làm và đã sửa: thiếu quyền `ACCESS_NETWORK_STATE` (nếu thiếu, tính năng L5 sẽ âm thầm không chạy) và `setUnderlyingNetworks` cần API 22. |
| Native build 4 ABI bằng `ndk-build` | ✅ Không có cảnh báo mới từ code đã sửa (các cảnh báo còn lại nằm trong code badvpn gốc) |
| `jniLibs/*/libtun2socks.so` đã thay bằng bản mới, có trong APK | ✅ Đã xác minh bằng `unzip` + `strings` |
| Kiểm thử bảng NAT DNS (L1) trên host — trích **trực tiếp** từ `tun2socks.c` bằng `sed`, đồng hồ giả lập | ✅ 8/8 ca: thêm/xoá, ghi đè địa chỉ khi tái dùng cổng, hết hạn sau TTL, giới hạn tần suất quét, 60.000 truy vấn không trả lời đều được thu hồi, `free_connections()` dọn sạch |
| **Chạy trên thiết bị thật** | ❌ **Chưa kiểm thử** — không có thiết bị kết nối trong phiên làm việc này |

### 4.1. Cần kiểm thử trên thiết bị (theo thứ tự ưu tiên)

1. **Bật/tắt VPN cơ bản** với SOCKS5 có mật khẩu — đường chạy chính đã được viết lại (mã phiên, `dup()` fd).
2. **pdnsd bind `26.26.26.1` (L13)** — kiểm tra DNS vẫn phân giải. Nếu pdnsd không bind được, vòng giám sát sẽ
   phát hiện, thử khởi động lại 5 lần rồi dừng VPN kèm thông báo — tức là lỗi sẽ **lộ ra**, không âm thầm.
   Cách lùi: đổi lại `server_ip = 0.0.0.0` trong `res/values/pdnsd.xml`.
3. **Tự phục hồi (L3)**: `adb shell run-as net.typeblog.socks kill <pid pdnsd>` → trong ≤ 7 giây pdnsd phải
   chạy lại, công tắc vẫn ON, DNS hoạt động.
4. **Đổi mạng (L5)**: tắt/bật Wi-Fi khi đang tải — logcat phải có
   `Underlying network changed; restarting native processes` và mạng phục hồi trong vài giây.
5. **Khởi động lại sticky (L4)**: `adb shell am kill net.typeblog.socks` hoặc
   `adb shell kill <pid :vpn>` → service phải tự dựng lại VPN với profile mặc định, không còn tiến trình mồ côi
   (`adb shell ps -A | grep -E "libpdnsd|libtun2socks"` chỉ thấy một cặp).
6. **Always-on VPN**: Cài đặt → VPN → SocksDroid → Luôn bật → khởi động lại máy.
7. **Huỷ hộp thoại cấp quyền VPN (L10)**: công tắc phải trở lại OFF và bấm được ngay.
8. **Timeout bắt tay (L6)**: trỏ proxy tới một cổng nhận TCP nhưng không trả lời
   (vd. `nc -l 1080` trên máy tính) — sau 30 giây kết nối của ứng dụng phải bị đóng.

### 4.2. Thay đổi hành vi cần biết

- Khi tiến trình native chết, VPN **không còn tắt ngay** mà giữ giao diện tun (chặn lưu lượng) và khởi động lại;
  chỉ dừng khi lỗi 5 lần trong 5 phút.
- Khi VPN dừng bất thường, có **thông báo** nêu lý do (kênh "VPN status").
- Cấu hình profile **không còn được sao lưu** lên đám mây/chuyển thiết bị (để bảo vệ mật khẩu).
- Ứng dụng xin thêm quyền thông thường `ACCESS_NETWORK_STATE` (không cần người dùng cấp).
