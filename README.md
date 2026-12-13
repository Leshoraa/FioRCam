# FioRCam

Aplikasi kamera ringan untuk FioRed OS (Android 9.0+) dengan antarmuka monokrom gelap, zoom digital 60 fps, panduan komposisi lengkap, dan kompresi video otomatis setelah merekam.

Dibuat oleh Fioren (Leshoraa).

## Screenshots

| Viewfinder 16:9 | Menu Guide (7 Mode) | Golden Spiral | Mode PRO & Fokus EV |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/viewfinder.png" width="210" alt="Viewfinder" /> | <img src="docs/screenshots/guides-menu.png" width="210" alt="Menu Guide" /> | <img src="docs/screenshots/golden-spiral.png" width="210" alt="Golden Spiral" /> | <img src="docs/screenshots/pro-mode.png" width="210" alt="Mode PRO" /> |

## Fitur Utama

- **Mode Pemotretan (`VIDEO`, `PHOTO`, `PRO`)** — Perpindahan mode lewat ketuk atau geser di area bawah layar.
- **Zoom 1.0x hingga 6.0x (60 fps)** — Mendukung ketuk cepat (`1x` / `2x`), geser horizontal pada kapsul zoom, dan cubit dua jari langsung di viewfinder. Zoom diterapkan identik pada pratinjau, foto, dan hasil rekaman video.
- **Perekaman Video & Auto-Compress** — Pilihan resolusi `480p`, `720p`, dan `1080p` dengan opsi stabilisasi (`EIS`), ganti kamera depan/belakang saat rekaman berjalan tanpa memutus video, serta kompresi otomatis di latar belakang (dengan indikator progres di header) agar ukuran file lebih kecil tanpa menurunkan resolusi atau frame rate.
- **7 Panduan Komposisi (`Settings -> Guide`)** — `OFF`, `3x3` (Rule of Thirds), `Phi` (Golden Ratio), `Spiral` (Golden Spiral), `Lines` (Leading Lines & Dynamic Symmetry), `Cinema` (2.39:1 + Action/Title Safe), dan `1:1` (Square Crop).
- **Kontrol PRO & Pencahayaan** — Pengaturan `EV` (juga bisa digeser naik-turun setelah mengetuk titik fokus), `White Balance` (`AUTO`, `DAY`, `CLOUD`, `WARM`), filter `B&W`, `HDR`, dan `Flash` (`OFF`, `AUTO`, `ON` / torch di mode video).
- **Timer Semua Mode** — Pilihan `OFF`, `3s`, `5s`, dan `10s` yang aktif untuk foto, PRO, maupun mulai merekam video.

## Cara Pakai Singkat

- **Ganti Mode:** Ketuk label `VIDEO / PHOTO / PRO` atau geser kiri/kanan di area bawah layar.
- **Zoom:** Ketuk `1x` / `2x`, geser kapsul zoom ke kanan/kiri (`1.0x–6.0x`), atau cubit dua jari di layar.
- **Fokus & Eksposur:** Ketuk area viewfinder untuk fokus, lalu geser naik/turun untuk menaikkan atau menurunkan kecerahan (`EV`).
- **Batalkan Timer:** Ketuk tombol shutter kembali saat hitung mundur berjalan.
- **Ganti Kamera Saat Merekam:** Ketuk tombol flip di kanan bawah saat video sedang direkam.
- **Atur Panduan, Kecepatan Zoom & Kompresi:** Buka ikon `⚙` di pojok kanan atas untuk memilih `Guide`, mengatur kecepatan `Zoom` (`180ms`–`620ms`), mengaktifkan filter `B&W`, atau menghidupkan/mematikan `Compress`.

## Penyimpanan & Persyaratan

- **Lokasi Hasil:** `/sdcard/DCIM/FioRCam/`
  - Foto: `FIOR_IMG_yyyyMMdd_HHmmss.jpg`
  - Video: `FIOR_VID_yyyyMMdd_HHmmss.mp4`
- **Minimum OS:** Android 9.0 Pie (API 28)
- **Izin:** Kamera, Mikrofon, dan Penyimpanan
