# Deploy ke server ThinkPad + domain Cloudflare (runbook)

Status: `PARTIAL`. Kode `STATICALLY_REVIEWED`, runtime `RUNTIME_UNVERIFIED`. Data sintetis saja.
Laporan implementasi lengkap (lokal, tidak dilacak git): `docs/implementasi/IMP-PROD-DEPLOY_SERVER_DOMAIN_REPORT.md`.

## 1. Arsitektur

| Jalur | Domain / alamat | Layanan | Publik? |
|---|---|---|---|
| Operator & perawat | `app.cdprojectdiagonal.web.id` | dashboard (BFF) -> backend | ya, login aplikasi |
| Keluarga (QR, jadwal) | `simrs.cdprojectdiagonal.web.id` | simrs-web | ya |
| Tablet HMI | `wss://ws.cdprojectdiagonal.web.id/ws/v1/deliveries` | gateway `medical-ws` | ya, tablet wajib pairing |
| Robot -> gateway | `ws://<IP-Tailscale-server>:8083/ws/v1/deliveries` | gateway | privat |
| Robot -> unggah peta | `http://<IP-Tailscale-server>:8082/api/v1/robot-maps/upload` | backend | privat, tanpa rute publik |

Port host hanya diikat ke `127.0.0.1` atau IP Tailscale server. UFW tidak melindungi port Docker; yang menentukan hanya alamat bind.

## 2. Pengamanan jalur publik (di kode)

- Gateway: `SI ROBOT` yang datang lewat proxy (header `cf-connecting-ip` / `x-forwarded-for`) wajib `data.token == ROBOT_SI_TOKEN`; kosong = ditolak. Robot langsung (LAN/tailnet) tidak berubah.
- BFF dashboard (`/api/proxy/...`): menolak `robot-maps/upload`, `hmi/device`, `voice/device` (404) dan meneruskan `x-forwarded-proto`.
- `compose.tunnel.yaml`: layanan `cloudflared` terpisah dari profile lokal, token dari `.env`.
- `backup-db.sh`: pg_dump harian kedua database, retensi 14 hari.
- Jangan ubah `V7__db_users.sql` (checksum Flyway). Ganti password akun demo langsung di database setelah stack hidup.
- `ALLOW_ROBOT_MOTION=false` di server sampai ada petugas di dekat robot.

## 3. Langkah di server

```bash
git clone https://github.com/finalProject-MedicalSoftware/medical-delivery-system.git && cd medical-delivery-system/simrs-dummy
# buat .env dari .env.example; semua rahasia acak: openssl rand -hex 32 (jangan di-commit, jangan dicetak)
docker compose -p medical-delivery-system -f compose.yaml --profile apps --profile ws up -d --build
```

Variabel penting di `.env`: `NEXTAUTH_URL`, `QR_BASE_URL` (https domain simrs), `PUBLIC_WS_URL` (wss domain ws), `NEVO_FORWARD_HEADERS_STRATEGY=framework`, `MEDICAL_WS_BIND` dan `MEDICAL_BACKEND_BIND` (IP Tailscale server), `ROBOT_SI_TOKEN`, `ROBOT_MAP_UPLOAD_ENABLED=true`, `ROBOT_MODE=real`.
Server sebaiknya: `HandleLidSwitch*=ignore`, mask `sleep/suspend.target`, `net.ipv4.ip_nonlocal_bind=1` (agar bind ke IP Tailscale tidak gagal saat boot).

## 4. Cloudflare Tunnel

1. Zero Trust -> Networks -> Tunnels -> Create tunnel (Cloudflared) -> salin token ke `CF_TUNNEL_TOKEN` di `.env`.
2. Public hostname: `app.` -> `http://dashboard:3000`, `simrs.` -> `http://simrs-web:3000`, `ws.` -> `http://medical-ws:8081`. Backend tidak dipublikasikan.
3. `docker compose -p medical-delivery-system -f compose.yaml -f compose.tunnel.yaml --profile apps --profile ws up -d cloudflared`

## 5. Robot dan tablet (butuh orang di dekat robot)

1. Pi harus bisa menjangkau server. Disarankan lewat Tailscale: gabungkan Pi ke tailnet server, lalu di `~/nevo_ros.env` isi `NEVO_WS_URI=ws://<IP-Tailscale-server>:8083/ws/v1/deliveries` dan `NEVO_UPLOAD_URL=http://<IP-Tailscale-server>:8082/api/v1/robot-maps/upload`. Alternatif `wss://ws.<domain>/...` dengan isi `~/nevo_ws_token` = `ROBOT_SI_TOKEN`, tetapi unggah peta tidak punya rute publik.
2. Cadangkan `~/nevo_ros.env` dan `~/nevo_ws_token` sebelum diubah, lalu `sudo -n systemctl restart nevo.service`.
3. Database server awalnya kosong: daftarkan robot `TFRB5` dan UI `TFUI5` di web, kirim ulang peta (ID peta lama tidak berlaku).
4. Tablet: Pengaturan -> Koneksi -> `wss://ws.<domain>/ws/v1/deliveries`, UI ID `TFUI5`, kode pairing 6 digit baru dari web (Pengaturan -> Sistem -> Pairing).
5. Gerak fisik: `ALLOW_ROBOT_MOTION=true` di `.env`, lalu `docker compose ... up -d medical-ws dashboard`. Hanya dengan petugas di dekat robot.

Rollback: hentikan `cloudflared`, kembalikan `~/nevo_ros.env` dari cadangan, restart `nevo.service`.

## 6. Belum terverifikasi

Tunnel, rute domain, `wss` dari tablet, SI robot bertoken lewat proxy, dan gabung tailnet Pi: `RUNTIME_UNVERIFIED`. Kapasitas server hanya perkiraan dari pemakaian di Mac (sekitar 1,1 GB RAM idle).
