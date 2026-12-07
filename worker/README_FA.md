# راه‌اندازی ورکر V2GET (با گوشی)

1. داشبورد Cloudflare → Workers & Pages → Create → Create Worker. محتوای `worker.js` را در ادیتور بچسبان و Deploy کن.
2. D1: Storage & Databases → D1 SQL database → Create (اسم `v2get`). بعد داخل ورکر: Settings → Bindings → Add → D1 database، دیتابیس `v2get` را انتخاب کن و **Variable name = `DB`** بگذار. جدول‌ها را خود ورکر در اولین درخواست می‌سازد و لازم نیست چیزی اجرا کنی (همان دستورها در `schema.sql` هم هست).
   - **انتقال از KV:** باینیدینگ قدیمی `V2GET_KV` را نگه دار. هر کاربر و نشستی که هنوز توی D1 نیست، اولین بار که استفاده شد از KV خوانده و در D1 کپی می‌شود؛ رمز و مصرف و نشست‌ها همان می‌مانند و کسی لازم نیست دوباره وارد شود. وقتی همه کاربرها یک بار استفاده کردند (مثلاً یک هفته بعد، چون نشست‌ها ۷ روزه‌اند) باینیدینگ KV را پاک کن.
   - سقف رایگان D1: ۱۰۰٬۰۰۰ ردیف نوشتن و ۵ میلیون ردیف خواندن در روز، و شمارش مصرف اتمیک است.
3. Settings → Variables and Secrets → Add: نوع **Secret**، اسم `ADMIN_SECRET`، مقدار یه رمز طولانی.
4. آدرس ورکر (مثل `https://v2get-api.xxx.workers.dev`) را در گیت‌هاب بگذار: Settings → Secrets and variables → Actions → Variables → `V2GET_API_URL`.

## ساخت کاربر (Termux)
```bash
pkg install -y curl
curl -X POST https://WORKER_URL/api/v1/admin/user \
  -H "X-Admin-Secret: ADMIN_SECRET_TO" -H "Content-Type: application/json" \
  -d '{"username":"sara","password":"یک-رمز-حداقل-8-حرفی","quotaGB":50,"days":30}'
```
همین دستور برای تمدید هم کار می‌کند (`days`، `quotaGB`، `"resetUsage":true`، `"disabled":true`).

اگر لاگین خطای «Exceeded CPU» داد، پلن Workers Free برای هش PBKDF2 کم می‌آورد؛ پلن Paid (۵ دلار) مشکل را حل می‌کند.

## آپدیت اجباری برنامه
بعد از هر بیلد جدید (وقتی لینک APK آماده شد) یک بار این را بزن؛ نسخه‌ی قدیمی‌تر از `version` دیگر نه لاگین می‌شود نه وصل می‌شود و صفحه‌ی آپدیت با لینک می‌آید:
```bash
curl -X POST https://WORKER_URL/api/v1/admin/release \
  -H "X-Admin-Secret: ADMIN_SECRET_TO" -H "Content-Type: application/json" \
  -d '{"version":"2.3.14","url":"https://github.com/USER/REPO/releases/download/2.3.14/V2GET_2.3.14_arm64-v8a.apk","notes":"رفع باگ اتصال"}'
```
- `version` باید همان عددی باشد که به بیلد می‌دهی (`release_tag`، مثل `2.3.14`)، چون اپ `versionName` خودش را می‌فرستد.
- `"force":false` فقط ثبت می‌کند و کسی را متوقف نمی‌کند (برای وقتی هنوز فایل آپلود نشده).
- نسخه‌ی ثبت‌شده را بدون ورود می‌شود دید: `curl https://WORKER_URL/api/v1/app/latest`
- نسخه‌های خیلی قدیمی که این چک را ندارند، خطای «سرور ۴۲۶» می‌بینند و باید دستی آپدیت شوند.

## مسدود، تمام‌شده یا حذف‌شده
ورکر وضعیت هر حساب را می‌فرستد (`status`: `active` / `disabled` / `expired` / `exhausted`) و برای حسابی که از دیتابیس پاک شده جواب `403 account_removed` می‌دهد. اپ در این حالت‌ها اتصال را قطع می‌کند، صفحه‌های دیگر را می‌بندد و صفحه‌ی «حساب تمام شده / مسدود» با دکمه‌ی پشتیبانی تلگرام را نشان می‌دهد.
- مسدود کردن: `curl ... -d '{"username":"sara","disabled":true}'` و برای باز کردن `false`.
- تمدید یا شارژ دوباره: `days`، `quotaGB` یا `"resetUsage":true`؛ کاربر روی «بررسی دوباره» بزند یا اپ را باز کند، خودکار وارد می‌شود.

## پنل ادمین، اعلان، محدودیت دستگاه و سرورهای خراب
- **پنل وب:** `https://WORKER_URL/admin` را باز کن و `ADMIN_SECRET` را بزن. کاربر بساز/ویرایش/مسدود/حذف کن، نسخه‌ی برنامه را ثبت کن، اعلان بگذار و حداکثر دستگاه را تنظیم کن.
- **اعلان برای همه‌ی کاربرها:** `curl -X POST .../api/v1/admin/announcement -H "X-Admin-Secret: ..." -d '{"text":"سرورها به‌روز شدند","url":"https://t.me/..."}'` و برای برداشتن: `{"clear":true}`.
- **محدودیت دستگاه:** `curl -X POST .../api/v1/admin/settings -H "X-Admin-Secret: ..." -d '{"maxDevices":2}'` (۰ = نامحدود، پیش‌فرض). برای یک کاربر: `/api/v1/admin/user` با `{"username":"sara","maxDevices":1}`. با ورود دستگاه جدید، قدیمی‌ترین نشست خارج می‌شود.
- **سرورهای خراب:** اپ نتیجه‌ی اتصال هر سرور را می‌فرستد. `GET .../api/v1/servers/bad` (با هدر ادمین) سرورهایی را می‌دهد که حداقل ۳ حساب نتوانسته‌اند به آن‌ها وصل شوند. در ریپوی Pattconf سکرت `V2GET_ADMIN_SECRET` و متغیر `V2GET_API_URL` را بگذار تا `conf2.json` آن‌ها را کنار بگذارد.
