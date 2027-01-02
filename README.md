<div align="center">

  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="Logo ShellVerseID" width="120" height="120" style="border-radius: 28px;" />

  # ShellVerseID

  Workspace pengembangan berbasis AI agent untuk Android.

  [![Android 9+](https://img.shields.io/badge/Android-9%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](#persyaratan)
  [![ARM64](https://img.shields.io/badge/CPU-ARM64-00E5FF?style=flat-square)](#persyaratan)
  [![MIT License](https://img.shields.io/badge/License-MIT-8B5CF6?style=flat-square&logo=opensourceinitiative&logoColor=white)](LICENSE)

</div>

## Tentang

ShellVerseID adalah aplikasi Android yang menyediakan lingkungan pengembangan lengkap di perangkat seluler. Aplikasi ini menjalankan distribusi Linux (Ubuntu) melalui PRoot, dilengkapi terminal interaktif, editor berkas, dan beberapa AI agent untuk membantu penulisan, peninjauan, dan eksekusi kode secara langsung dari perangkat.

Dikembangkan dan dikelola oleh [@hekihrdyns](https://github.com/shellverseid).

## Fitur

### Agent

| Agent | Deskripsi |
|---|---|
| OpenCode | Coding agent utama dengan dukungan multi-provider: Anthropic, endpoint OpenAI-compatible, OpenRouter, DeepSeek, Kimi, NVIDIA NIM, dan custom endpoint. |
| DeepSeek | Agent untuk model DeepSeek. |
| Antigravity | Agent alternatif dengan runtime tersendiri. |
| Import GGUF | Inferensi model lokal secara offline menggunakan llama.cpp. Pengguna mengimpor berkas model `.gguf` sendiri; pemrosesan berjalan sepenuhnya di perangkat tanpa koneksi internet maupun API key. |

### Lingkungan Linux

- Ubuntu melalui PRoot, dengan dukungan `apt` untuk instalasi paket dan toolchain (Node.js, Python, Git, dan lain-lain).
- Terminal interaktif.
- Editor berkas dengan perlindungan terhadap berkas biner dan berkas berukuran besar.
- Pratinjau server web lokal dari dalam aplikasi.

### Keamanan kredensial

- API key disimpan terenkripsi menggunakan Android Keystore (AES-GCM).
- Setiap key terikat pada endpoint-nya; key untuk satu provider tidak digunakan pada provider lain.
- Cadangan data terenkripsi (PBKDF2-HMAC-SHA256 dan AES-256-GCM).

### Ekstensibilitas

- Katalog skills yang dapat dipasang untuk memperluas kemampuan agent.
- Dukungan MCP server, baik lokal maupun remote.
- Browser ringan bawaan berbasis WebView Android yang tersedia untuk agent melalui MCP (`browser_open`, `browser_read`, `browser_click`, `browser_fill`, `browser_screenshot`), tanpa mesin browser tambahan di dalam APK.
- Ingatan jangka panjang agent melalui MCP (`memory_save`, `memory_search`, `memory_list`, `memory_update`, `memory_delete`): fakta, preferensi, dan keputusan disimpan di penyimpanan internal perangkat, dengan cakupan global dan per proyek, dapat dilihat, diedit, dan dihapus dari Pengaturan. Kredensial ditolak dan tidak pernah disimpan.
- Mode berpikir Otomatis/Cepat/Seimbang/Mendalam per obrolan melalui chip di atas kotak prompt, dengan default yang dapat diatur di Pengaturan. Mode diterjemahkan ke pengaturan reasoning masing-masing agent sejauh provider dan model mendukungnya; model yang tidak mendukung parameter tersebut mengabaikannya.

### Lainnya

- Antarmuka tersedia dalam Bahasa Indonesia, Inggris, dan beberapa bahasa lain.
- Tema gelap dengan aksen gradasi pink, ungu, dan cyan.

## Persyaratan

- Android 9 (API 28) atau lebih baru
- Arsitektur CPU ARM64
- RAM minimal 4 GB (disarankan); untuk model GGUF lokal, kapasitas RAM yang lebih besar memungkinkan model yang lebih besar, dengan model 3–8B terkuantisasi Q4 sebagai rekomendasi umum
- Ruang penyimpanan kosong beberapa GB untuk runtime Linux dan toolchain

## Penggunaan

1. Pasang APK ShellVerseID.
2. Selesaikan penyiapan awal; aplikasi akan mengunduh dan memasang runtime Linux satu kali.
3. Pilih agent yang akan digunakan:
   - OpenCode, DeepSeek, atau Antigravity: masukkan API key provider di dalam aplikasi. Key hanya dikirim ke provider yang dipilih pengguna.
   - Import GGUF: pilih berkas model `.gguf` dari penyimpanan perangkat untuk memulai percakapan offline.
4. Buat atau buka proyek, kemudian mulai bekerja dengan agent.

> [!IMPORTANT]
> Lingkungan Linux pada ShellVerseID berjalan melalui PRoot di dalam sandbox Android dan bukan merupakan batas keamanan setara mesin virtual. Jalankan hanya proyek dan dependensi yang tepercaya, dan jangan membagikan API key kepada pihak lain.

## Membangun dari kode sumber

Prasyarat: JDK 17 dan Android SDK (platform 36, build-tools 36.0.0, CMake 3.22.1, NDK 28.2.13676358).

```bash
git clone --recurse-submodules https://github.com/shellverseid/ShellVerseID.git
cd ShellVerseID
./gradlew assembleOnlineRelease
```

Varian build yang tersedia:

| Varian | Perintah | Deskripsi |
|---|---|---|
| Online | `assembleOnlineRelease` | Build utama; runtime diunduh pada saat penyiapan awal. |
| GGUF | `assembleGgufRelease` | Dapat dipasang berdampingan dengan build utama (application ID berbeda, nama aplikasi sama). |
| Offline | `assembleOfflineRelease` | Runtime disertakan di dalam APK. |

Setiap push ke branch `main` dibangun secara otomatis melalui GitHub Actions; APK hasil build tersedia sebagai artifact pada tab Actions.

## Kredit

ShellVerseID dibangun di atas proyek open-source [Mobile Harness](https://github.com/techjarves/Mobile-Harness) dan [llama.cpp](https://github.com/ggml-org/llama.cpp).

## Lisensi

Proyek ini dilisensikan di bawah [MIT License](LICENSE).
