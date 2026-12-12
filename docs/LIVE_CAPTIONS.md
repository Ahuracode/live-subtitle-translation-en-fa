# زیرنویس زنده (Live Captions) و ترجمهٔ انگلیسی به فارسی

این سند وضعیت شاخهٔ `feature/live-captions` را توضیح می‌دهد: چه چیزی پیاده‌سازی شده، کدام فایل‌ها
اضافه یا تغییر داده شده‌اند، چه کتابخانه‌ها و مدل‌هایی با چه مجوزی استفاده شده‌اند، چطور build
می‌شود، چه تست‌هایی واقعاً اجرا شده و چه کارهایی باقی مانده است.

> خلاصهٔ وضعیت: pipeline کامل (audio tap ← resampler ← tinyasr/tinylid از طریق JNI ← sentence
> stabilizer ← Marian ONNX ← SubtitleManager ← overlay) نوشته شده است. منطق Kotlin و کد native
> با مدل‌ها و گفتار واقعی روی **JVM میزبان (Linux arm64)** تست شده‌اند. ماژول‌های
> `:core:livecaptions` و `:feature:player` با Gradle کامپایل شده‌اند. **APK ساخته و روی گوشی یا
> emulator تست نشده است** (جزئیات در بخش «وضعیت build و تست»).

> **به‌روزرسانی (شاخهٔ `perf/live-caption-latency`):** صدای ویدیوها همیشه انگلیسی است؛ TinyLID و
> LanguageGate از pipeline حذف شده‌اند (نه مدلش دانلود می‌شود، نه کتابخانهٔ native آن ساخته یا
> بارگذاری می‌شود)، session تشخیص گفتار همیشه `en` است و همهٔ جمله‌ها ترجمه می‌شوند. بخش‌هایی از این
> سند که دربارهٔ تشخیص زبان، `"en,fa"` و TinyLID است سابقهٔ طراحی قبلی است. تغییرات تأخیر (بستن
> زودتر جمله، ترجمهٔ پیش‌نویس، انتخاب موتور ترجمه، NNAPI و CTranslate2) در
> [LIVE_CAPTIONS_LATENCY.md](LIVE_CAPTIONS_LATENCY.md) توضیح داده شده‌اند.
>
> **فقط فارسی:** زیرنویس فقط به فارسی نمایش داده می‌شود. متن انگلیسی تشخیص گفتار (partial یا
> نهایی) هرگز روی صفحه نمی‌آید، حتی وقتی ترجمه هنوز آماده نیست یا شکست خورده است. تنظیم «حالت
> نمایش» (`LiveCaptionsDisplayMode` با `ORIGINAL`/`PERSIAN`/`DUAL`) حذف شده است؛ بخش‌هایی از این
> سند که از حالت نمایش یا خط انگلیسی می‌گویند سابقهٔ طراحی قبلی است.

---

## ۱. هدف و رفتار

- هنگام پخش ویدیو، صدای خود player گرفته می‌شود (بدون decode دوباره)، به PCM با 16 kHz mono float
  تبدیل می‌شود و به‌صورت جریانی (streaming) به TinyASR داده می‌شود.
- زبان گفتار با TinyLID روی هر جمله تشخیص داده می‌شود و با آستانهٔ اطمینان و حفظ وضعیت قبلی
  (hysteresis) تثبیت می‌شود.
- گفتار انگلیسی → متن انگلیسی → ترجمه با Marian en-fa (روی thread جدا، فقط جملهٔ تثبیت‌شده).
- گفتار فارسی → متن فارسی، بدون ترجمه.
- زبان نامشخص → متن اصلی بدون ترجمه.
- زمان‌بندی کاملاً بر اساس زمان رسانه (presentation time) است، نه ساعت سیستم؛ بنابراین با
  pause، seek و تغییر سرعت پخش هماهنگ می‌ماند.
- همه‌چیز آفلاین است. تنها ارتباط شبکه، دانلود یک‌بارهٔ مدل‌ها بعد از تأیید کاربر است؛ صدا هرگز
  از دستگاه خارج نمی‌شود.

## ۲. معماری

```
ExoPlayer (Media3) ── decoder (MediaCodec یا ffmpeg extension)
        │ PCM (16-bit یا float، هر sample rate/تعداد کانال)
        ▼
DefaultAudioSink ── LiveCaptionsAudioTap (AudioProcessor، pass-through، قبل از Sonic/speed)
        │ downmix → mono، windowed-sinc resampler → 16 kHz float، زمان هر sample از
        │ StreamMetadata.positionOffsetUs + شمارش فریم‌ها
        ▼
PcmRingBuffer (30 ثانیه، circular، index مطلق)
        ▼  [thread: LiveCaptions-ASR]
TinyASR streaming session (Silero VAD داخلی + end-of-turn head)
        │ commit / partial / eou / language events با timestamp هر کلمه
        ▼
WordDeduplicator (overlap) → SentenceStabilizer ──► draft (partial، ترجمه نمی‌شود)
        │ جملهٔ نهایی
        ▼
TinyLID روی صدای همان جمله → LanguageGate (threshold + confirmation)
        │
   ┌────┴───────────────┬──────────────────┐
 English              Persian            Unknown
   │ bounded queue       │                  │
   ▼ [thread: LiveCaptions-MT]              │
 MarianTranslator (ONNX Runtime، KV cache)  │
   └────────────┬────────┴──────────────────┘
                ▼
SubtitleManager (generation برای seek، StateFlow)
                ▼
CaptionTimeline.visibleAt(player.currentPosition)  ← timestamp synchronizer
                ▼
LiveCaptionsOverlay (Compose، داخل محدودهٔ تصویر ویدیو، RTL/LTR)
```

### تصمیم‌های اصلی

- **گرفتن PCM از pipeline خود player:** Next Player از `NextRenderersFactory` (زیرکلاس
  `DefaultRenderersFactory`) استفاده می‌کند و این کلاس `buildAudioSink` را override نکرده است.
  در `PlayerService` همین متد override شده و `LiveCaptionsAudioTap` به‌عنوان AudioProcessor به
  `DefaultAudioSink` داده شده است. این processor هم برای decoder سخت‌افزاری و هم برای ffmpeg
  extension کار می‌کند، قبل از `SonicAudioProcessor` (سرعت پخش) قرار می‌گیرد و صدا را تغییر
  نمی‌دهد. Media3 در هر flush مقدار `StreamMetadata.positionOffsetUs` را می‌دهد؛ با شمارش
  فریم‌ها زمان دقیق رسانه برای هر sample به دست می‌آید. بنابراین مسیر MediaExtractor/MediaCodec
  (decode دوباره) لازم نشد.
- **Host architecture:** `LiveCaptionsController` (singleton در Koin) میزبان کل منطق است.
  `PlayerService` فقط tap را نصب می‌کند، روشن/خاموش بودن را از preferences به آن می‌دهد و تغییر
  آیتم و پایان سرویس را اعلام می‌کند. UI فقط `captions` و `status` را می‌خواند و با موقعیت خود
  player نمایش می‌دهد.
- **زبان session:** تا وقتی LanguageGate مطمئن نیست، session با `"en,fa"` اجرا می‌شود (هر pass
  در هر دو زبان، دو برابر هزینه). بعد از تصمیم، session تک‌زبانه و ارزان‌تر می‌شود. اگر TinyLID
  روی یک جمله (یا روی صدای بلندی که هیچ کلمه‌ای تولید نکرده) زبان دیگری را با احتمال ≥ 0.6 ببیند،
  session در اولین مرز جمله به `"en,fa"` برمی‌گردد و همان جمله دوباره تشخیص داده می‌شود؛ segment
  جدید جای segment اشتباه را می‌گیرد.
- **Chunking:** به‌جای chunkهای ثابت ۳۰ ثانیه‌ای (مناسب پردازش فایل)، از streaming session خود
  TinyASR استفاده شده که VAD و تشخیص پایان جمله دارد. Overlap فقط هنگام شروع دوبارهٔ session
  (تغییر زبان) لازم است: ۱٫۵ ثانیه صدای قبلی دوباره داده می‌شود و کلمات تکراری با دو قاعده (زمانی
  و متنی) حذف می‌شوند.
- **SentenceStabilizer:** جمله با علامت پایان جمله (`. ? ! ؟ …`، به‌جز اختصارهایی مثل `Mr.`)،
  end-of-turn با p > 0.5، مکث بیش از ۱٫۲ ثانیه، یا طول بیش از ۸ ثانیه / ۲۸ کلمه (ترجیحاً در آخرین
  ویرگول) بسته می‌شود. خروجی موقت (partial) هرگز ترجمه نمی‌شود.
- **ترجمه:** فقط جملهٔ نهایی؛ صف محدود (پیش‌فرض ۳)، جملهٔ قدیمی‌تر در صورت عقب افتادن کنار
  گذاشته می‌شود (`TRANSLATION_SKIPPED`)، جمله‌ای که بیش از ۱۲ ثانیه از آخرین صدا عقب است ترجمه
  نمی‌شود. متن فارسی هیچ‌وقت دوباره ترجمه نمی‌شود.
- **Seek:** هر flush یک generation جدید می‌سازد؛ session قبلی دور ریخته می‌شود و نتیجهٔ ترجمه یا
  تشخیصی که برای generation قبلی بوده رد می‌شود. segmentهای نهایی چون به زمان رسانه گره خورده‌اند
  بعد از seek به عقب دوباره نمایش داده می‌شوند. با تغییر آیتم همه‌چیز پاک می‌شود.
- **Pause:** در حالت pause صدایی به sink نمی‌رسد، پس پردازشی هم انجام نمی‌شود.
- **پایان ویدیو:** `queueEndOfStream` → session با `finish` بسته می‌شود تا آخرین کلمات هم برسند.
  مدل‌ها با خاموش کردن زیرنویس یا پایان `PlayerService` آزاد می‌شوند.
- **نمایش:** `CaptionTimeline` بر اساس `player.currentPosition` تصمیم می‌گیرد؛ هر caption از
  ۱۵۰ms قبل از اولین کلمه تا ۱٫۸ ثانیه بعد از پایان جمله (یا بعد از رسیدن نتیجه، اگر دیر رسیده)
  دیده می‌شود. ترجمه از بازهٔ زمانی کل جملهٔ اصلی استفاده می‌کند و زمان کلمات فارسی تخمین زده
  نمی‌شود.
- **RTL و bidi:** خط فارسی با `LayoutDirection.Rtl` و `TextDirection.Rtl`، خط انگلیسی با Ltr.
  در متن فارسی هر بخش چپ‌به‌راست (نام لاتین، عدد، `7:30`، `15%`) داخل Unicode isolate
  (`U+2066 … U+2069`) قرار می‌گیرد تا جای علائم نگارشی و ترتیب اعداد به هم نریزد. حروف عربی
  خروجی مدل (`ي ك ى`) به فارسی (`ی ک`) تبدیل و فاصله‌های اضافه در اعداد/ساعت (`7: 30`) حذف
  می‌شود. فونت: فونت پیش‌فرض سیستم که در اندروید فارسی را پوشش می‌دهد.

## ۳. فایل‌های اضافه‌شده و تغییر یافته

### ماژول جدید `:core:livecaptions`

| فایل | نقش |
|---|---|
| `core/livecaptions/build.gradle.kts` | ماژول Android library؛ CMake فقط وقتی فعال است که کتابخانه‌های Rust ساخته شده باشند |
| `native/build-rust-libs.sh` | دریافت tinyasr در commit مشخص و build برای `arm64-v8a` (و `host` برای تست‌های میزبان) |
| `src/main/cpp/CMakeLists.txt`, `jni_util.h`, `tinyasr_jni.cpp` | پل JNI به `tinyasr.h` (`livecaptions_asr`)؛ پل اختیاری CTranslate2 (`livecaptions_ct2`) |
| `audio/LiveCaptionsAudioTap.kt` | AudioProcessor مدیا۳ (pass-through) |
| `audio/StreamingResampler.kt` | resampler با فیلتر windowed-sinc (Blackman) و جدول polyphase، محاسبهٔ دقیق موقعیت با عدد صحیح |
| `audio/PcmConverter.kt`, `audio/PcmRingBuffer.kt`, `audio/CaptionsAudioSink.kt` | downmix، circular buffer، قرارداد sink |
| `asr/TinyAsrNative.kt`, `asr/TinyAsrEngine.kt`, `asr/AsrEvent.kt` | wrapper Kotlin و parser رویدادهای JSON |
| `text/SentenceStabilizer.kt`, `text/WordDeduplicator.kt`, `text/PersianText.kt`, `text/CaptionText.kt` | تثبیت جمله، حذف کلمهٔ تکراری، آماده‌سازی متن فارسی |
| `translate/MarianTokenizer.kt`, `translate/MarianTranslator.kt` | tokenizer (BPE تبدیل‌شده از SentencePiece) و decoder greedy/beam با KV cache |
| `download/ModelCatalog.kt`, `download/ModelManager.kt` | فهرست مدل‌ها با URL ثابت، اندازه و SHA-256؛ دانلود با resume، بررسی hash، از حالت gzip خارج کردن |
| `LiveCaptionsEngine.kt`, `SubtitleManager.kt`, `Engines.kt`, `LiveCaptionsController.kt`, `NativeLibraries.kt`, `LiveCaptionsModule.kt` | pipeline، مدیریت segmentها، host و DI |
| `model/SubtitleSegment.kt`, `model/LiveCaptionsStatus.kt` | مدل داده (`SubtitleSegment` با `id, originalText, translatedText, startTimeMs, endTimeMs, language, confidence, status, words, isFinal`) |
| `src/test/...` | تست‌های JUnit (بخش ۶) و `marian_reference.jsonl` |
| `tools/run-host-tests.sh`, `tools/marian_reference.py` | اجرای تست‌ها روی JVM بدون Gradle، و ساخت خروجی مرجع Marian با Python |

### تغییرات در کد موجود (کمینه)

| فایل | تغییر |
|---|---|
| `settings.gradle.kts` | `include(":core:livecaptions")` |
| `gradle/libs.versions.toml` | `onnxruntime = "1.32.0"`، `onnxruntime-android`، `onnxruntime-jvm` |
| `core/model/.../PlayerPreferences.kt` | `liveCaptionsEnabled`, `liveCaptionsTextSize`, `liveCaptionsTextColor`, `liveCaptionsBackground`, `liveCaptionsOffsetY` |
| `feature/player/.../service/PlayerService.kt` | override `buildAudioSink` با tap، دنبال کردن preference، `onMediaItemChanged`، `release` |
| `feature/player/.../PlayerActivity.kt`, `MediaPlayerScreen.kt`, `PlayerContentFrame.kt` | رساندن controller و style به overlay؛ overlay با همان `videoModifier` سطح ویدیو، پس از تصویر بیرون نمی‌زند (در PiP پنهان است) |
| `feature/player/.../ui/LiveCaptionsOverlay.kt` (جدید) | overlay، نوار وضعیت، دیالوگ دانلود مدل با نمایش حجم |
| `feature/player/.../ui/SubtitleSelectorView.kt`, `OverlayShowView.kt`, `MediaPlayerControls.kt` | کلید روشن/خاموش و انتخاب حالت نمایش داخل پنل زیرنویس پخش‌کننده |
| `feature/player/.../PlayerViewModel.kt` | اکشن `SetLiveCaptionsEnabled` |
| `feature/player/.../PlayerModule.kt`, `feature/settings/.../SettingsModule.kt` | include کردن `LiveCaptionsModule` |
| `feature/settings/.../SubtitlePreferencesScreen.kt`, `SubtitlePreferencesViewModel.kt` | بخش «زیرنویس زنده»: روشن/خاموش، زبان نمایش، اندازه، رنگ، پس‌زمینه، جایگاه، حذف مدل‌ها |
| `core/ui/src/main/res/values/strings.xml`, `values-fa/strings.xml` | رشته‌های انگلیسی و فارسی |
| `feature/player/build.gradle.kts`, `feature/settings/build.gradle.kts` | وابستگی به `:core:livecaptions` |

## ۴. کتابخانه‌ها، مدل‌ها و مجوزها

| جزء | نسخه / منبع | مجوز | وضعیت |
|---|---|---|---|
| Next Player | این مخزن | GPL-3.0 | پایه |
| TinyASR (Rust) | `github.com/dkaraush/tinyasr` @ `529f4b15dcef77c7f05787aa0f056b9a29fc5dc5`، C API نسخهٔ ۸ | GPL-3.0-or-later (فایل `Cargo.toml` و LICENSE) | سازگار با GPL-3.0؛ به‌صورت staticlib لینک می‌شود |
| مدل TinyASR `en-fa.tzf` | همان commit، `models/en-fa.tzf.gz` (30,111,631 بایت؛ 34,619,127 بایت پس از gunzip) | GPL-3.0-or-later (طبق README، شامل فایل‌های `models/`)؛ دادهٔ آموزش YODAS v3 با CC BY 3.0 | دانلود در اولین استفاده |
| Silero VAD v5/v6 | `models/silero_vad.onnx.gz` در مخزن tinyasr (1,936,861 بایت) | MIT | دانلود در اولین استفاده |
| TinyLID (Rust) | `github.com/dkaraush/tinylid` @ `64739ceb84a49d2b57bf2b017ac5a70cb6659a4f` | **GPL-3.0-or-later** (بررسی‌شده در `Cargo.toml` و LICENSE همین commit) | سازگار |
| مدل TinyLID `tinylid.bin` (v15، ۵۸ زبان + other) | `models/tinylid.bin.gz` در tinyasr (3,873,157 بایت؛ با فایل مخزن tinylid یکسان است) | GPL-3.0-or-later | دانلود در اولین استفاده |
| Marian en-fa ONNX int8 | `huggingface.co/omid1989ahmadi/marian-en-fa` revision `1939c8a2caa04fe269768e3831d739114792cbe5`، پوشهٔ `onnx-int8` (سه گراف + `tokenizer_source.json`، 121,369,791 بایت) | MIT (طبق model card)؛ آموزش روی OpenSubtitles که شرایط استفادهٔ خودش را دارد | دانلود در اولین استفاده |
| ONNX Runtime | `com.microsoft.onnxruntime:onnxruntime-android:1.32.0` | MIT | وابستگی Maven |
| Telegram-Android | فقط به‌عنوان مرجع الگوریتم در صورت مسئله | GPL-2.0 (فایل LICENSE)؛ بسیاری از فایل‌ها «GPL v2 or later» در header دارند ولی نه همه | **هیچ کدی کپی نشده است** |

دربارهٔ Telegram: در این کار کد Telegram باز یا کپی نشد. پیاده‌سازی مستقل است و از توضیح الگوریتم‌ها در
صورت مسئله (chunk، overlap، حذف کلمهٔ تکراری، صف با اولویت موقعیت فعلی، جستجوی سکوت) و از
مستندات `tinyasr.h` و `tinylid.h` استفاده کرده است. چون فایل اصلی LICENSE تلگرام GPL-2.0 است و
GPL-2.0-only با GPL-3.0 سازگار نیست، این رویکرد clean-room عمداً انتخاب شد.

یادآوری برای انتشار: APK حاوی کد GPL-3.0-or-later (tinyasr/tinylid) است؛ باید سورس کامل برنامه
منتشر شود (Next Player از قبل GPL-3.0 است). مجوز وزن‌های مدل و دادهٔ آموزش در صفحهٔ «About/Licenses»
برنامه هم باید ذکر شود (این کار هنوز انجام نشده).

### دریافت مدل‌ها از سرور آینه یا از پوشهٔ روی گوشی

چون `raw.githubusercontent.com` و `huggingface.co` در ایران فیلترند، دو راه دیگر هست (تنظیمات › زیرنویس › زیرنویس زنده):

- **نشانی دانلود مدل‌ها (آینه):** نشانی پایهٔ سروری که همان فایل‌ها را با همین ساختار دارد. برای نشانی پایهٔ `https://example.org/models` این فایل‌ها خوانده می‌شوند:
  - `en-fa.tzf.gz`، `silero_vad.onnx.gz`، `tinylid.bin.gz`
  - `marian-en-fa/encoder_model_quantized.onnx`، `marian-en-fa/decoder_model_quantized.onnx`، `marian-en-fa/decoder_with_past_model_quantized.onnx`، `marian-en-fa/tokenizer_source.json`
- **وارد کردن از پوشه:** فایل‌ها را جای دیگر دانلود کنید، در یک پوشه روی گوشی بگذارید (زیرپوشه هم مجاز است) و پوشه را انتخاب کنید. هم نام نصب‌شده (`en-fa.tzf`) و هم نام فشرده (`en-fa.tzf.gz`) پذیرفته می‌شود.

در هر دو حالت هر فایل با همان SHA-256 ثابت `ModelCatalog` بررسی می‌شود؛ فایل نامطابق استفاده نمی‌شود. پیش از دانلود، فضای خالی لازم بررسی می‌شود.

### زبان پشتیبانی‌نشده

اگر تشخیص زبان حدود ۱۵ ثانیه گفتار را به زبانی غیر از انگلیسی و فارسی نسبت دهد، تشخیص گفتار متوقف می‌شود و پیام «گفتار به زبان انگلیسی یا فارسی نیست» نشان داده می‌شود. هر ۵ ثانیه زبان دوباره بررسی می‌شود و با شنیدن انگلیسی یا فارسی، زیرنویس خودکار ادامه می‌یابد.

## ۵. مراحل build

پیش‌نیاز: JDK 17، Android SDK، **Android NDK** (برای CMake/JNI)، Rust با targetهای Android.

```bash
# 1) Rust و targetها
rustup target add aarch64-linux-android

# 2) ساخت staticlib tinyasr (به core/livecaptions/native/out/ می‌رود؛ در git نیست)
core/livecaptions/native/build-rust-libs.sh arm64-v8a

# 3) build معمولی پروژه؛ اگر کتابخانه‌های native/out نباشند build با پیام روشن متوقف می‌شود
./gradlew assembleDebug

# بدون Rust/NDK (باید صریحاً خواسته شود): ماژول بدون JNI ساخته می‌شود و زیرنویس زنده پیام
# «در دسترس نیست» می‌دهد. workflow اصلی android_build.yaml همین پرچم را دارد.
./gradlew assembleDebug -Plivecaptions.native=false
```

- کتابخانهٔ native و APK فقط برای `arm64-v8a` ساخته می‌شوند؛ APK یونیورسال یا ABI دیگری منتشر نمی‌شود
  و CI وجود `lib/arm64-v8a/liblivecaptions_asr.so` را در APK بررسی می‌کند.
- `.so`ها با `-Wl,-z,max-page-size=16384` لینک می‌شوند (سازگار با صفحهٔ 16KB).
- مدل‌ها داخل APK نیستند؛ در `noBackupFilesDir/livecaptions-models/v1/` ذخیره می‌شوند.

### اجرای تست‌ها

```bash
./gradlew :core:livecaptions:testDebugUnitTest          # تست‌های منطق (بدون مدل)

# تست‌های یکپارچه با مدل و صدای واقعی (کتابخانهٔ JNI برای میزبان لازم است):
KOTLINC=... JARS_DIR=... OUT_DIR=/tmp/out \
NATIVE_DIR=/path/to/host/so MODELS_DIR=/path/to/models AUDIO_DIR=/path/to/wavs \
core/livecaptions/tools/run-host-tests.sh

# دانلود مدل‌ها طبق ModelCatalog.kt با بررسی SHA-256 (برای MODELS_DIR بالا):
core/livecaptions/tools/fetch-models.sh /path/to/models
# کتابخانهٔ JNI میزبان: build-rust-libs.sh host و سپس CMake با -DTINY_ABI=host
```

در GitHub Actions، job «Real-model host tests» در `live-captions-apk.yaml` همین کار را انجام
می‌دهد (مدل‌ها با کلید hash فایل ModelCatalog.kt cache می‌شوند). فایل‌های صوتی تست در repo نیستند:
اگر متغیر repo با نام `LIVECAPTIONS_FIXTURES_URL` (آدرس یک zip یا tar.gz) تعریف شود دانلود
می‌شوند، وگرنه تست‌های وابسته به صدا skip می‌شوند و تست‌های tokenizer/Marian و hash مدل‌ها اجرا
می‌شوند.

## ۶. وضعیت build و تست (آنچه واقعاً انجام شد)

محیط: sandbox لینوکس **aarch64**، ۲ هستهٔ CPU، ۷ گیگابایت RAM، بدون دستگاه اندروید یا emulator.
Android NDK و aapt2 فقط برای میزبان x86_64 منتشر می‌شوند، بنابراین ساخت APK و `.so` اندروید در این
محیط ممکن نبود.

| کار | نتیجه |
|---|---|
| `cargo build --release --features c-api` tinyasr برای `aarch64-linux-android` | ✅ `libtinyasr.a` ساخته شد |
| tinylid staticlib برای `aarch64-linux-android` | ✅ `libtinylid.a` ساخته شد |
| tinyasr و tinylid برای میزبان (aarch64 Linux) | ✅ |
| کامپایل `tinyasr_jni.cpp` و `tinylid_jni.cpp` با `-Wall -Wextra` (clang از طریق zig، برای میزبان) و لینک با staticlibها | ✅ بدون هشدار؛ دو `.so` میزبان |
| لینک `.so` اندروید با NDK / CMake | ❌ انجام نشد (NDK روی aarch64 در دسترس نیست) |
| `./gradlew :core:livecaptions:compileDebugKotlin` (با `-Plivecaptions.native=false`) | ✅ |
| `./gradlew :feature:player:compileDebugKotlin` | ✅ |
| `./gradlew :feature:settings:compileDebugKotlin` | ✅ |
| `assembleDebug`، `ktlintCheck`، تست روی emulator/گوشی | ❌ انجام نشد (aapt2/NDK روی این معماری نیست؛ دستگاه نیست) |

### تست‌های JUnit (روی JVM، با `tools/run-host-tests.sh`)

- **۳۷ تست منطق** همه موفق: resampler (حفظ دامنه و فرکانس، حذف aliasing بالای 8 kHz، یکسان بودن
  خروجی با chunkهای مختلف)، ring buffer، parser رویدادهای tinyasr (شامل UTF-8 فارسی)، حذف کلمات
  تکراری، sentence stabilizer، LanguageGate، متن فارسی/bidi، SubtitleManager/CaptionTimeline، و
  pipeline با موتورهای fake (زمان‌بندی روی ساعت رسانه، عدم ترجمهٔ فارسی، رد نتایج قدیمی بعد از seek،
  شروع وسط پخش، محدود بودن صف ترجمه).
- **Marian (مدل واقعی):** tokenizer نوشته‌شده در Kotlin برای ۱۳ جملهٔ آزمون دقیقاً همان idهای
  Hugging Face `tokenizers` را تولید کرد و ترجمهٔ greedy Kotlin برای هر ۱۳ جمله با پیاده‌سازی مرجع
  Python (onnxruntime) یکسان بود.
- **TinyASR + TinyLID + Marian واقعی از طریق JNI** (`NativePipelineIntegrationTest`، ۹ تست، همه موفق).

### نتایج اندازه‌گیری‌شده (CPU سرور aarch64 در sandbox؛ عدد گوشی نیست)

| اندازه‌گیری | نتیجه |
|---|---|
| WER انگلیسی (۸ جملهٔ LibriSpeech dummy، `en`، streaming + finish) | 10.5٪ |
| WER فارسی (۸ جملهٔ Common Voice فارسی، `fa`) | 28.6٪ (نمونه بسیار کوچک؛ یک جملهٔ کامل اشتباه، و تفاوت فاصله/نیم‌فاصله در مرجع) |
| RTF میانگین TinyASR (low_cpu، beam 2، ۲ thread) | 0.12 |
| TinyLID روی ۸ ثانیه صدا | ≈80–200ms؛ دقت ۱۴ از ۱۶ کلیپ (دو کلیپ کوتاه فارسی اشتباه/نامطمئن) |
| Marian greedy، هر جمله | میانگین ≈110ms (Python مرجع روی همین CPU: ≈108ms) |
| تأخیر از پایان جمله تا caption نهایی + ترجمه، پخش real-time (۹۴ ثانیه انگلیسی) | میانه 3.4 ثانیه، بیشینه 10.1 ثانیه (جملهٔ طولانی) |

متن موقت (draft) پیش از این زمان نمایش داده می‌شود؛ عدد بالا برای متن نهایی و ترجمه است.

سناریوهای pipeline که روی صدای واقعی اجرا شد: انگلیسی ۹۴ ثانیه (۱۴ جمله)، فارسی ۵۰ ثانیه (۸ جمله، همه
بدون ترجمه)، صدای مخلوط انگلیسی/فارسی (تغییر زبان و بازشناسی دوبارهٔ جمله)، انگلیسی با موسیقی
پس‌زمینهٔ مصنوعی، و صدای 44.1 kHz استریو از مسیر downmix/resampler. نمونه‌ها: LibriSpeech dummy
(`hf-internal-testing/librispeech_asr_dummy`، CC BY 4.0) و Common Voice فارسی
(`pymmdrza/Common-Voice-Speech-26.0-Persian-Clean`، CC0).

### کارایی روی گوشی (دور ۴): اندازه‌گیری و اصلاح‌ها

با مدل‌های واقعی و کتابخانهٔ JNI میزبان روی CPU سرور aarch64 (Neoverse-V2، ۲ هسته)، با
`RealTimeFactorBenchmark` (اختیاری: `-Dlivecaptions.benchmark=true`). هستهٔ بزرگ گوشی‌های میان‌رده
تقریباً ۲ تا ۳ برابر کندتر است؛ هستهٔ کوچک (A55) حدود ۸ تا ۱۰ برابر.

| اندازه‌گیری (۴۸ ثانیه صدا: jfk.wav ×۴) | RTF (زمان پردازش ÷ طول صدا) |
|---|---|
| tinyasr، ۱ thread (beam 1 یا 2، low_cpu) | 0.27–0.28 (بیشینهٔ یک push ‏≈540ms) |
| tinyasr، ۲ thread (beam 1 یا 2، low_cpu) | 0.18 (بیشینهٔ یک push ‏≈310ms) |
| tinyasr بدون low_cpu | ×1.4 کندتر (0.26 با ۲ thread) |
| tinyasr (۲ thread) هم‌زمان با ترجمه، ONNX Runtime با spinning (پیش‌فرض ORT) | 0.24 |
| همان، بدون spinning (اکنون پیش‌فرض) | 0.205، با همان تعداد ترجمه |

| Marian int8 (ONNX Runtime CPU) | هر جمله |
|---|---|
| greedy، ۱ thread | ≈115ms |
| greedy، ۲ thread، بدون spinning | ≈98ms |
| beam 2، ۲ thread | ≈165ms |

اصلاح‌ها:
- **اولویت threadها:** ‏`Thread.NORM_PRIORITY - 1` در ART برابر nice 10 است (`ANDROID_PRIORITY_BACKGROUND`،
  ‏libartpalette). رشتهٔ ترجمه (و workerهای ONNX Runtime که از آن ساخته می‌شوند) کنار ASR و رمزگشایی
  ویدیو با nice 0 فقط حدود یک‌دهم یک هستهٔ پرمشغله را می‌گرفت (و در Android ‏۱۱ و پایین‌تر به cgroup
  پس‌زمینه، یعنی هسته‌های کوچک، منتقل می‌شد). اکنون ترجمه با اولویت عادی و ASR کمی بالاتر اجرا می‌شود.
- **spinning ‏ONNX Runtime خاموش:** workerهای ORT بین عملگرها busy-wait می‌کردند و هسته‌های بزرگ را از ASR
  می‌گرفتند (جدول بالا).
- **عقب‌افتادن ASR:** گوشی کندتر از real-time هر جمله عقب‌تر می‌افتاد تا حلقهٔ ۳۰ ثانیه‌ای پر شود و بعد از
  قدیمی‌ترین صدا دوباره شروع می‌کرد: زیرنویس برای همیشه ≈۳۰ ثانیه دیر (و جمله‌های نهایی «کهنه» و حذف).
  اکنون اگر عقب‌ماندگی از `maxRecognitionLagMs` ‏(۶ ثانیه) بگذرد، جمله بسته می‌شود و تشخیص از
  `overlapMs` پیش از تازه‌ترین صدا ادامه می‌یابد (`SlowRecognizerCatchUpTest`).
- **انتخاب هسته‌ها:** در گوشی‌های ۱+۳+۴ (یک هستهٔ prime) فقط همان یک هسته انتخاب می‌شد: یک thread (≈۱.۵ برابر
  کندتر) و بدون امکان رفتن به سه هستهٔ تقریباً هم‌سرعت کنار آن. اکنون اگر سریع‌ترین خوشه یک هسته باشد،
  خوشهٔ بعدی (ظرفیت ≥۶۰٪) هم اضافه می‌شود؛ هسته‌های کوچک هرگز (`RecognitionCoresTest`).
- **لاگ:** خط `ASR_PARTIAL` هر ۱۰ ثانیه اکنون `rtf=` (RTF واقعی ASR روی همین گوشی)، `lag=`،
  ‏`catch-ups=` و `skipped=` را دارد؛ خط اشکال‌زدایی روی پخش‌کننده هم `rtf` را نشان می‌دهد. ‏`rtf` بالای ۱
  یعنی گوشی نمی‌تواند هم‌پای گفتار تشخیص دهد.

### پوشش زیرنویس از ابتدا تا انتها (دور ۶)

`EndToEndCoverageTest` (اختیاری: `-Dlivecaptions.e2e=true`): صدای هر فایل wav (هر نرخ و تعداد کانال) با
همان downmix و resampler ‏tap، در بافرهای ۲۰ms و با سرعت واقعی پخش به موتور می‌رود؛ موقعیت پخش‌کننده
۲۵۰ms عقب‌تر است (بافر sink) و هر ۱۰۰ms همان `CaptionTimeline.persianAt` پوشش، خط روی صفحه را تعیین
می‌کند. «گفتار» از انرژی خود صدا تعیین می‌شود. مدل‌های واقعی، CPU سرور aarch64 با ۲ هسته:

| فایل | طول / گفتار | فارسی روی صفحه در طول گفتار | اولین خط فارسی پس از اولین گفتار | RTF ‏ASR |
|---|---|---|---|---|
| jfk.wav (16k mono) | 11.0s / 8.7s | 64.4٪ | 1.4s | 0.24 |
| Monte Cristo (48k stereo) | 90s / 81.9s | 91.3٪ | 1.5s | 0.25 |
| Sherlock (44.1k stereo) | 90s / 83.8s | 89.6٪ | 2.8s | 0.19 |
| Sherlock (48k، ‏5.1، گفتار در کانال مرکز) | 60s / 59.9s | 85.5٪ | 2.1s | 0.24 |

بدون catch-up در هیچ‌کدام. در jfk کوتاه، تأخیر جملهٔ اول سهم بزرگی از کل گفتار است.

**صدای encoded:** ‏`DefaultAudioSink` صدای AC-3/E-AC-3/DTS را وقتی خروجی بپذیرد مستقیم پخش می‌کند
(passthrough؛ HDMI و گوشی‌هایی که HAL صدایشان Dolby را خودش رمزگشایی می‌کند) و صدای offload هم از
پردازشگرها نمی‌گذرد: tap هیچ PCM نمی‌گرفت. ‏`CaptionsPcmAudioSink` تا زیرنویس روشن است فرمت‌های encoded و
offload را پشتیبانی‌نشده اعلام می‌کند تا renderer (MediaCodec یا FFmpeg) آن‌ها را به PCM رمزگشایی کند.
روشن‌کردن زیرنویس در میانهٔ ویدیویی که passthrough پخش می‌شود از ویدیوی بعد (یا انتخاب دوبارهٔ track صدا)
اثر می‌کند.

## ۷. کارهای باقی‌مانده و محدودیت‌ها

1. **ساخت و اجرا روی دستگاه:** build کامل `assembleDebug` با NDK روی ماشین x86_64، نصب، و تست
   روی گوشی میان‌رده و emulator (طبق AGENTS.md). هیچ‌کدام از سناریوهای بخش ۱۴ صورت مسئله هنوز روی
   ویدیوی واقعی در خود اپ تست نشده است.
2. **Benchmark روی گوشی:** RAM (انتظار: ≈46MB برای TinyASR + ≈120MB+ برای Marian + ONNX Runtime)،
   CPU، دمای دستگاه، RTF با `low_cpu`، زمان ترجمه (نویسندهٔ مدل ≈318ms گزارش کرده)، تأخیر.
3. **ktlint:** `./gradlew ktlintCheck` اجرا نشد؛ ممکن است اصلاح قالب لازم باشد.
4. **Tunneling / passthrough:** در حالت tunneled playback یا خروجی passthrough (مثلاً AC3 به HDMI)
   AudioProcessorها اجرا نمی‌شوند و زیرنویس زنده کار نمی‌کند؛ باید در UI اعلام شود.
5. **پیش‌پردازش جلوتر از پخش:** الان caption از صدایی ساخته می‌شود که در حال پخش است، پس متن نهایی چند
   ثانیه بعد از گفتار می‌رسد. برای فایل‌های محلی می‌توان مانند ایدهٔ StoryCaptions صدا را با
   MediaExtractor/MediaCodec جلوتر از پخش پردازش کرد تا captionها به‌موقع باشند.
6. **کیفیت ترجمه:** مدل گاهی اصطلاح فنی را ترجمه/آوانویسی می‌کند (مثلاً «exported» → «تبعید»،
   «ONNX Runtime» → «نان رانتیم») و لحن محاوره‌ای دارد (OpenSubtitles). محافظت از اصطلاحات (placeholder)
   پیاده نشده است.
7. **دقت LID روی جملات خیلی کوتاه:** جملهٔ اول فارسی بعد از انگلیسی ممکن است با مدل انگلیسی
   تشخیص داده شود اگر TinyLID مطمئن نباشد.
8. **Normalizer توکنایزر:** charsmap `nmt_nfkc` با NFKC جاوا تقریب زده شده؛ برای نویسه‌های خاص ممکن
   است با Hugging Face متفاوت باشد (در جملات آزمون تفاوتی دیده نشد).
9. **صفحهٔ مجوزها:** افزودن TinyASR، TinyLID، Silero VAD، Marian و ONNX Runtime به صفحهٔ About/Licenses.
10. **کارهای اختیاری:** فونت فارسی اختصاصی (مثلاً Vazirmatn، OFL)، نمایش وضعیت ترجمه، و دکمهٔ
    retry در خطای دانلود (فعلاً با خاموش/روشن کردن).

## عیب‌یابی زیرنویس زنده (Diagnostics)

- **وضعیت مترجم جدا از وضعیت ASR:** روی پخش‌کننده، «در حال بارگذاری مدل ترجمه»، «بارگذاری مدل ترجمه
  ناموفق بود» و «ترجمه با خطا روبه‌رو است» جدا از وضعیت تشخیص گفتار نمایش داده می‌شوند. اگر NNAPI در
  اجرا خطا بدهد، مترجم خودکار به CPU برمی‌گردد (`CpuFallbackTranslator`).
- **لاگ:** رویدادهای زیرنویس زنده با شناسهٔ ثابت مرحله (`AUDIO_CAPTURE_STARTED`، `ASR_FINAL`،
  `TRANSLATION_QUEUED`، `TRANSLATION_DROPPED`، `NATIVE_LIBRARY_MISSING`، `METRICS` و …) با برچسب
  `LiveCaptions/<STAGE>` به logcat و به لاگ سراسری برنامه (`AppLog`) می‌روند. `AppLog` هر خط را
  (در یک رشتهٔ پس‌زمینه) در فایل‌های چرخشی `filesDir/logs/app-log*.txt` (۵ فایل × ۲ مگابایت) هم
  می‌نویسد که پس از بسته‌شدن یا کرش برنامه باقی می‌مانند. **تنظیمات › لاگ و عیب‌یابی** خروجی کامل
  .txt (اطلاعات برنامه/دستگاه/مدل‌ها + همهٔ فایل‌های لاگ + گزارش‌های کرش + لاگ‌کت) را ذخیره یا
  ارسال می‌کند. سیستم لاگ جداگانه‌ای وجود ندارد.
- **گزارش‌گیری مفصل** (تنظیمات › زیرنویس، یا کلید سراسری «لاگ کامل» در تنظیمات › لاگ و عیب‌یابی؛
  پیش‌فرض خاموش): هر ترجمهٔ پیش‌نویس، دلیل پنهان ماندن زیرنویس و خود متن را هم ثبت می‌کند؛ در حالت
  خاموش فقط طول متن ثبت می‌شود. صدا هرگز ثبت نمی‌شود.
- **معیارهای ترجمه** هر ۳۰ ثانیه و هنگام توقف (`METRICS`): زمان انتظار صف، زمان اجرای ترجمه، تعداد
  حذف‌شده/کهنه، و نرخ موفقیت ترجمهٔ پیش‌نویس و نهایی.
- **نمایش متن انگلیسی (اشکال‌زدایی)**: پیش‌فرض خاموش؛ برای آزمودن ASR جدا از ترجمه.
