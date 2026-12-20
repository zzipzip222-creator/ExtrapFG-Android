# ExtrapFG-Android

Aplikasi **native Android GPU Frame Generation** berbasis **OpenGL ES 3.0** yang menggunakan **Full Zero-Buffer Extrapolation** — dirancang khusus agar memiliki **0 frame buffer delay** (tanpa menahan frame masa depan seperti interpolation).

---

## ⚡ Cara Kerja: Full Extrapolation (0 Frame Queue Delay)

Frame generation tradisional (**interpolation**) harus menunggu frame `N+1` selesai dirender sebelum membuat frame tengah `N+0.5`, sehingga menambah **+1 frame delay (+16.7 ms hingga +33.3 ms input lag)**.

**ExtrapFG** menggunakan **multi-scale GPU optical flow extrapolation**:
1. Saat frame asli `F_t` tiba, frame tersebut **langsung ditampilkan tanpa antrean (`α = 0.0`)**.
2. Pyramid Luma/Sobel 3-level (`1/8 → 1/4 → 1/2`) menghitung vektor gerak (`mv`) dengan *non-linear signed sqrt RGBA8 encoding* (presisi sub-pixel tinggi tanpa ketergantungan ekstensi float FBO).
3. Pada *vsync* antara (`t_vsync` sebelum frame berikutnya tiba), **hanya Pass 4 (single fullscreen quad warp)** yang dijalankan dengan faktor fase adaptif:
   ```
   α = clamp((t_vsync - t_latest) / Δt_ema, 0.0, α_max)
   ```
4. Dilengkapi perlindungan artefak real-time:
   - **2-iteration fixed-point backward gather** + *foreground lead-edge capture*
   - **Quadratic Kinematic Acceleration** (`v·α + 0.5·a·α²` teredam untuk gerakan melengkung)
   - **Static HUD / Text Guard** (mencegah crosshair, minimap, dan subtitle ikut melengkung)
   - **Disocclusion & Temporal Consistency Fallback** (kembali mulus ke `F_t` pada area baru terbuka)
   - **Stall-free GPU Scene-Cut Detector** (tanpa `glReadPixels` atau `glFinish`!)
   - **Opsional CAS-style edge-safe sharpening** pada profil *Sharp Quality*

### Catatan Kejujuran Teknis ("No Delay 100%")
- **Algorithmic Frame-Queue / Buffer Delay**: **0 frame (0 ms)** — tidak ada frame yang ditahan.
- **Physical GPU Execution Time**: Secara fisika, kalkulasi shader tetap memerlukan waktu eksekusi nyata di GPU HP (umumnya **~1–4 ms** tergantung SoC/resolusi).

---

## 📱 3 Mode Aplikasi

1. **Lab Demo & Benchmark** — Adegan sintetis 30 FPS (dapat diatur 15/20/30/45/60 FPS) diekstrapolasi langsung ke refresh rate penuh layar (60 / 90 / 120 / 144 Hz). Tersedia **A/B Split Screen**, **Optical Flow HSV**, **Confidence Heatmap**, dan **uji sentuh langsung** + mode perbandingan `INTERP +1F` untuk merasakan langsung beda latensinya.
2. **Pemutar Video Extrapolation** — Pilih video lokal (24/30 FPS) lewat *Storage Access Framework* tanpa izin storage tambahan, diputar *zero-copy* lewat `SurfaceTexture` → `GL_TEXTURE_EXTERNAL_OES`.
3. **Live Screen / Game Overlay** — Menggunakan `MediaProjection` Foreground Service (patuh **Android 14+**):
   - Pada **Android 14+**, otomatis menawarkan pilihan **"Satu aplikasi"** (*single-app capture*) agar overlay tidak merekam dirinya sendiri.
   - Pada **Android 12+**, opasitas *passthrough overlay* dibatasi otomatis di bawah `maximumObscuringOpacityForTouch` (maks ~78%) agar **sentuhan game tetap lolos tanpa diblokir oleh proteksi tapjacking OS**.
   - Tersedia **Jendela Preview Melayang** untuk Android ≤ 13 atau capture seluruh layar.

---

## 📥 Download & Build APK lewat GitHub

Repository ini dilengkapi **GitHub Actions CI/CD** (`.github/workflows/android-build.yml`) yang otomatis:
1. Menjalankan unit test JVM (`./gradlew testDebugUnitTest`)
2. Membangun `ExtrapFG-release.apk` (langsung siap di-install) dan `ExtrapFG-debug.apk`
3. Mengunggah artifact di tab **Actions** dan mempublikasikan **GitHub Release** pada setiap tag `v*`

### Build Lokal
```bash
git clone https://github.com/zzipzip222-creator/ExtrapFG-Android.git
cd ExtrapFG-Android
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

Hasil APK:
- `app/build/outputs/apk/release/app-release.apk`
- `app/build/outputs/apk/debug/app-debug.apk`

---

## ⚙️ Struktur Proyek

- `app/src/main/java/com/extrapfg/app/engine/`
  - `ExtrapolationShaders.kt` — Multi-pass GLSL ES 3.00 optical flow & extrapolation shader suite
  - `ExtrapolationGLPipeline.kt` — Ping-pong FBO manager & zero-copy OES ingest
  - `ExtrapolationScheduler.kt` — Zero-buffer adaptive phase scheduler, EMA FPS, refresh selector & opacity resolver
  - `EngineRenderThread.kt` — High-priority `Choreographer` vsync-locked render thread
  - `EglCore.kt` — EGL14 OpenGL ES 3.0 context & window surface manager
  - `DisplayModeHelper.kt` — Display mode & Android 12+ `InputManager` helper
- `app/src/main/java/com/extrapfg/app/service/OverlayProjectionService.kt` — Foreground `MediaProjection` service + passthrough overlay + draggable HUD pill
- `app/src/main/java/com/extrapfg/app/ui/` — `MainActivity`, `EngineActivity`, `SettingsActivity`
