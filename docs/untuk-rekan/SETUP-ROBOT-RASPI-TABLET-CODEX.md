# Setup uji robot asli: laptop Windows + Raspberry Pi + tablet HMI (untuk Codex)

Dokumen ini untuk teman yang menjalankan stack di **laptop Windows** dan ingin Codex membantu menyambungkan Raspberry Pi robot (TFRB5) dan tablet HMI (TFUI5). Semua perintah memakai data sintetis. Robot fisik hanya boleh dijalankan **saat ada orang di dekat robot** yang siap menekan Stop.

> **Peringatan:** repo ini publik. Password SSH di bawah ikut terlihat publik. Ganti password setelah uji (`passwd` di Raspi).

## 1. Peta jaringan

Semua perangkat harus ada di **satu hotspot yang sama: `arcanist`** (laptop Windows, Raspberry Pi robot, tablet). Password hotspot minta ke pemilik hotspot, bukan di dokumen ini.

| Perangkat | Alamat | Catatan |
|---|---|---|
| Laptop Windows | berubah tiap jaringan (cek §3) | menjalankan Docker: gateway `8083`, backend `8082`, dashboard `3100` |
| Raspberry Pi robot | berubah tiap jaringan (cek §2) | user `nevo`, hostname `nevo` |
| Tablet (ADVAN TAB A10) | berubah | membuka `ws://<IP-laptop>:8083/ws/v1/deliveries` |

IP **selalu bisa berubah** saat ganti hotspot. Kalau robot atau tablet tidak tersambung, hampir selalu karena alamat laptop di robot/tablet sudah usang.

## 2. SSH ke Raspberry Pi

Windows 10/11 sudah punya klien OpenSSH (PowerShell).

1. Sambungkan laptop ke hotspot `arcanist`.
2. Cari IP Pi. Coba berurutan sampai ketemu:
   - `ping nevo.local`
   - `arp -a`, lalu cari alamat yang baru muncul di subnet yang sama dengan laptop
   - lihat daftar klien di pengaturan hotspot
3. Masuk:

```powershell
ssh nevo@<IP-RASPI>
```

- **User:** `nevo`
- **Password:** `123` (sementara untuk uji; ganti setelahnya)

Perintah yang boleh dijalankan tanpa password sudo di Pi: `sudo -n systemctl restart|stop|start nevo.service`.

## 3. Cek IP laptop Windows

Di PowerShell **laptop**:

```powershell
ipconfig
```

Ambil `IPv4 Address` dari adapter Wi-Fi yang tersambung ke `arcanist` (contoh `10.124.29.160`). Itu `<IP-LAPTOP>` di seluruh dokumen ini.

Buka port di Windows Defender Firewall (PowerShell **Administrator**, sekali saja):

```powershell
New-NetFirewallRule -DisplayName "NEVO gateway 8083" -Direction Inbound -Protocol TCP -LocalPort 8083 -Action Allow
New-NetFirewallRule -DisplayName "NEVO backend 8082" -Direction Inbound -Protocol TCP -LocalPort 8082 -Action Allow
```

Pastikan di `simrs-dummy/.env` (file ini tidak di-commit):

```
ROBOT_MODE=real
ALLOW_ROBOT_MOTION=true
MEDICAL_WS_BIND=0.0.0.0
MEDICAL_BACKEND_BIND=0.0.0.0
ROBOT_MAP_UPLOAD_ENABLED=true
NEVO_HOME_BASE=0,0,0
```

`NEVO_HOME_BASE` adalah pose homebase `x,y,yaw` di peta; `0,0,0` = titik awal peta uji. Setelah mengubah `.env`, bangun ulang (§6).

## 4. Arahkan robot ke laptop ini

Robot membaca alamat server dari **`~/nevo_ros.env`** di Pi. Kode robot tidak diubah. Hanya dua baris ini yang disesuaikan, dengan IP laptop:

```
NEVO_WS_URI=ws://<IP-LAPTOP>:8083/ws/v1/deliveries
NEVO_UPLOAD_URL=http://<IP-LAPTOP>:8082/api/v1/robot-maps/upload
```

Edit di Pi:

```bash
nano ~/nevo_ros.env        # ganti IP pada dua baris di atas
sudo -n systemctl restart nevo.service
```

Service butuh sekitar 1 menit sampai robot siap (tahap cek sensor dan peta). Cek tersambung ke gateway (di laptop, folder `simrs-dummy`):

```powershell
docker logs --since 2m medical-delivery-system-medical-ws-1 2>&1 | Select-String "robot cocok"
```

Harus ada `robot cocok dengan registry ... TFRB5`.

### Pastikan Pi memakai variabel itu

Dua launch file di Pi sudah dibuat membaca variabel tersebut (percobaan 2026-12-17). Cek:

```bash
grep -n "NEVO_WS_URI" ~/nevo_launch_robot.sh ~/nevo/src/nevo-dev/nevo_bot/launch/launch_robot.launch.py
grep -n "NEVO_UPLOAD_URL" ~/nevo/src/nevo_robot_api/launch/robot_api.launch.py
```

Bila kosong, tambahkan pembacaan `EnvironmentVariable` seperti di cadangan `~/uji_bak_2026-12-17/` (berisi versi **asli** sebelum diubah). Tanpa itu robot tetap memakai server awal (`wss://tifa-ws.forgixrobotic.com`).

### Kembali ke konfigurasi awal

```bash
cp ~/uji_bak_2026-12-17/nevo_ros.env ~/nevo_ros.env
sudo -n systemctl restart nevo.service
```

## 5. Setup tablet HMI

Tablet harus tersambung ke hotspot `arcanist` yang sama.

1. **Pasang aplikasi.** Bangun APK dari folder `medical-hmi` (butuh JDK 21 dan Android SDK):

```powershell
cd medical-hmi
npm install
npm run android:apk
```

   APK ada di `medical-hmi/android/app/build/outputs/apk/debug/app-debug.apk`. Pasang lewat USB:

```powershell
adb install -r android\app\build\outputs\apk\debug\app-debug.apk
```

   (atau salin file APK ke tablet dan buka manual).
2. **Buka Mode Perawat.** Tahan sudut kanan atas layar 2 detik (atau ketuk 5 kali), lalu masukkan PIN. PIN bawaan **`1234`**.
3. **Pengaturan → Koneksi:**
   - Transport: **Gateway**
   - Alamat: `ws://<IP-LAPTOP>:8083/ws/v1/deliveries`
   - UI ID: `TFUI5`
4. **Pairing dengan kode 6 digit:**
   - Di web `http://localhost:3100` login sebagai OPERATOR, buka **Pengaturan → Sistem → Pairing**, buat kode (berlaku 24 jam, sekali pakai).
   - Ketik kode itu di tablet (Pengaturan → Koneksi).
   - Di log gateway harus muncul `UI terdaftar (SI, device): TFUI5`.
5. Tablet akan menampilkan wajah. Saat robot menyala, tablet menampilkan layar persiapan "Bersiap" lalu kembali ke wajah.

Kalau alamat laptop berubah, ulangi langkah 3 dengan IP baru. Pairing tidak perlu diulang kalau UI ID sama.

## 6. Bangun ulang dan urutan restart (penting)

Dari folder `simrs-dummy` di laptop:

```powershell
docker compose -p medical-delivery-system -f compose.yaml --profile "*" up -d --build medical-backend medical-ws dashboard
```

**Setelah backend atau gateway dibangun ulang, restart service robot** (`sudo -n systemctl restart nevo.service` di Pi). Robot mendaftar ke gateway sekali saat menyala. Kalau saat itu backend belum siap, pendaftaran ditolak dan robot tampak offline, perintah gagal dengan "robot tidak terhubung".

## 7. Aturan uji yang sudah terbukti di lapangan

- **Jangan tekan tombol Homebase di antara misi.** Tombol itu meninggalkan sisa status di kode robot, sehingga misi berikutnya bisa tidak pulang sendiri di akhir. Kalau sudah terlanjur, `sudo -n systemctl restart nevo.service`. Robot tidak punya cara membersihkan status itu tanpa restart.
- Robot hanya menerima perintah gerak saat IDLE. Selesaikan dulu konfirmasi "obat sudah diserahkan" di tablet.
- Kalau hotspot tablet putus saat serah-terima, robot menunggu konfirmasi tanpa batas waktu. Tablet mengirim ulang konfirmasi otomatis sampai tersambung (maks 3 menit). Tunggu tablet tersambung kembali.
- Batalkan misi yang macet dari web sebagai **Perawat** (Misi → Lihat detail → Batalkan misi), jangan lewat database.
- Mode Perawat di tablet punya tombol **"Lewati penjelasan (langsung ke QR informasi)"** untuk mempercepat uji.
- Jangan pernah mengubah kode navigasi robot untuk uji ini.

## 8. Prompt siap tempel untuk Codex

```
Saya menjalankan stack medical-delivery-system di laptop Windows. Baca docs/untuk-rekan/SETUP-ROBOT-RASPI-TABLET-CODEX.md.

Tugasmu, berurutan:
1. Jalankan `ipconfig` di laptop ini, ambil IPv4 adapter Wi-Fi yang tersambung ke hotspot "arcanist". Itu <IP-LAPTOP>.
2. Cari IP Raspberry Pi robot di jaringan yang sama (ping nevo.local, arp -a). Tampilkan kandidatnya dan minta saya konfirmasi sebelum lanjut.
3. SSH ke nevo@<IP-RASPI> (password ada di dokumen). Di Pi, ubah HANYA dua baris NEVO_WS_URI dan NEVO_UPLOAD_URL di ~/nevo_ros.env agar memakai <IP-LAPTOP>. Jangan ubah kode navigasi robot dan jangan sentuh file lain. Cadangkan dulu file asli.
4. Tampilkan hasil perubahan, lalu tanya saya apakah service robot boleh direstart. Hanya setelah saya setuju: `sudo -n systemctl restart nevo.service`.
5. Periksa log gateway (docker logs medical-delivery-system-medical-ws-1) apakah muncul "robot cocok dengan registry ... TFRB5".
6. Beri tahu saya alamat yang harus saya isi di tablet: ws://<IP-LAPTOP>:8083/ws/v1/deliveries dan UI ID TFUI5.

Aturan: jangan menjalankan perintah yang menggerakkan robot, jangan menampilkan isi file ~/nevo_ws_token atau token apa pun, jangan commit file .env, dan hentikan kerja bila ada yang tidak sesuai dokumen.
```
