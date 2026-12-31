<div align="center">

  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="ShellVerseID Logo" width="120" height="120" style="border-radius: 28px;" />

  # ShellVerseID

  ### *Workspace AI agent lengkap, langsung dari HP Android lu.*

  **Chat sama coding agent, edit project, jalanin perintah Linux beneran, dan preview web server — semua dari kantong lu.**

  <br />

  [![Android 9+](https://img.shields.io/badge/Android-9%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](#syarat-perangkat)
  [![ARM64](https://img.shields.io/badge/CPU-ARM64-00E5FF?style=flat-square)](#syarat-perangkat)
  [![Bahasa Indonesia](https://img.shields.io/badge/Bahasa-Indonesia-FF2E88?style=flat-square)](#fitur)
  [![MIT License](https://img.shields.io/badge/License-MIT-8B5CF6?style=flat-square&logo=opensourceinitiative&logoColor=white)](LICENSE)

</div>

<br />

---

## Apa ini?

ShellVerseID adalah aplikasi Android yang mengubah HP lu jadi workspace pengembangan bertenaga AI. Di dalamnya ada lingkungan Linux (Ubuntu via PRoot) yang jalan langsung di perangkat, lengkap dengan terminal, editor file, dan beberapa AI agent yang bisa bantu nulis, memperbaiki, dan menjalankan kode — tanpa perlu laptop, tanpa perlu server.

Aplikasi ini dikembangkan dan dikelola oleh **[@hekihrdyns](https://github.com/shellverseid)**.

## Fitur

### 🤖 Empat agent dalam satu aplikasi

| Agent | Keterangan |
|---|---|
| **OpenCode** | Coding agent utama. Dukung banyak provider: Anthropic, OpenAI-compatible, OpenRouter, DeepSeek, Kimi, NVIDIA NIM, dan custom endpoint. |
| **DeepSeek** | Agent bawaan untuk model DeepSeek. |
| **Antigravity** | Agent alternatif dengan runtime-nya sendiri. |
| **Import GGUF** | AI lokal offline pakai llama.cpp. Import file model `.gguf` punya lu sendiri, chat jalan 100% di perangkat tanpa internet dan tanpa API key. |

### 🐧 Linux beneran di HP

- Lingkungan Ubuntu via PRoot — `apt`, Node.js, Python, Git, dan toolchain lain bisa dipasang.
- Terminal interaktif penuh.
- Editor file bawaan dengan perlindungan dari file biner dan file kegedean.
- Preview web server lokal langsung dari aplikasi.

### 🔑 API key aman

- API key disimpan terenkripsi pakai Android Keystore (AES-GCM), bukan teks biasa.
- Key terikat per endpoint — key untuk satu provider tidak akan kepakai ke provider lain.
- Backup terenkripsi (PBKDF2 + AES-256-GCM) buat mindahin data dengan aman.

### 🧩 Skills & MCP

- Katalog skills siap pasang buat nambah kemampuan agent (debugging, code review, frontend design, dan banyak lagi).
- Dukungan MCP server lokal maupun remote.

### 🌏 Bahasa Indonesia

Antarmuka tersedia dalam Bahasa Indonesia penuh, selain Inggris dan bahasa lainnya.

### 🎨 Tampilan

Tema gelap galaxy dengan gradasi pink → ungu → cyan.

## Syarat perangkat

- Android 9 (API 28) atau lebih baru
- CPU **ARM64** (hampir semua HP modern)
- RAM 4 GB ke atas disarankan; buat model GGUF lokal, makin besar RAM makin enak (model 3–8B kuantisasi Q4 adalah titik manisnya)
- Ruang kosong beberapa GB buat runtime Linux dan toolchain

## Cara pakai

1. Install APK ShellVerseID.
2. Ikuti setup awal — aplikasi akan mengunduh dan memasang runtime Linux (sekali saja).
3. Pilih agent favorit lu:
   - **OpenCode / DeepSeek / Antigravity** → masukkan API key provider lu di dalam aplikasi. Key tidak pernah dikirim ke mana-mana selain ke provider yang lu pilih.
   - **Import GGUF** → pilih file model `.gguf` dari penyimpanan HP, lalu langsung chat offline.
4. Bikin atau buka project, lalu mulai ngoding bareng agent.

> [!IMPORTANT]
> **Catatan keamanan**
> Lingkungan Linux di ShellVerseID jalan via PRoot di dalam sandbox Android. Ini bukan batas keamanan sekelas virtual machine. Hanya jalankan project dan dependensi yang lu percaya, dan jangan pernah membagikan API key lu ke siapa pun.

## Build dari source

Butuh JDK 17 dan Android SDK (platform 36, build-tools 36.0.0, CMake 3.22.1, NDK 28.2.13676358).

```bash
git clone --recurse-submodules https://github.com/shellverseid/ShellVerseID.git
cd ShellVerseID
./gradlew assembleOnlineRelease
```

Varian build:

| Varian | Perintah | Keterangan |
|---|---|---|
| Online | `assembleOnlineRelease` | Build utama, runtime diunduh saat setup. |
| GGUF clone | `assembleGgufRelease` | Bisa dipasang berdampingan dengan build utama (package berbeda, nama tetap ShellVerseID). |
| Offline | `assembleOfflineRelease` | Runtime dibundel di dalam APK. |

Setiap push ke branch `main` otomatis dibuild oleh GitHub Actions dan APK-nya tersedia sebagai artifact di tab **Actions**.

## Kredit

ShellVerseID dibangun di atas fondasi open-source [Mobile Harness](https://github.com/techjarves/Mobile-Harness) dan [llama.cpp](https://github.com/ggml-org/llama.cpp). Terima kasih buat para kontributornya. 🙏

## Lisensi

[MIT](LICENSE) — bebas dipakai, diubah, dan disebarkan, selama pemberitahuan lisensinya tetap disertakan.
