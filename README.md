# PureStereo EQ — Global Dual-Channel (L & R) Uncompressed Android Equalizer

Aplikasi **Equalizer Global (System-Wide) Android** bergaya **Poweramp Equalizer AMOLED** (tanpa knop putar) dengan pemrosesan **2 Jalur Stereo Kiri (Left) & Kanan (Right) terpisah**, **64-bit Double-Precision Biquad Synthesis**, dan **0% Kompresi Dinamis**.

## Keunggulan Utama Arsitektur Audio
1. **Independent Left (Ch 0) & Right (Ch 1) DSP (`DynamicsProcessing`)**:
   - Memakai `DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION` dengan **64 sub-band per channel** (`64 Left + 64 Right = 128 band internal`).
   - Empat mode kontrol stereo langsung: **`L+R` (Linked)**, **`LEFT`**, **`RIGHT`**, dan **`L | R` (Dual Split Fader berdampingan)**.
2. **100% Tanpa Kompresi (`Zero-Compression Pipeline`)**:
   - Tahap `MBC` (*Multi-Band Compressor*) dan `PostEQ` dinonaktifkan penuh pada konstruksi pipeline C++ Android (`mbcInUse = false`, `postEqInUse = false`).
   - `Limiter` dimatikan secara default (`isEnabled = false`).
   - **Auto-Preamp Headroom Guard** menghitung puncak penguatan positif tertinggi dari respons komposit L & R, lalu menurunkan `InputGain` secara linear agar sinyal tidak pernah melewati `0.0 dBFS` (anti-*clipping* tanpa merusak *dynamic range* dan menjaga keseimbangan *stereo imaging* L/R).
3. **Transisi Frekuensi Halus (64-Bit Biquad + Nyquist De-Cramping + Anti-Zipper)**:
   - Setiap band Graphic (`10 / 15 / 31 Band ISO`) maupun `Parametric PEQ` (`PK`, `LS`, `HS`, `LP`, `HP`, `NT`, `BP` dengan `Hz` dan `Q` bebas) dihitung dalam presisi **64-bit IEEE-754 `Double`** memakai identitas stabil $\phi = \sin^2(\omega/2)$ hingga sub-bass `20 Hz`, lalu diintegrasikan (3-point Simpson) ke 64-band `DynamicsProcessing`.
   - Interpolasi parameter eksponensial (`60 Hz` smoother) menghilangkan bunyi *zipper/klik* saat menggeser fader secara langsung.
4. **UI AMOLED Referensi Poweramp Tanpa Knop Putar**:
   - Fader kapsul vertikal menyala sesuai spektrum dB + kolom **Preamp** tetap di kiri.
   - Kotak pratinjau kurva **20 Hz – 20 kHz** interaktif (menampilkan kurva ganda **Cyan Left** & **Orange Right** saat `L ≠ R`) sekaligus *viewport scrubber* untuk menggulir fader dengan cepat.
   - Kontrol **Bass Shelf**, **Treble Shelf**, **Left Trim**, dan **Right Trim** memakai **slider horizontal linear presisi** (tanpa knop putar).
5. **Global Session Tracking, AutoEQ Per-Channel & Built-in Test Signal**:
   - Terdaftar sebagai panel equalizer sistem (`DISPLAY_AUDIO_EFFECT_CONTROL_PANEL`) sehingga langsung muncul saat menekan menu *Equalizer* di **Spotify, YouTube Music, VLC**, dll.
   - Mendukung tangkapan `OPEN_AUDIO_EFFECT_CONTROL_SESSION`, `Global Output Mix (Session 0)`, `NotificationListenerService` (*Advanced Player Tracking*), Auto-Preset per perangkat output (Bluetooth / USB DAC / Wired / Speaker), impor **AutoEQ / Squig.link `.txt`** terpisah ke `L+R`, `Left Only`, atau `Right Only`, serta **Stereo Pink Noise / Sweep Test Generator** bawaan.

## Cara Build & Install
Persyaratan: **JDK 17+** dan **Android SDK 35** (`minSdk = 28` / Android 9+).

```bash
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

Hasil kompilasi APK siap pasang:
- Debug APK: `app/build/outputs/apk/debug/app-debug.apk`
- Release Optimized APK: `app/build/outputs/apk/release/app-release.apk`
