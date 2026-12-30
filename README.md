# 💳 AngsuranKu

> 📄 **Metadata Rilis Terbaru:** [Lihat isi `version.json`](https://github.com/octalf/AngsuranKu/blob/version/version.json) • [Unduh APK Terbaru](https://github.com/octalf/AngsuranKu/releases/latest)
**AngsuranKu** adalah aplikasi pendataan dan pengelolaan tagihan angsuran anggota berbasis Android (HTML5/CSS3/Vanilla JS dalam WebView) dengan antarmuka mode gelap (*dark mode*) yang modern, cepat, dan berjalan sepenuhnya secara *offline-first* menggunakan `localStorage`.

---

## ✨ Fitur Utama

- **Manajemen Anggota & Tenor Otomatis:** Tambah anggota baru dengan pembagian jadwal jatuh tempo bulanan otomatis serta penggabungan tagihan jika nama dan tanggal jatuh tempo sama.
- **Dukungan Multi-Platform:** Mendukung pencatatan berbagai sumber tagihan (Shopee, Kredivo, TikTok, Akulaku, Pinjam Cash, maupun sumber kustom) lengkap dengan filter dan ringkasan per platform.
- **Pelacakan Pembayaran Parsial & Lunas:** Catat nominal yang baru dibayar per tagihan atau tandai lunas dalam satu ketukan dengan penguncian status otomatis.
- **Arsip Riwayat Lunas:** Anggota yang seluruh angsurannya telah lunas otomatis dipindahkan ke menu **Riwayat** dan dapat dipulihkan kapan saja.
- **Salin Ringkasan Teks (Siap Kirim WhatsApp):** Buat dan salin laporan rincian tagihan anggota secara rapi dalam satu klik.
- **Cadangan & Pemulihan Data (`.json`):** Ekspor dan impor data anggota aktif maupun riwayat lunas ke file JSON agar data tetap aman saat pindah perangkat.
- **Aktivasi Lisensi Otomatis:** Terintegrasi dengan Google Apps Script, Google Sheets, dan Webhook QRIS Saweria untuk verifikasi pembayaran otomatis berbasis ID Perangkat.

---

## 🛠️ Teknologi yang Digunakan

- **Frontend / WebView:** HTML5, CSS3, Vanilla JavaScript (`localStorage`)
- **Backend Verifikasi Lisensi:** Google Apps Script & Google Sheets API
- **Payment Webhook:** Saweria QRIS Integration
- **Build Android:** Gradle (`assembleLiteFcmRelease`) & `apksigner`

---

## 🚀 Cara Penggunaan Singkat

1. **Tambah Anggota:** Ketuk **+ Anggota**, isi nama, pilih sumber tagihan, tanggal jatuh tempo, nominal per bulan, dan jumlah bulan.
2. **Kelola Tagihan:** Ketuk kartu anggota untuk melihat progres pembayaran, mencatat cicilan masuk, menandai lunas, atau menambah transaksi baru.
3. **Bagikan Tagihan:** Ketuk ikon salin di samping nama anggota (atau tombol **Salin** pada grup platform) untuk menyalin rincian tagihan siap kirim.
4. **Backup Data:** Gunakan tombol **Ekspor / Pulihkan Cadangan Data** di halaman utama untuk menyimpan cadangan file `.json`.
