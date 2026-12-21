# Handoff - Multi-Event Management System (Backend + Migration + JavaFX GUI)

هذا التسليم بيوسّع مشروع `qr-event-system-backend-phase5-no-gui` من نظام فعالية
واحدة إلى نظام إدارة **فعاليات متعددة** كامل: قاعدة بيانات جديدة بترحيل آمن،
بروتوكول موسّع، ثلاث واجهات JavaFX (أدمن / مشارك / متطوع) بالعربية والإنجليزية،
واختبارات شاملة. التفاصيل الكاملة للأوامر والإعدادات في `README.md`، وتفاصيل
الواجهات في `HANDOFF-GUI.md`.

## اللي اتعمل

| المحور | التفاصيل |
| --- | --- |
| قاعدة البيانات | جدول `events` + جدول `volunteer_events` + عمود `event_id` في `registrations` و`attendees`. الإصدارات عبر `PRAGMA user_version`: `0` = قديم، `2` = متعدد الفعاليات. `schema.sql` للإنشاء الجديد فقط (بدون فعاليات وهمية). |
| الترحيل | `--migrate` أو تلقائيًا عند تشغيل السيرفر: نسخة احتياطية موثّقة (`VACUUM INTO` + `integrity_check`) في `runtime.backups.dir` باسم `pre-v2-<timestamp>.db` أولًا، ثم ترحيل داخل معاملة `BEGIN IMMEDIATE` واحدة، ثم تحقق بعد الـ commit، واسترجاع تلقائي من النسخة عند أي فشل. الترحيل Idempotent. بينشئ فعالية واحدة `PUBLISHED` من إعدادات `event.*` (مع تفضيل قيم `settings` القديمة للاسم وبيانات الدفع)، ويحافظ على كل الـ IDs والـ tokens والحالات والملاحظات، ويسند كل المتطوعين القدامى للفعالية القديمة. |
| الإعدادات | `event.currency` (default `EGP`)، `security.lookup.maxAttempts=60`، `security.lookup.windowSeconds=3600`. `event.*` القديمة بقت بتغذي الترحيل و`GET_PUBLIC_CONFIG` القديم، و`event.maxCompanions`/`event.currency` كقيم افتراضية للفعاليات الجديدة. |
| البروتوكول | أوامر عامة جديدة: `GET_PUBLISHED_EVENTS`, `GET_EVENT_DETAILS`, `GET_EVENT_IMAGE`, `GET_REGISTRATION_STATUS`, `GET_MY_TICKET_QR`. أوامر أدمن: `CREATE_EVENT`, `UPDATE_EVENT`, `PUBLISH_EVENT`, `CLOSE_EVENT_REGISTRATION`, `CANCEL_EVENT`, `GET_ADMIN_EVENTS`, `GET_EVENT_STATISTICS`, `ADMIN_LIST_ATTENDEES`, `ADMIN_REPORT_CSV`, `ADMIN_ASSIGN_VOLUNTEER`, `ADMIN_UNASSIGN_VOLUNTEER`. `REGISTER` بقى يتطلب `eventId`، وكل أوامر الأدمن والمتطوع الخاصة بفعالية بقت Event-scoped. `GET_PUBLIC_CONFIG` باقي للتوافق القديم. |
| السعة | الحجز بيتحسب للـ pending + accepted (بما فيهم المرافقين)، والرفض بيحرر المقاعد. التحقق النهائي جوه `BEGIN IMMEDIATE` فمفيش Overbooking تحت التزامن. |
| التكرار | تسجيل نشط واحد (غير مرفوض) لكل بريد لكل فعالية؛ نفس البريد مسموح في فعاليات مختلفة. حد المرافقين 4 زي ما هو. |
| المتطوعون | كل متطوع بيشوف الفعاليات المسندة له بس، والـ check-in مربوط بفعالية محددة وبإسناد في `volunteer_events`. النتائج: `VALID` / `Ticket already used` / `Ticket not found` / `Wrong event...` / `Volunteer is not authorized...` / `Event is cancelled` / `Event is not open for check-in` / `Registration is not accepted`. الاستخدام لمرة واحدة بـ `UPDATE ... WHERE used = 0` جوه معاملة. |
| خصوصية المشارك | `GET_REGISTRATION_STATUS` و`GET_MY_TICKET_QR` بيتطلبوا `registrationId` + `email` معًا، ومفيش IDOR، وعليهم Rate limit مستقل. |
| الواجهات | `Gui.java` (أساس مشترك: مؤشر تحميل في الشريط العلوي، تبديل لغة EN/AR مع RTL، TLS)، `AdminApp.java` (5 تابات: الفعاليات، التسجيلات، الحضور والرموز، التقارير، المتطوعون)، `ClientApp.java` (تعلّم الفعاليات ككروت بصور/وصف مختصر/تاريخ/مكان/سعر/مقاعد/شارة حالة + صفحة تفاصيل كاملة + تسجيل فعالية محددة + تسجيلاتي)، `VolunteerApp.java` (اختيار الفعالية + تسجيل الحضور). |
| الترجمة | `i18n/text.properties` و`text_ar.properties` بنفس المفاتيح بالكامل (الأربعين مفتاح القديمين محفوظين + مفاتيح جديدة)، و`I18nTest` بيتأكد من التطابق ومن كل مفتاح مستخدم في كود الواجهات. |
| اختبارات | 156 اختبار في 23 كلاس تحت `mvn clean verify` (تفاصيل تحت). |

## الملفات

### ملفات جديدة أو معدّلة بشكل جوهري

| الملف | وظيفته |
| --- | --- |
| `src/main/resources/schema.sql` | مخطط الإصدار 2 الجديد (فعاليات + جدول الإسناد + أعمدة `event_id` + فهارس) |
| `src/main/java/com/qrevent/event/EventService.java` | إنشاء/تعديل/نشر/إغلاق/إلغاء الفعاليات، الكتالوج العام، الصور، الإحصائيات، `legacyPublicConfig` (hardening: `GET_EVENT_IMAGE` يرفض الصور غير JPEG مكتمل أو فائقة الحجم) |
| `src/main/java/com/qrevent/db/Database.java` | `PRAGMA user_version`، `migrateIfNeeded` (نسخة موثقة ← معاملة واحدة ← تحقق ← استرجاع)، `backupTo`، `backup`، فتح اتصال بوضع `BEGIN IMMEDIATE` و`busy_timeout=15000` |
| `src/main/java/com/qrevent/db/Repositories.java` | كل SQL الجديد: `Events`, `VolunteerEvents`, `Registrations` مع event scope، `Attendees` مع event scope، `Attendees.findById`/`search` |
| `src/main/java/com/qrevent/App.java` | أوامر `--migrate` و`--backup <path>` بجانب `--init-db` و`--hash-password` |
| `src/main/java/com/qrevent/Config.java` | `eventCurrency`, `lookupMaxAttempts`, `lookupWindowSeconds`, `withDatabase` |
| `src/main/java/com/qrevent/protocol/Command.java` | كل الأوامر الجديدة |
| `src/main/java/com/qrevent/protocol/Payload.java` | تحليل أعداد صحيحة (integer) بدل التقريب |
| `src/main/java/com/qrevent/gui/EventPresentation.java` | قواعد التقديم للكروت والصفحة التفاصيل (توحيد الحالة، الشارة، السعر، نص التسجيل، متطلب الدفع) |
| `src/main/java/com/qrevent/gui/EventImageCache.java` | كاش للصور المحلّقة (LRU) مع طلب `GET_EVENT_IMAGE` واحد لكل حدث متزامن وقراءة JPEGs خارج الفريدة |
| `src/main/java/com/qrevent/gui/LruCache.java` | LRU عادية (AccessOrder) |
| `src/main/java/com/qrevent/server/Router.java` | توجيه الأوامر الجديدة والتحقق من الدور |
| `src/main/java/com/qrevent/registration/RegistrationService.java` | تسجيل مربوط بفعالية، فحص نافذة التسجيل والسعة داخل المعاملة، حالة التسجيل وتذكرة المشارك |
| `src/main/java/com/qrevent/registration/RegistrationValidator.java` | إثبات الدفع اختياري للفعاليات المجانية (لو مرفق لازم يكون صالح) + إصلاح `RegistrationService` عشان `paymentRequired` لكل فعالية |
| `src/main/java/com/qrevent/admin/AdminService.java` | كل عمليات الأدمن Event-scoped + الإسناد + قائمة الحضور + CSV + التذاكر |
| `src/main/java/com/qrevent/volunteer/VolunteerService.java` | `events()` للفعاليات المسندة، Check-in وLookup مربوطين بفعالية وإسناد |
| `src/main/java/com/qrevent/gui/Gui.java` | الأساس المشترك (شريط علوي، لغة/اتجاه، مؤشر انشغال، استدعاءات غير متزامنة، مساعدات JSON/جداول/صور/تنسيق) |
| `src/main/java/com/qrevent/gui/AdminApp.java` | واجهة الأدمن متعددة الفعاليات |
| `src/main/java/com/qrevent/gui/ClientApp.java` | واجهة المشارك (تعلّم الفعاليات ككروت بصور، صفحة تفاصيل، تسجيل) |
| `src/main/java/com/qrevent/gui/VolunteerApp.java` | واجهة المتطوع |
| `src/main/resources/i18n/text.properties`, `text_ar.properties`, `app.css` | مفاتيح EN/AR متطابقة + تنسيقات جديدة |
| `config/server.properties.example` | `event.currency`, `security.lookup.*`, تعليقات الترحيل (بدون أي أسرار حقيقية) |
| `README.md`, `HANDOFF.md`, `HANDOFF-GUI.md` | التوثيق |

### الاختبارات (156 اختبار)

تحت `src/test/java/com/qrevent/`:

| الملف | العدد | يغطي |
| --- | --- | --- |
| `db/MigrationTest.java` | 11 | ترحيل قاعدة قديمة، حفظ IDs/tokens/status/notes، إسناد المتطوعين، النسخة الموثقة، Idempotency، الاسترجاع عند الفشل، `--backup` |
| `event/EventServiceTest.java` | 14 | CRUD، دورة الحياة، الصلاحيات، التحقق من النشر، التعديل بعد النشر، الصور، الكتالوج العام والتفاصيل، الإحصائيات |
| `registration/EventRegistrationRulesTest.java` | 11 | `REGISTER` بـ `eventId`، السعة والمرافقون، التكرار لكل فعالية، التزامن/عدم الحجز الزائد، نافذة التسجيل، الرفض يحرر المقاعد، Lookup وQR بدون IDOR |
| `registration/RegistrationValidatorTest.java` | 9 | قواعد البيانات والهاتف والبريد والمرافقين + إثبات الدفع الاختياري |
| `admin/AdminEventScopeTest.java` | 10 | ربط كل عمليات الأدمن بالفعالية، الحضور، CSV، القرارات، الإسناد، الإحصائيات |
| `volunteer/VolunteerCheckInTest.java` | 9 | الإسناد، الفعاليات المسندة، نتائج الـ Check-in المختلفة، التزامن، استخدام لمرة واحدة، الـ Lookup |
| `protocol/PayloadTest.java` | 8 | قراءة الحقول والتحقق |
| `ConfigTest.java` | 6 | الإعدادات الجديدة والافتراضية والرفض |
| `AppMaintenanceTest.java` | 7 | أوامر `--init-db`, `--migrate`, `--backup`, `--hash-password` |
| `gui/I18nTest.java` | 6 | تطابق مفاتيح EN/AR، حفظ المفاتيح القديمة، UTF-8 العربي، كل المفاتيح المستخدمة في الواجهات، fallback |
| `event/EventImageAccessTest.java` | 6 | hardening `GET_EVENT_IMAGE` (صلاحية، خلل JPEGs، حدود) |
| `gui/EventImageCacheTest.java` | 4 | كاش الصور (LRU، حد الأدنى، تجزئة JPEGs) |
| `gui/EventPresentationTest.java` | 9 | قواعد التقديم (الحالة، الشارة، السعر، الفصل، نص التسجيل، متطلب الدفع) |
| `gui/LruCacheTest.java` | 6 | LRU (إزالة القديم، حد الحدود) |
| `AdminServiceTest` | 4 | اختبارات الأدمن (ربط الحدود بالفعالية، الحضور، CSV، القرارات، الإسناد، الإحصائيات) |
| `VolunteerServiceTest` | 5 | اختبارات المتطوعون (الإسناد، الفعاليات المسندة، نتائج الـ Check-in، التزامن، استخدام لمرة واحدة) |
| `RegistrationServiceTest` | 8 | اختبارات التسجيل (القواعد، المرافقون، المكرر، النافذة، الرفض) |
| `ImageStoreTest` | 6 | اختبارات تخزين الصور (JPEG/PNG/WebP، 6MB، المسارات) |
| `QrTicketsTest` | 4 | اختبارات QR التذاكر |
| `AuthTest` | 3 | اختبارات المصادقة والجلسات |
| `CodecTest` | 9 | اختبارات Codec |
| `ServerIntegrationTest` | 1 | اختبارات TLS |

### نسخة احتياطية قبل التعديل

`D:\qr-event-system-gui\_backup\pre-multievent` فيها نسخة كاملة من المشروع قبل
أي تعديل (ما عدا `target`). المشروع ليس Git repo، فمفيش commits.

## التشغيل (PowerShell)

Maven على الجهاز ده مش على `PATH`، استخدم المسار الكامل:

```powershell
# اختبارات كاملة
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" clean verify

# التحقق من الترحيل على نسخة من قاعدة البيانات الحقيقية (من غير لمس الأصل)
java -jar target\qr-event-system-2.0.0.jar --migrate --config config\server.properties --db C:\temp\copy\event.db
# أو نسخة احتياطية موثقة لأي مسار
java -jar target\qr-event-system-2.0.0.jar --backup data\backups\manual.db --config config\server.properties

# تشغيل السيرفر
java -jar target\qr-event-system-2.0.0.jar --config config\server.properties

# تشغيل الواجهات (في نافذة تانية، والسيرفر شغال)
$env:QR_TLS_PASSWORD = "changeit"
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" javafx:run "-Dgui=AdminApp"
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" javafx:run "-Dgui=ClientApp"
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" javafx:run "-Dgui=VolunteerApp"
```

## ملاحظات مهمة

- **قاعدة البيانات الحقيقية `data/event.db` لم تُلمس** أثناء الاختبارات ولا
  التحقق؛ الترحيل اتمر على نسخة منها في مجلد مؤقت.
- **الترحيل تلقائي عند بدء السيرفر**: أول تشغيل للسيرفر على `data/event.db`
  هيعمل نسخة موثقة في `data/backups/` ثم يرقّي القاعدة. لو عايز تتحكم فيه
  يدويًا، شغّل `--backup` و`--migrate` قبل تشغيل السيرفر.
- **الرجوع (Rollback)**: وقف السيرفر، انسخ ملف `pre-v2-*.db` فوق `data/event.db`
  وامسح `event.db-wal` و`event.db-shm`.
- **التوافق**: `GET_PUBLIC_CONFIG` لسه شغال للعملاء القدامى لكن `REGISTER`
  القديم بدون `eventId` مرفوض.
- **الواجهة**: مفيش كاميرا/ماسح QR؛ المتطوع بيلصق أو يكتب محتوى QR
  (`QREVENT:TICKET:<token>`) أو رمز التذكرة، أو يستخدم البحث اليدوي. رسائل
  أخطاء السيرفر بتظهر بالإنجليزية، والعناوين والنتائج المعروفة مترجمة.
- **الإيميل**: لما `mail.enabled=false` (الوضع الحالي) التذاكر بتتولد لكن مش
  بتتبعت، و`ADMIN_RESEND_TICKET` بيرجع `{sent:false}` والواجهة بتوضح كده.
- **غير منفّذ**: Announcements/Multicast، تعديل إعدادات `server.properties`
  من داخل النظام، استيراد بيانات Python القديمة، جدولة نسخ احتياطي تلقائية.
