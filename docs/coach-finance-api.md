# قرارداد API حسابداری مربی — Vigo User Service

## 1. تغییرات بیزنس

- تمام رکوردهای مالی مربی از سه مسیر در یک گزارش نمایش داده می‌شوند: خرید تسویه‌شده از ویگو، تخصیص پلن توسط مربی، ثبت دستی رسید برای شاگرد.
- دسته اصلی همچنان `source = VIGO | MANUAL` است. دسته `MANUAL` دارای دو زیرنوع `manualType = PLAN_ASSIGNMENT | MANUAL_ENTRY` است.
- تخصیص پلن با همان درخواست فعلی ساخت اشتراک، خودکار در حسابداری ظاهر می‌شود. هیچ درخواست مالی جداگانه و هیچ درج رسید تکراری از فرانت لازم نیست. تخصیص‌های قبلی دارای مبلغ معتبر ریالی نیز نمایش داده می‌شوند.
- مبلغ تخصیص، مبلغ قراردادی پلن است (`amount` ارسالی یا قیمت پلن در لحظه تخصیص). تخصیص به‌تنهایی اثبات دریافت وجه نیست؛ برای جلوگیری از دوباره‌شماری، این مبلغ در `planAssignmentAmount` جدا از `totalReceivedAmount` گزارش می‌شود. ثبت دستی رسید همچنان برای دریافت واقعی وجه است و به حساب شاگرد متصل می‌شود، نه لزوماً به یک پلن.
- تخصیص رایگان (`amount: 0`) نیز رکورد دارد. ویرایش مبلغ یا توضیح اشتراک، همان رکورد را به‌روز می‌کند، نه اینکه رکورد جدید بسازد. عنوان پلن همان عنوان ثبت‌شده هنگام تخصیص است. تاریخ رکورد، زمان ساخت تخصیص است، نه تاریخ شروع برنامه.
- پایان، لغو، حذف نرم اشتراک، آرشیو شاگرد یا لینک‌شدن حساب شاگرد، سابقه مالی را حذف نمی‌کند و به معنای استرداد وجه نیست. رکورد تخصیص در گزارش از اطلاعات جاری مبلغ و توضیح همان اشتراک استفاده می‌کند؛ تاریخچه نسخه‌های مبلغ نگهداری نمی‌شود.
- گزارش تنها شامل مبالغ `IRR` است؛ خریدهای تستی و با نوع تسویه نامشخص جدا از درآمد واقعی هستند. خریدهای تسویه‌نشده در گزارش وجود ندارند.
- مربی تنها اطلاعات خودش را می‌بیند. شناسه شاگرد در فیلتر و ثبت رسید، `coachAthleteId` (شناسه شاگرد در لیست اختصاصی مربی) است، نه `athleteId` (شناسه حساب کاربری).

## 2. فهرست Endpointها

| Method | Path | تغییر |
|---|---|---|
| GET | `/api/v1/coaches/me/finance/payments` | گزارش یکپارچه، زیرنوع ثبت دستی، فیلتر، مرتب‌سازی و تنظیمات چارت جدید |
| GET | `/api/v1/coaches/me/finance/payments/series` | جدید؛ فقط داده نمودار بدون واکشی لیست پرداخت و شاگردان |
| POST | `/api/v1/coaches/me/finance/payments/manual` | ثبت دستی رسید؛ ورودی قبلی حفظ شده، خروجی فیلدهای جدید دارد |
| POST | `/api/v1/coaches/me/finance/payments/manual/{receiptId}/reverse` | ابطال رسید دستی؛ خروجی فیلدهای جدید دارد |
| POST | `/api/v1/coaches/me/athletes/{athleteId}/subscriptions` | رفتار جدید در گزارش مالی؛ قرارداد ساخت تخصیص بدون تغییر |
| PATCH | `/api/v1/coaches/me/subscriptions/{subscriptionId}` | ویرایش مبلغ تخصیص در گزارش مالی نیز منعکس می‌شود؛ قرارداد بدون تغییر |

Base URL: `https://api.vigoapp.ir`  
Service: `User` — Gateway route جدید لازم نیست.

تمام درخواست‌ها با نقش `COACH` و هدر `Authorization: Bearer ACCESS_TOKEN` فراخوانی شوند. درخواست‌های JSON با `Content-Type: application/json`. پاسخ موفق همه Endpointهای این سند در Envelope پروژه است:

```json
{
  "success": true,
  "code": "SUCCESS",
  "message": "Operation successful",
  "messageFa": "عملیات موفق بود",
  "data": {},
  "timestamp": "2027-01-01T10:00:00Z"
}
```

تمام نمونه‌های بعدی فقط محتوای `data` را نمایش می‌دهند، مگر خلاف آن ذکر شود. پاسخ‌های مالی موفق `Cache-Control: no-store` دارند. مبلغ‌ها در پاسخ مالی **رشته عدد صحیح ریال** هستند؛ برای جمع دقیق از `BigInt` استفاده کنید و فقط برای نمایش تومان، تقسیم بر ۱۰ را در فرانت انجام دهید.

## 3. گزارش یکپارچه

```http
GET /api/v1/coaches/me/finance/payments?from=2026-12-01T00:00:00Z&to=2027-01-01T00:00:00Z&source=ALL&granularity=DAY&page=0&size=20
```

بدون Request Body. HTTP 200.

### پارامترهای مشترک گزارش و چارت

| Query parameter | Type / مقادیر | پیش‌فرض | کاربرد |
|---|---|---|---|
| `from` | ISO-8601 Instant | الزامی | ابتدا، شامل این لحظه |
| `to` | ISO-8601 Instant | الزامی | انتها، بدون این لحظه؛ بعد از `from`، حداکثر ۳۶۶ روز تقویمی در timezone انتخابی |
| `source` | `ALL`, `VIGO`, `MANUAL` | `ALL` | دسته اصلی |
| `manualType` | `PLAN_ASSIGNMENT`, `MANUAL_ENTRY` | حذف پارامتر | زیرنوع دستی؛ همراه `source=MANUAL` یا `ALL` |
| `coachAthleteId` | Long مثبت | حذف پارامتر | شاگرد خاص؛ شاگرد آرشیوشده نیز قابل گزارش است |
| `planId` | Long مثبت | حذف پارامتر | فقط خرید و تخصیص آن پلن؛ رسیدهای مستقل پلن ندارند |
| `method` | `CASH`, `CARD_TRANSFER`, `BANK_TRANSFER`, `OTHER`, `CHECKOUT`, `ASSIGNMENT` | حذف پارامتر | روش یا مسیر ثبت؛ `ASSIGNMENT` روش پرداخت واقعی نیست |
| `status` | `RECORDED`, `REVERSED`, `SETTLED`, `ASSIGNED` | حذف پارامتر | وضعیت رکورد مالی |
| `settlementKind` | `REAL`, `TEST`, `UNKNOWN` | حذف پارامتر | فقط خرید ویگو؛ حذف آن همه انواع را شامل می‌شود |
| `granularity` | `DAY`, `WEEK`, `MONTH`, `QUARTER` | `DAY` | اندازه هر Bucket نمودار |
| `timezone` | نام معتبر IANA مانند `Asia/Tehran`, `UTC`, `Europe/Berlin` | `Asia/Tehran` | مرزهای روز، هفته، ماه و فصل |
| `weekStartsOn` | `MONDAY` تا `SUNDAY` | `SATURDAY` | روز شروع هفته؛ فقط در `WEEK` اثر دارد |
| `includeEmpty` | Boolean | `true` | حفره‌های بدون رکورد را با مقادیر صفر برگرداند؛ `false` فقط بازه‌های دارای رکورد |

تمام فیلترها با AND ترکیب می‌شوند و همزمان بر `summary`، `series`، `payments` و `byAthlete` اثر دارند. برای مقدار «همه» فیلتر اختیاری را نفرستید. ترکیب متناقض مثل `source=VIGO&manualType=MANUAL_ENTRY` نتیجه خالی دارد. `from/to` UTC Instant هستند و timezone تنها نحوه گروه‌بندی را کنترل می‌کند. ماه و فصل تقویمی میلادی هستند، حتی در `Asia/Tehran`. برای بازه شمسی، فرانت مرزهای شروع و پایان را به Instant تبدیل کند؛ گروه‌بندی ماهانه شمسی در این نسخه پیاده نشده است.

### پارامترهای اختصاصی گزارش

| Query parameter | Type / مقادیر | پیش‌فرض |
|---|---|---|
| `page` | Integer، صفر به بالا | `0` |
| `size` | Integer، ۱ تا ۱۰۰ | `20` |
| `athletePage` | Integer، صفر به بالا | `0` |
| `athleteSize` | Integer، ۱ تا ۱۰۰ | `20` |
| `paymentSort` | `NEWEST`, `OLDEST`, `AMOUNT_DESC`, `AMOUNT_ASC` | `NEWEST` |
| `athleteSort` | `RECEIVED_DESC`, `RECEIVED_ASC`, `MANUAL_ACCOUNTING_DESC`, `COUNT_DESC` | `RECEIVED_DESC` |

صفحه‌بندی لیست رکوردها و گروه شاگردان مستقل است؛ در صورت درخواست صفحه خارج از محدوده، آخرین صفحه معتبر برمی‌گردد (صفر برای نتیجه خالی). مقادیر Summary و Series مستقل از Pagination هستند.

### Response نمونه (data)

نمونه زیر شامل یک تخصیص ۳ میلیون ریالی و یک رسید دستی ۲ میلیون ریالی برای یک شاگرد است؛ بازه یک‌روزه و هر دو رکورد در همان بازه‌اند.

```json
{
  "currency": "IRR",
  "summary": {
    "totalReceivedAmount": "2000000",
    "manualGrossAmount": "2000000",
    "manualReversedAmount": "0",
    "manualNetAmount": "2000000",
    "vigoRealAmount": "0",
    "vigoTestAmount": "0",
    "vigoUnknownAmount": "0",
    "count": 2,
    "planAssignmentAmount": "3000000",
    "manualAccountingAmount": "5000000",
    "planAssignmentCount": 1,
    "manualEntryCount": 1
  },
  "series": {
    "timezone": "Asia/Tehran",
    "granularity": "DAY",
    "weekStartsOn": "SATURDAY",
    "includeEmpty": true,
    "buckets": [
      {
        "start": "2026-12-27T20:30:00Z",
        "end": "2026-12-28T20:30:00Z",
        "totalReceivedAmount": "2000000",
        "manualGrossAmount": "2000000",
        "manualReversedAmount": "0",
        "manualNetAmount": "2000000",
        "vigoRealAmount": "0",
        "vigoTestAmount": "0",
        "vigoUnknownAmount": "0",
        "count": 2,
        "planAssignmentAmount": "3000000",
        "manualAccountingAmount": "5000000",
        "planAssignmentCount": 1,
        "manualEntryCount": 1
      }
    ]
  },
  "payments": {
    "items": [
      {
        "id": 140,
        "source": "MANUAL",
        "manualType": "MANUAL_ENTRY",
        "recordKey": "MANUAL_ENTRY:140",
        "coachAthleteId": 81,
        "athleteId": null,
        "athleteName": "علی رضایی",
        "amount": "2000000",
        "currency": "IRR",
        "method": "CARD_TRANSFER",
        "status": "RECORDED",
        "occurredAt": "2026-12-28T11:00:00Z",
        "paidAt": "2026-12-28T11:00:00Z",
        "createdAt": "2026-12-28T11:05:00Z",
        "note": "دریافت کارت به کارت",
        "reversedAt": null,
        "reversalReason": null
      },
      {
        "id": 140,
        "source": "MANUAL",
        "manualType": "PLAN_ASSIGNMENT",
        "recordKey": "PLAN_ASSIGNMENT:140",
        "coachAthleteId": 81,
        "athleteId": null,
        "athleteName": "علی رضایی",
        "amount": "3000000",
        "currency": "IRR",
        "method": "ASSIGNMENT",
        "status": "ASSIGNED",
        "occurredAt": "2026-12-28T10:00:00Z",
        "assignedAt": "2026-12-28T10:00:00Z",
        "paidAt": null,
        "subscriptionId": 140,
        "plan": { "planId": 42, "title": "برنامه تمرین ۳۰ روزه" },
        "note": "تخصیص برنامه"
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 2,
    "totalPages": 1
  },
  "byAthlete": {
    "items": [
      {
        "coachAthleteId": 81,
        "athleteId": null,
        "athleteName": "علی رضایی",
        "totalReceivedAmount": "2000000",
        "manualGrossAmount": "2000000",
        "manualReversedAmount": "0",
        "manualNetAmount": "2000000",
        "vigoRealAmount": "0",
        "vigoTestAmount": "0",
        "vigoUnknownAmount": "0",
        "count": 2,
        "planAssignmentAmount": "3000000",
        "manualAccountingAmount": "5000000",
        "planAssignmentCount": 1,
        "manualEntryCount": 1
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 1,
    "totalPages": 1
  }
}
```

### ساختار رکورد خرید از ویگو

```json
{
  "id": 901,
  "source": "VIGO",
  "manualType": null,
  "recordKey": "VIGO:901",
  "coachAthleteId": 81,
  "athleteId": 204,
  "athleteName": "علی رضایی",
  "amount": "5000000",
  "currency": "IRR",
  "method": "CHECKOUT",
  "status": "SETTLED",
  "occurredAt": "2026-12-28T11:00:00Z",
  "paidAt": "2026-12-28T11:00:00Z",
  "settlementKind": "REAL",
  "plan": { "planId": 42, "title": "برنامه تمرین ۳۰ روزه" },
  "subscriptionActivationStatus": "ACTIVATED"
}
```

`subscriptionActivationStatus`: `ACTIVATED` یا `PENDING`، مستقل از وضعیت جاری دسترسی اشتراک. در `VIGO` شناسه `id` همان Order ID است؛ در `MANUAL_ENTRY` شناسه Receipt و در `PLAN_ASSIGNMENT` شناسه Subscription است. ممکن است عدد `id` در سه نوع تکراری باشد؛ برای React key و انتخاب رکورد **از `recordKey` استفاده کنید**. برای تاریخ ستون سوابق، فیلد `occurredAt` را استفاده کنید که در همه انواع موجود است. `paidAt` برای تخصیص عمداً `null` است. فیلدهای `athleteId`، `athleteName` و در خرید ویگو `coachAthleteId` می‌توانند `null` باشند. فیلدهای اختصاصی یک نوع ممکن است در انواع دیگر وجود نداشته باشند.

### معنی شاخص‌ها (Summary, Buckets, ByAthlete)

| Field | معنی |
|---|---|
| `totalReceivedAmount` | دریافتی واقعی گزارش‌شده: `manualNetAmount + vigoRealAmount` |
| `manualGrossAmount` | مجموع رسیدهای ثبت دستی، حتی ابطال‌شده (بدون تخصیص) |
| `manualReversedAmount` | مجموع رسیدهای ثبت دستی ابطال‌شده |
| `manualNetAmount` | `manualGrossAmount - manualReversedAmount` |
| `planAssignmentAmount` | مجموع مبلغ تخصیص‌های پلن، بر مبنای مبلغ فعلی اشتراک؛ لزوماً دریافت‌شده نیست |
| `manualAccountingAmount` | `manualNetAmount + planAssignmentAmount`؛ جمع ارزش رکوردهای دستی، **نه درآمد واقعی یا بدهی خالص** |
| `vigoRealAmount` | مجموع خریدهای تسویه واقعی |
| `vigoTestAmount` | مجموع خریدهای تستی، خارج از دریافتی واقعی |
| `vigoUnknownAmount` | خریدهای دارای مدرک تسویه اما نوع نامشخص، خارج از دریافتی واقعی |
| `count` | تعداد تمام رکوردهای منطبق با فیلتر، شامل تخصیص، تستی و ابطال‌شده |
| `planAssignmentCount` | تعداد تخصیص‌ها، حتی رایگان |
| `manualEntryCount` | تعداد رسیدهای ثبت دستی، حتی ابطال‌شده |

برای نمودارها و کارت‌های مالی، مبلغ تخصیص و دریافتی واقعی را به‌صورت جدا نمایش دهید. `manualAccountingAmount` ممکن است هم مبلغ قرارداد و هم رسید همان شاگرد را شامل شود؛ از آن به‌عنوان سود، طلب یا درآمد استفاده نکنید. ابطال رسید، در گزارش تاریخ **پرداخت اصلی** اثر می‌گذارد، نه در یک Bucket مستقلِ تاریخ ابطال. برای مشاهده تاریخ ابطال از `reversedAt` استفاده کنید.

## 4. اندپوینت مستقل نمودار (جدید)

```http
GET /api/v1/coaches/me/finance/payments/series?source=MANUAL&manualType=PLAN_ASSIGNMENT&from=2026-12-01T00:00:00Z&to=2027-01-01T00:00:00Z&granularity=WEEK&timezone=UTC&weekStartsOn=MONDAY&includeEmpty=false
```

بدون Body؛ HTTP 200. تمام فیلترهای مشترک بخش ۳ را می‌گیرد؛ پارامترهای Pagination و Sort مخصوص گزارش کامل هستند و اینجا لازم نیستند. این Endpoint فقط داده سری زمانی را واکشی می‌کند، نه `summary`، `payments` یا `byAthlete`.

`data` نمونه:

```json
{
  "currency": "IRR",
  "series": {
    "timezone": "UTC",
    "granularity": "WEEK",
    "weekStartsOn": "MONDAY",
    "includeEmpty": false,
    "buckets": [
      {
        "start": "2026-12-28T00:00:00Z",
        "end": "2027-01-01T00:00:00Z",
        "totalReceivedAmount": "0",
        "manualGrossAmount": "0",
        "manualReversedAmount": "0",
        "manualNetAmount": "0",
        "vigoRealAmount": "0",
        "vigoTestAmount": "0",
        "vigoUnknownAmount": "0",
        "count": 1,
        "planAssignmentAmount": "3000000",
        "manualAccountingAmount": "3000000",
        "planAssignmentCount": 1,
        "manualEntryCount": 0
      }
    ]
  }
}
```

`buckets` همیشه صعودی براساس زمان است. `start/end` UTC Instant هستند و Bucket ابتدایی و انتهایی به بازه درخواستی محدود می‌شوند. در `includeEmpty=true` بازه فاقد داده با Count و مبلغ صفر برمی‌گردد؛ در حالت `false` ممکن است `buckets: []` باشد. مبلغ صفر برای تخصیص رایگان با `count > 0` همچنان Bucket دارد. فرانت می‌تواند سری‌های مختلف مثل `totalReceivedAmount`، `manualNetAmount`، `planAssignmentAmount`، `vigoRealAmount` یا `count` را بدون درخواست جدا برای هر شاخص روی نمودار رسم کند.

## 5. ثبت دستی رسید شاگرد

```http
POST /api/v1/coaches/me/finance/payments/manual
```

بدون Query Parameter. Body:

```json
{
  "coachAthleteId": 81,
  "amount": 2000000,
  "currency": "IRR",
  "method": "CARD_TRANSFER",
  "paidAt": "2026-12-28T11:00:00Z",
  "note": "دریافت کارت به کارت",
  "idempotencyKey": "07c4cf5d-49ff-45d2-8e02-bb4d04e3df9e"
}
```

| Field | Type / قواعد |
|---|---|
| `coachAthleteId` | Long مثبت؛ شاگرد فعال و متعلق به مربی، چه دارای حساب باشد چه نباشد |
| `amount` | عدد صحیح ۱ تا 9007199254740991، ریال |
| `currency` | فقط `IRR` |
| `method` | فقط `CASH`, `CARD_TRANSFER`, `BANK_TRANSFER`, `OTHER`؛ `CHECKOUT` و `ASSIGNMENT` ممنوع |
| `paidAt` | Instant، نمی‌تواند در آینده باشد |
| `note` | اختیاری، حداکثر ۵۰۰ کاراکتر؛ متن خالی به null تبدیل می‌شود |
| `idempotencyKey` | UUID الزامی؛ برای هر ثبت جدید یک UUID، برای Retry همان UUID و Body |

HTTP 201 برای ایجاد، HTTP 200 برای تکرار دقیق همان درخواست. `data` همان ساختار کامل `MANUAL_ENTRY` در نمونه بخش ۳ است، از جمله `manualType`، `recordKey` و `occurredAt`. تکرار با کلید قبلی و داده متفاوت خطای 409 می‌دهد. ثبت دستی برای تخصیص اشتراک دوباره فراخوانی نشود. این Endpoint صرفاً رسید ثبت می‌کند و اشتراک ایجاد نمی‌کند.

## 6. ابطال رسید ثبت دستی

```http
POST /api/v1/coaches/me/finance/payments/manual/{receiptId}/reverse
```

Path parameter: `receiptId` شناسه مثبت **رکورد `MANUAL_ENTRY`**. بدون Query Parameter.

```json
{
  "reason": "ثبت اشتباه مبلغ",
  "idempotencyKey": "b717b209-9847-412f-bc4b-aed63025ab54"
}
```

`reason`: متن غیرخالی و حداکثر ۵۰۰ کاراکتر؛ `idempotencyKey`: UUID الزامی. HTTP 200 برای ابطال و تکرار دقیق همان ابطال؛ رسید حذف نمی‌شود. `data`:

```json
{
  "id": 140,
  "source": "MANUAL",
  "manualType": "MANUAL_ENTRY",
  "recordKey": "MANUAL_ENTRY:140",
  "coachAthleteId": 81,
  "athleteId": null,
  "athleteName": "علی رضایی",
  "amount": "2000000",
  "currency": "IRR",
  "method": "CARD_TRANSFER",
  "status": "REVERSED",
  "occurredAt": "2026-12-28T11:00:00Z",
  "paidAt": "2026-12-28T11:00:00Z",
  "createdAt": "2026-12-28T11:05:00Z",
  "note": "دریافت کارت به کارت",
  "reversedAt": "2026-12-28T12:00:00Z",
  "reversalReason": "ثبت اشتباه مبلغ"
}
```

دکمه ابطال فقط زمانی نمایش داده شود که `manualType === 'MANUAL_ENTRY' && status === 'RECORDED'`. برای تخصیص پلن و خرید ویگو این Endpoint استفاده نشود؛ عدد شناسه‌ها بین انواع مختلف مشترک است. ابطال هیچ پرداخت واقعی بانکی را برگشت نمی‌زند و تأثیری بر اشتراک ندارد.

## 7. تخصیص پلن (قرارداد فعلی، رفتار مالی جدید)

```http
POST /api/v1/coaches/me/athletes/{athleteId}/subscriptions
```

`athleteId` در این مسیر همان `coachAthleteId` مثبت است. بدون Query Parameter. Body نمونه:

```json
{
  "planId": 42,
  "assessmentRequired": false,
  "idempotencyKey": "dd835cf1-85d8-4270-ad53-6ca701d726a9",
  "startsAt": "2027-01-01T10:00:00Z",
  "durationDays": 30,
  "amount": 3000000,
  "description": "تخصیص برنامه",
  "basicInfo": { "ageYears": 28, "heightCm": 178, "weightKg": 75 }
}
```

`planId` مثبت، `assessmentRequired` Boolean و `idempotencyKey` الزامی هستند. `startsAt` اختیاری (پیش‌فرض اکنون)، `durationDays` اختیاری ۱..۳۶۵ (پیش‌فرض مدت پلن)، `amount` اختیاری عدد صحیح نامنفی (پیش‌فرض قیمت پلن)، `description` اختیاری تا ۲۰۰۰ کاراکتر. اگر ارزیابی لازم نیست، اطلاعات پایه شامل سن ۱..۱۲۰، قد ۳۰..۳۰۰ سانتی‌متر و وزن ۱..۷۰۰ کیلوگرم الزامی است؛ در حالت ارزیابی لازم نباید اطلاعات پایه را مربی بفرستد.

HTTP 201؛ Retry دقیق همان تخصیص نیز HTTP 201 و همان `subscription_id` است. `data` نمونه قرارداد فعلی Summary:

```json
{
  "subscription_id": 140,
  "athlete_id": null,
  "athlete_display_name": "علی رضایی",
  "plan_id": 42,
  "plan_title": "برنامه تمرین ۳۰ روزه",
  "subscription_status": "ACTIVE",
  "starts_at": "2027-01-01T10:00:00Z",
  "ends_at": "2027-01-31T10:00:00Z",
  "delivery_status": "WAITING_FOR_PROGRAM",
  "program_revision": 0,
  "program_assigned_at": null,
  "roster_athlete_id": 81,
  "assessment_status": "NOT_REQUIRED",
  "can_send_program": true,
  "source": "COACH_ASSIGNED",
  "account_linked": false,
  "workflow_status": "WAITING_FOR_PROGRAM",
  "shared_file_available": false,
  "required_services": ["WORKOUT"],
  "draft_services": [],
  "missing_services": ["WORKOUT"],
  "published_services": [],
  "can_publish": false,
  "amount": 3000000,
  "currency": "IRR",
  "duration_days": 30,
  "description": "تخصیص برنامه",
  "program_source": null,
  "basic_info_status": "COMPLETED",
  "basic_info_responder": "COACH",
  "scheduled_ends_at": "2027-01-31T10:00:00Z",
  "ended_at": null,
  "end_reason": null,
  "can_end": true
}
```

وضعیت‌های workflow و امکان انتشار برحسب زمان، ارزیابی و خدمات اشتراک تعیین می‌شوند؛ نمونه برای قرارداد فیلدهاست. نتیجه موفق تخصیص یعنی رکورد `PLAN_ASSIGNMENT` با همان `subscription_id` در گزارش مالی وجود دارد. بعد از موفقیت، Cache گزارش مالی را invalidate کنید.

### ویرایش تخصیص

```http
PATCH /api/v1/coaches/me/subscriptions/{subscriptionId}
```

`subscriptionId`: Long مثبت؛ بدون Query Parameter. Body:

```json
{
  "amount": 3500000,
  "description": "اصلاح مبلغ تخصیص"
}
```

هر دو فیلد اختیاری؛ `amount` عدد صحیح نامنفی، `description` حداکثر ۲۰۰۰ کاراکتر. فقط اشتراک تخصیصی قابل ویرایش مطابق محدودیت‌های قبلی است. HTTP 200 با همان ساختار Summary بالا و مبلغ/توضیح جدید. تاریخ و شناسه رکورد مالی ثابت می‌ماند. بعد از ویرایش، گزارش مالی را Refresh کنید.

Endpointهای لغو، پایان و حذف اشتراک (`PATCH .../{subscriptionId}/cancel`، `PATCH .../{subscriptionId}/end`، `DELETE .../{subscriptionId}`) هیچ تغییر قراردادی ندارند و سابقه مالی را حذف یا ابطال نمی‌کنند.

## 8. خطاها

خطاهای بیزنس با Envelope معمول پروژه (`success: false`، `code`، `message`، `messageFa`، `data`، `timestamp`) هستند. برای اعتبارسنجی ممکن است `data` شامل لیست FieldIssue باشد. پاسخ امنیتی تابع SecurityConfig است.

| HTTP | Code | معنی |
|---|---|---|
| 400 | `VALIDATION_FAILED` | ورودی الزامی، Enum، نوع یا محدودیت فیلد نامعتبر |
| 400 | `INVALID_REQUEST` | بازه زمانی، timezone یا روش/زمان ثبت رسید نامعتبر |
| 401 | `UNAUTHORIZED` | توکن نامعتبر یا غایب |
| 403 | `FORBIDDEN` | نقش مجاز نیست یا مربی تأییدشده نیست |
| 404 | `NOT_FOUND` | شاگرد/رسید/اشتراک متعلق به مربی نیست یا وجود ندارد؛ ثبت برای شاگرد آرشیوشده نیز 404 |
| 409 | `IDEMPOTENCY_CONFLICT` | کلید ثبت/ابطال قبلاً با درخواست متفاوت استفاده شده |
| 409 | `PAYMENT_ALREADY_REVERSED` | تلاش برای ابطال مجدد با درخواست متفاوت |
| 409 | `ASSIGNMENT_KEY_REUSED` | کلید تخصیص قبلاً با درخواست متفاوت استفاده شده |
| 409 | `SUBSCRIPTION_OVERLAP` | اشتراک همپوشان |
| 409 | `SUBSCRIPTION_CLOSED`, `SUBSCRIPTION_DELETED`, `NOT_COACH_ASSIGNED` | محدودیت موجود اشتراک |
| 409 | `PLAN_ARCHIVED`, `PLAN_INACTIVE`, `PLAN_SERVICES_MISSING`, `ASSESSMENT_DISABLED`, `ASSESSMENT_SCOPE_UNAVAILABLE` | محدودیت‌های تخصیص |
| 400 | `BASIC_INFO_REQUIRED`, `BASIC_INFO_ATHLETE_ONLY`, `INVALID_SUBSCRIPTION_PERIOD` | اطلاعات پایه یا زمان‌بندی نامعتبر تخصیص |
| 503 | `FINANCE_REPORT_UNAVAILABLE` | عدم دسترسی موقت به گزارش یا پایگاه داده؛ گزارش ناقص یا صفر جعلی برنمی‌گردد |

## 9. چک‌لیست فرانت‌اند

1. در گزارش مالی سه برچسب نشان بدهید: «خرید از ویگو»، «پرداخت دستی — تخصیص پلن»، «پرداخت دستی — ثبت دستی».
2. برای نمایش مجموع ثبت دستی، `manualAccountingAmount` صرفاً به‌عنوان ارزش رکوردهای دستی؛ برای دریافتی واقعی، `totalReceivedAmount`. مبلغ تخصیص را جداگانه نمایش دهید.
3. فرم ثبت دستی فقط برای شاگرد و برای دریافت واقعی وجه باشد؛ در Flow تخصیص هیچ درخواست `/manual` اضافه نکنید.
4. از `recordKey` برای کلید رکورد و `occurredAt` برای تاریخ سطر استفاده کنید. در تخصیص، هدایت به صفحه اشتراک با `subscriptionId` ممکن است.
5. تغییر تنظیمات چارت را با `/series` انجام دهید؛ هنگام تغییر فیلترهای اصلی، گزارش کامل و چارت سازگار باشند.
6. پس از ساخت، ویرایش تخصیص، ثبت و ابطال دستی، Query Cache مالی مربوط به مربی و شاگرد را invalidate کنید.
7. وضعیت‌های تستی/نامشخص و ابطال‌شده را با برچسب جدا توضیح دهید. رسید ابطال‌شده و تخصیص قابل ابطال از Endpoint رسید نیستند.
8. برای مبلغ‌ها از رشته عددی ریال و `BigInt` استفاده کنید؛ شناسه شاگرد با شناسه حساب کاربری اشتباه نشود.

Migration: `V41__coach_finance_assignments.sql` (بدون backfill یا ایجاد رسید مصنوعی). Bruno: `api-collection/service/Coach Finance/`.

پیش از انتشار، Migration و تست یکپارچه مالی روی PostgreSQL اجرا شوند. در محیط فعلی اجرا/کامپایل Java و تست‌های API و Service ممکن بود، اما اجرای PostgreSQL تعبیه‌شده توسط محدودیت اجرای `initdb.exe` ویندوز مسدود شد.
