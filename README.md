# SocksVPN Lite (hev-socks5-tunnel + Pure Java Android)

Versi super ringan khusus **arm64-v8a** tanpa runtime Go/gVisor, tanpa Jetpack Compose, dan tanpa library AndroidX.

## Fitur
- Engine C `hev-socks5-tunnel` + `mapdns` (DNS jalan baik di SOCKS5 TCP maupun TCP+UDP)
- Auto Gateway Wi-Fi / IP Manual + Port custom
- Quick Settings Tile di panel notifikasi
- Uji Ping dengan **handshake SOCKS5 asli** (membedakan SOCKS5 valid vs port non-SOCKS5/transparent proxy)
- Auto-reconnect saat berpindah Wi-Fi atau gateway DHCP berubah
- Build Release R8 (`minifyEnabled` + `shrinkResources`)

## Build via GitHub Actions
1. Ekstrak zip ini dan *push* ke repository GitHub (pastikan folder `.github` ikut terunggah).
2. Buka tab **Actions** → **Build SocksVPN Lite APK** → **Run workflow**.
3. Unduh APK dari **Artifacts → SocksVPN-Lite-arm64**.

## Catatan Infinix (Android 13)
- **Uninstall versi lama dulu** sebelum memasang versi ini (berbeda signature dan versi).
- Izinkan notifikasi dan koneksi VPN saat pertama kali klik **Enable**.
- Atur baterai aplikasi ke **Tidak dibatasi** agar XOS tidak mematikan service di background.

## Pembaruan v2.1
- `TProxyNative` menangkap error `System.loadLibrary()` ke field `LOAD_ERROR` sehingga pesan error asli tetap tampil walau tombol **Enable** ditekan berulang kali.
- `safeMsg()` menampilkan nama class exception, pesan, dan rantai *cause* (maksimal 2 level); pill status membungkus hingga 4 baris dan berwarna merah saat error.
- `jni/Application.mk` menghapus `APP_LDFLAGS` yang tidak diperlukan.
- Workflow GitHub Actions otomatis memilih mode `PKGNAME`/`CLSNAME` (`make` variable vs `APP_CFLAGS`), mencetak `Android.mk` + baris JNI `hev-jni.c`, serta memverifikasi `libhev-socks5-tunnel.so` (`JNI_OnLoad`, package, class, dan method) tanpa jebakan `SIGPIPE`.
