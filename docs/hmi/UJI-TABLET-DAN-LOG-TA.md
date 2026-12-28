# Uji tablet sekali jalan dan mengambil log untuk TA

Log hanya terisi dari misi robot yang sebenarnya. Demo di komputer pengembang tidak dicatat, dan APK di tablet tidak
memuat menu demo. Gunakan pasien sintetis.

## Sebelum mulai

1. Robot dan tablet menyala dan tersambung (Mode Perawat → Pengaturan → Koneksi).
2. Izin gerak robot di server (`ALLOW_ROBOT_MOTION`) dinyalakan dengan sengaja, area kosong, dan ada orang di dekat
   tombol henti. Selama izin ini `false`, robot tidak akan berangkat.
3. Tidak ada misi lama yang masih berjalan.

## Satu kali uji

| Langkah | Di mana | Yang dicatat |
|---|---|---|
| 1. Kirim satu pasien | Web, menu Misi (akun Perawat) | waktu kirim, ruangan, pengiriman ke berapa |
| 2. Robot berangkat lalu tiba | robot | waktu berangkat dan tiba |
| 3. Pindai gelang bila diminta | tablet | cocok atau tidak, jumlah salah pindai |
| 4. Dengarkan penjelasan obat, coba Ulangi | tablet | lama penjelasan, jumlah ulang |
| 5. Ambil obat, lalu konfirmasi | tablet | hasil dan cara konfirmasi |

Ulangi untuk skenario lain: gelang salah, obat tidak diambil, panggil perawat, dan misi dibatalkan.

## Mengambil log

| Log | Lokasi | Isi |
|---|---|---|
| Rekap pengiriman | Web → Log Aktivitas → Log Aktivitas → **Unduh rekap CSV** | satu baris per tujuan: robot dan hasil tablet |
| Interaksi pasien | Web → Log Aktivitas → Interaksi Pasien → **Unduh CSV** | satu baris per tujuan: detail di tablet |
| Riwayat satu permintaan | SIMRS → Pengantaran → pilih permintaan | tiap perjalanan dan statusnya |
| Pesan mentah | Tablet → Mode Perawat → Pengaturan → Diagnostik | 40 pesan terakhir, hilang saat aplikasi ditutup |

CSV memakai jam WIB, pemisah titik koma, dan maksimal 1000 baris terbaru.

## Membaca angkanya

- `detik_sejak_robot_berangkat` dihitung sejak robot memulai rute. Untuk tujuan ke-2 dan seterusnya, angka ini memuat
  waktu di tujuan sebelumnya. Untuk waktu tempuh murni, pakai baris dengan `urutan_tujuan` 1.
- Di SIMRS, hasil ini muncul sebagai "Dikonfirmasi di Tablet" atau "Obat Tidak Diambil". Obat yang tidak diambil bisa
  dikirim ulang setelah ditandai di dashboard SIMRS.
- Layar menampilkan nama robot (NEVO); CSV tetap memuat ID robot (TFRB5).
- "Dikonfirmasi diambil" berarti konfirmasi di tablet, bukan bukti obat sudah diminum.
- Hasil tablet kosong berarti tablet tidak mengirim laporan untuk tujuan itu.
- Kolom `simulasi` harus `tidak` untuk data uji robot.
