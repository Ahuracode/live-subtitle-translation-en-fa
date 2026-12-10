# کاهش تأخیر زیرنویس زنده (شاخهٔ `perf/live-caption-latency`)

این سند تغییرات شاخهٔ `perf/live-caption-latency` را توضیح می‌دهد: چرا زیرنویس دیر می‌آمد، چه چیزی
عوض شد، تنظیم‌ها و flagهای جدید، و روش اندازه‌گیری تأخیر. معماری کلی در
[LIVE_CAPTIONS.md](LIVE_CAPTIONS.md) آمده است.

## ۰. قاعدهٔ نمایش: فقط فارسی

**زیرنویس انگلیسی هرگز نمایش داده نمی‌شود.** روی صفحه فقط متن فارسی می‌آید:

- تا وقتی برای جملهٔ در حال گفتن یا جملهٔ نهایی ترجمهٔ فارسی (پیش‌نویس یا نهایی) وجود ندارد، چیزی
  برای آن جمله نمایش داده نمی‌شود. اگر خط فارسی قبلی هنوز در بازهٔ نمایش خودش باشد (تا ۱٫۸ ثانیه
  بعد از پایان جمله یا رسیدن ترجمه، بر اساس زمان رسانه)، همان خط باقی می‌ماند و متن انگلیسی جای
  آن را نمی‌گیرد.
- متن انگلیسی تشخیص گفتار (partial یا نهایی) در هیچ حالتی رندر نمی‌شود.
- اگر ترجمه شکست بخورد، کنار گذاشته شود (صف عقب افتاده) یا کهنه شود (`TRANSLATION_SKIPPED`)، چیزی
  نمایش داده نمی‌شود؛ حتی ترجمهٔ پیش‌نویسِ ناقص آن جمله هم نشان داده نمی‌شود.
- ترجمهٔ پیش‌نویس و ترجمهٔ پیش‌نویسی که هنوز جای خود را به ترجمهٔ نهایی نداده، کمی کم‌رنگ‌تر
  (pending) نمایش داده می‌شود.
- تنظیم «زبان زیرنویس / حالت نمایش» (`ORIGINAL`، `PERSIAN`، `DUAL`) از تنظیمات، پنل زیرنویس
  پخش‌کننده، `PlayerPreferences` و رشته‌ها حذف شده است. مقدار ذخیره‌شدهٔ قبلی
  (`liveCaptionsDisplayMode`) هنگام خواندن نادیده گرفته می‌شود (`ignoreUnknownKeys`).

پیاده‌سازی: `SubtitleSegment.persianText` (در `model/SubtitleSegment.kt`) متن فارسی قابل نمایش را
می‌دهد یا `null`؛ `CaptionTimeline.persianAt` فقط بین segmentهایی که متن فارسی دارند انتخاب
می‌کند؛ `LiveCaptionsOverlay` فقط همان یک خط فارسی (RTL) را با `captionLine` می‌سازد. تست‌ها:
`LiveCaptionsOverlayTest` و `SubtitleManagerTest.persianAtNeverPicksASegmentWithoutPersianText`.

## ۱. مشکل

زیرنویس ترجمه‌شده دیر روی صفحه می‌آمد. سه دلیل اصلی:

1. جمله فقط بعد از مکث ۱٫۲ ثانیه‌ای **و رسیدن کلمهٔ بعدی** (یا end-of-turn مدل) بسته می‌شد و تا ۸
   ثانیه / ۲۸ کلمه طول می‌کشید.
2. ترجمه فقط بعد از نهایی شدن جمله شروع می‌شد.
3. روی هر جمله TinyLID اجرا می‌شد و session تشخیص گفتار گاهی دوزبانه (`en,fa`، دو برابر هزینه)
   بود، در حالی که صدای ویدیوها **همیشه انگلیسی** است.

## ۲. زبان مبدأ ثابت = انگلیسی (حذف TinyLID)

- ثابت `LiveCaptionsEngine.SOURCE_LANGUAGE = "en"`؛ session همیشه `en` است و هر جملهٔ نهایی مستقیم
  EN→FA ترجمه می‌شود.
- TinyLID دیگر بارگذاری، مقداردهی یا اجرا نمی‌شود. حذف شد: `lid/*` (LanguageGate، TinyLidEngine،
  TinyLidNative) و تستش، `tinylid_jni.cpp` و هدف CMake `livecaptions_lid`،
  `EngineFactory.createLanguageIdentifier`، منطق تغییر زبان/تشخیص دوباره، و مدل `tinylid.bin` از
  `ModelCatalog`. `build-rust-libs.sh` فقط tinyasr را می‌سازد.
- `LiveCaptionsStatus.UnsupportedLanguage` برای UI باقی مانده ولی دیگر تولید نمی‌شود.

## ۳. بستن زودتر جمله (`SentenceStabilizer`، قابل تنظیم از `LiveCaptionsConfig`)

| | قبلاً | جدید |
|---|---|---|
| مکث بستن جمله `sentenceMaxGapMs` | 1200 ms | **650 ms** |
| حداکثر طول `sentenceMaxMs` | 8 s | **5 s** |
| حداکثر کلمه `sentenceMaxWords` | 28 | **18** |
| commit در مرز clause (`, ; : ، ؛`) `sentenceClauseCommitWords` | — | **از 10 کلمه** |

به‌علاوه **بستن با سکوت** (`onSilence`): اگر ASR صدای بعد از آخرین کلمه را بیش از ۶۵۰ ms (+ یک
chunk) پردازش کرده باشد و partial فعالی نباشد، جمله همان لحظه بسته می‌شود. جمله فقط از کلمات
committed ساخته می‌شود و هیچ کلمه‌ای در شکستن‌ها گم یا تکرار نمی‌شود.

## ۴. ترجمهٔ پیش‌نویس (speculative) — پیش‌فرض روشن

- کلمات committed جملهٔ در حال گفتن ترجمه و به‌صورت پیش‌نویس فارسی (pending) نمایش داده می‌شوند؛
  ترجمهٔ نهایی جایگزین می‌شود. این تنها راه دیدن زیرنویس پیش از پایان جمله است، چون متن انگلیسی
  نمایش داده نمی‌شود.
- هر درخواست `seq` دارد؛ `SubtitleManager.setDraftTranslation` نتیجهٔ کهنه‌تر یا مال قبل از seek
  را رد می‌کند.
- debounce ‏250 ms، حداقل ۳ کلمه، یک slot (درخواست جدید قدیمی را جایگزین می‌کند)، همه روی همان یک
  thread ترجمه (جمله‌های نهایی اولویت دارند)، لغو درخواست پیش‌نویسِ جمله‌ای که نهایی شد.
- اگر متن نهایی دقیقاً همان متن پیش‌نویس باشد، ترجمهٔ پیش‌نویس دوباره استفاده می‌شود.
- تنظیم کاربر: «ترجمهٔ پیش‌نویس هنگام صحبت» (`liveCaptionsSpeculativeTranslation`). اگر خاموش
  باشد، زیرنویس فارسی فقط بعد از ترجمهٔ جملهٔ نهایی ظاهر می‌شود.

## ۵. موتور ترجمه (`SentenceTranslator`)، NNAPI و CTranslate2

- `MarianTranslator` پیاده‌سازی پیش‌فرض است. گزینهٔ NNAPI با `SessionOptions.addNnapi()` و بازگشت
  خودکار به CPU. پیش‌فرض CPU.
- تنظیم «موتور ترجمه»: Marian CPU (پیش‌فرض) / Marian NNAPI / CTranslate2؛ تغییر آن engine را
  دوباره راه‌اندازی می‌کند.
- CTranslate2 اختیاری (پیش‌فرض خاموش): `CTranslate2Translator.kt` + `ctranslate2_jni.cpp` + هدف
  CMake `livecaptions_ct2` فقط با `-Plivecaptions.ct2=true`؛ اسکریپت
  `native/build-ctranslate2-android.sh` برای cross-compile ‏CTranslate2 v4.6.0 + SentencePiece
  v0.2.0. کاربر پوشهٔ مدل را در تنظیمات می‌دهد؛ اگر پل یا مدل نباشد، Marian CPU استفاده می‌شود.

## ۶. اندازه‌گیری

log زمان هر جمله با tag ‏`LiveCaptionsPerf`:

```
adb logcat -s LiveCaptionsPerf
```

`mt` (زمان ترجمه)، `wait` (صف)، `lag` (پایان جمله تا آماده شدن ترجمه) و نام موتور واقعاً
بارگذاری‌شده. برای مقایسه، یک ویدیوی انگلیسی را با CPU و NNAPI پخش کنید و میانهٔ `lag` را مقایسه
کنید.

## ۷. تست‌ها

```
./gradlew :core:livecaptions:testDebugUnitTest -Plivecaptions.native=false
./gradlew :feature:player:testDebugUnitTest --tests '*LiveCaptionsOverlayTest' -Plivecaptions.native=false
```
