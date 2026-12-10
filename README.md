# Live Subtitle Translation EN→FA

## زیرنویس زنده ویدیو با ترجمهٔ انگلیسی به فارسی

**یک پخش‌کنندهٔ ویدیوی اندروید با زیرنویس زندهٔ آفلاین و ترجمهٔ همزمان انگلیسی به فارسی.**

وقتی ویدیویی پخش می‌شود، برنامه صدای آن را گوش می‌دهد، گفتار را روی خود گوشی به متن تبدیل می‌کند، زبان گفتار را تشخیص می‌دهد و اگر انگلیسی باشد آن را به فارسی ترجمه می‌کند. زیرنویس دقیقاً هم‌زمان با تصویر روی ویدیو نمایش داده می‌شود. همهٔ پردازش‌ها **کاملاً آفلاین** انجام می‌شود و صدای شما هرگز از گوشی خارج نمی‌شود.

---

## این برنامه بر چه پایه‌ای ساخته شده؟

### ۱. پخش‌کننده: Next Player
برای پخش ویدیو از پخش‌کنندهٔ متن‌باز **[Next Player](https://github.com/anilbeesetti/nextplayer)** (نوشتهٔ Anil Kumar Beesetti، مجوز GPL-3.0) به‌عنوان پایه استفاده شده است. Next Player یک پخش‌کنندهٔ بومی اندروید با Kotlin و Media3/ExoPlayer است و از فرمت‌های رایج مثل **mp4** و **mkv** (و webm، ts، flac و ...) با پشتیبانی ffmpeg پشتیبانی می‌کند. تمام امکانات اصلی آن حفظ شده و قابلیت زیرنویس زنده به آن اضافه شده است. توضیحات اصلی Next Player در [docs/NEXT_PLAYER_README.md](docs/NEXT_PLAYER_README.md) آمده است.

### ۲. مدل‌ها و معماری تلگرام
- **تشخیص گفتار:** [TinyASR](https://github.com/dkaraush/tinyasr) با مدل `en-fa` (معماری Zipformer2، حدود ۶۰ میلیون پارامتر). این همان موتور سبکی است که تلگرام برای تبدیل گفتار به متن روی دستگاه استفاده می‌کند.
- **تشخیص زبان:** حذف شده است. صدای ویدیوها همیشه انگلیسی است، پس زبان مبدأ ثابت `en` است و TinyLID دیگر نه دانلود، نه بارگذاری و نه اجرا می‌شود (جزئیات در [docs/LIVE_CAPTIONS_LATENCY.md](docs/LIVE_CAPTIONS_LATENCY.md)).
- **معماری:** طراحی سیستم زیرنویس (تقسیم صدا به بخش‌ها با هم‌پوشانی، حذف کلمات تکراری در مرزها، اولویت دادن به موقعیت فعلی پخش، مدیریت session و thread، و اتصال زیرنویس به پخش‌کننده از طریق یک Host/Controller) از معماری زیرنویس تلگرام اندروید (`StoryCaptions`، `DictationAsr`، `DictationLid`، `CaptionsController`، `CaptionsView`) الگو گرفته است.
- **نکته:** از تلگرام فقط به‌عنوان مرجع معماری و الگوریتم استفاده شده و **هیچ کدی از تلگرام کپی نشده است**؛ پیاده‌سازی کاملاً مستقل نوشته شده.

### ۳. ترجمه
- **[Marian en-fa](https://huggingface.co/omid1989ahmadi/marian-en-fa)** (MarianMT، نسخهٔ ONNX int8) روی ONNX Runtime، مخصوص ترجمهٔ انگلیسی به فارسی.

---

## امکانات

- زیرنویس زندهٔ گفتار انگلیسی هنگام پخش ویدیو
- ترجمهٔ زندهٔ انگلیسی به فارسی در سطح جمله (نه کلمه‌به‌کلمه)
- ترجمهٔ پیش‌نویس (speculative) جملهٔ در حال گفتن و بستن زودتر جمله‌ها برای تأخیر کمتر
- سه حالت نمایش: **Original** (متن اصلی)، **Persian** (فقط فارسی)، **Dual** (هر دو با هم)
- پشتیبانی کامل راست‌به‌چپ (RTL) برای فارسی، با نمایش درست اعداد، علائم و کلمات لاتین
- تنظیم اندازهٔ متن، رنگ، پس‌زمینهٔ نیمه‌شفاف و جای زیرنویس؛ زیرنویس از محدودهٔ ویدیو بیرون نمی‌زند
- هماهنگ با pause، resume، seek و تغییر سرعت پخش (بر اساس زمان خود ویدیو، نه ساعت سیستم)
- دانلود مدل‌ها فقط یک بار و با اجازهٔ کاربر، با نمایش حجم و بررسی سلامت فایل (SHA-256)
- مصرف کنترل‌شدهٔ CPU و RAM؛ بدون نیاز به GPU
- رابط کاربری به فارسی و انگلیسی

## مدل‌ها (دانلود در اولین استفاده)

| مدل | کاربرد | حجم تقریبی |
|---|---|---|
| TinyASR en-fa | تبدیل گفتار به متن | 28.7 MiB (فشرده) |
| Silero VAD | تشخیص صدای گفتار (داخل TinyASR) | حدود 2.3 MB |
| Marian en-fa INT8 | ترجمهٔ انگلیسی به فارسی | حدود 117 MB |

مدل‌ها داخل APK قرار نگرفته‌اند.

## معماری

```
Video Player (Media3/ExoPlayer)
  → Audio Tap (PCM از خود decoder)
  → Resampler → PCM 16kHz Mono → Ring Buffer
  → TinyASR (English only، VAD + Streaming)
  → Sentence Stabilizer ─► draft + ترجمهٔ پیش‌نویس (speculative)
  → SentenceTranslator (Marian EN-FA روی ONNX Runtime؛ اختیاری: NNAPI یا CTranslate2) → Persian
  → Subtitle Manager → Timestamp Sync → Live Subtitle Overlay
```

جزئیات کامل فنی، فایل‌های تغییرکرده، نتایج تست و کارهای باقی‌مانده در **[docs/LIVE_CAPTIONS.md](docs/LIVE_CAPTIONS.md)** آمده است.

## ساخت (Build)

APK به‌صورت خودکار با **GitHub Actions** ساخته می‌شود (تب Actions ← آخرین اجرا ← Artifacts).

ساخت دستی روی کامپیوتر x86_64:

```bash
rustup target add aarch64-linux-android x86_64-linux-android
core/livecaptions/native/build-rust-libs.sh
./gradlew assembleDebug
```

نیازمندی‌ها: JDK 17، Android SDK و NDK، Rust.

## وضعیت پروژه

هستهٔ زیرنویس و ترجمه با مدل‌های واقعی تست شده است. تست و بنچمارک روی گوشی واقعی هنوز در جریان است؛ این پروژه در حال توسعه است و ممکن است خطا داشته باشد.

## مجوز — استفاده برای همه آزاد است

این برنامه تحت مجوز **[GNU GPL v3.0](LICENSE)** منتشر شده و **استفاده از آن برای همه آزاد و رایگان است.** هر کسی می‌تواند آن را اجرا کند، کدش را بخواند، تغییر دهد و منتشر کند، به این شرط که نسخه‌های تغییریافته هم با همین مجوز GPL-3.0 و همراه با کد منبع منتشر شوند.

| بخش | مجوز |
|---|---|
| Next Player | GPL-3.0 |
| TinyASR و مدل‌هایش | GPL-3.0-or-later |
| Silero VAD | MIT |
| ONNX Runtime | MIT |
| Marian en-fa | MIT (داده‌های آموزشی OpenSubtitles شرایط خود را دارند) |

## قدردانی

- [Anil Kumar Beesetti](https://github.com/anilbeesetti) برای Next Player
- [dkaraush](https://github.com/dkaraush) برای TinyASR (و TinyLID که در نسخه‌های قبلی استفاده می‌شد)
- تیم تلگرام برای معماری الهام‌بخش زیرنویس
- [omid1989ahmadi](https://huggingface.co/omid1989ahmadi) برای مدل Marian en-fa
