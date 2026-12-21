# Handoff - JavaFX GUI (Admin / Participant / Volunteer)

الواجهات الثلاثة موجودة في `src/main/java/com/qrevent/gui/` وبتتكلم نفس بروتوكول
TLS مع السيرفر. مفيش Swing ومفيش أي API أو سيرفر إضافي. اللغتان English/العربية
مع RTL، وكل طلب شبكة بيتم برّه JavaFX thread مع مؤشر تحميل في الشريط العلوي.

## الملفات

| الملف | الدور |
| --- | --- |
| `Gui.java` | الأساس المشترك: `start`/`show`، الشريط العلوي (اسم النظام + مؤشر انشغال + زر اللغة + زر الخروج)، تبديل `NodeOrientation` للعربية، `call(...)` غير المتزامن مع `CompletableFuture` و`Platform.runLater`، معالجة `UNAUTHORIZED`/`SESSION_EXPIRED` (بس لو الجلسة مستخدمة) بإنهاء الجلسة، TLS client (`qr.host`/`qr.port`)، مساعدات الواجهة (`card`, `row`, `scroll`, `textField`, `passwordField`, `area`, `titleLabel`, `wrappedLabel`, `col`, `grid`, `table`, `onDoubleClick`, `popup`, `popupImage`, `stringConverter`)، مساعدات JSON (`json`, `str`, `lng`, `intg`, `dbl`, `boolv`, `arr`, `obj`)، ومساعدات الترجمة/التنسيق (`locStatus`, `locAvailability`, `yesNo`, `priceText`, `dateText`, `toApiDateTime`, `MAX_IMAGE_BYTES = 6MB`). |
| `AdminApp.java` | واجهة الأدمن (5 تابات). |
| `ClientApp.java` | واجهة المشارك: تاب Available events (كروت بصورة الفعالية الحقيقية عبر `GET_EVENT_IMAGE` + الاسم + الوصف المختصر + تاريخ/مكان/السعر/المقاعد/شارة الحالة، مع Refresh وإعادة بناء عدد الأعمدة حسب عرض النافذة) وتبي My registrations. |
| `VolunteerApp.java` | واجهة المتطوع (تسجيل دخول ← اختيار فعالية ← Check-in). |
| `EventPresentation.java` | قواعد التقديم للكروت والصفحة التفاصيل (توحيد الحالة، الشارة، السعر، نص التسجيل، متطلب الدفع). |
| `EventImageCache.java` | كاش للصور المحلّقة (LRU) مع طلب `GET_EVENT_IMAGE` واحد لكل حدث متزامن وقراءة JPEGs خارج الفريدة. |
| `LruCache.java` | LRU عادية (AccessOrder). |
| `src/main/resources/i18n/text.properties` / `text_ar.properties` | كل النصوص EN/AR بنفس المفاتيح (الأربعين القديمة + الجديدة). |
| `src/main/resources/i18n/app.css` | التنسيقات: القواعد الست القديمة + `.brand`, `.barButton`, `.barText`, `.busy`, `.title`, `.stat`, `.statValue`, `.statLabel`, `.fieldLabel`, `.csv`, `.cardsScroll`, `.eventCard` (وما يتعلق بالhover), `.eventImageArea`, `.eventImagePlaceholder`, `.eventSpinner`, `.badge` (وما يتعلق بالأنواع), `.eventCardTitle`, `.eventCardDesc`, `.eventCardInfo`, `.eventCardPrice`, `.eventCardButton`, `.eventsPlaceholder`, `.eventsError`, `.eventHero`, `.detailTitle`, `.eventDetailPanel`, `.detailValue`, `.detailText`, `.registerNote`. |
| `src/test/java/com/qrevent/gui/I18nTest.java` | تطابق مفاتيح EN/AR، عدم وجود قيم فاضية، حفظ المفاتيح القديمة، تحميل العربي UTF-8، وفحص كود الواجهات إن كل مفتاح حرفي مستخدم موجود في الملفين. |

## AdminApp

- **تسجيل الدخول**: `ADMIN_LOGIN` → يخزن `sessionToken` ويعيد بناء الواجهة. زر Logout في الشريط العلوي يبعت `LOGOUT` وينهي الجلسة.
- **EventPicker** (مشترك بين التابات): `ComboBox<EventOption>` بيحمل `GET_ADMIN_EVENTS` ويحافظ على آخر فعالية مختارة في `selectedEventId` (حتى بعد تغيير اللغة أو إعادة البناء) ولو مش موجودة يختار أول فعالية. `EventOption` كلاس داخلي غير static و`toString()` مترجم (`#id · name (status)`).
- **تاب Events**:
  - كروت إحصائيات من `dashboard`: Total / Published / Draft / Closed / Cancelled / Registrations / Approved attendees.
  - فلتر حالة (`ALL` + الحالات) + بحث + Refresh → `GET_ADMIN_EVENTS`.
  - جدول: ID، الاسم، الحالة، حالة التسجيل، البداية، المكان، المقاعد المحجوزة/السعة، Pending، Approved attendees، Checked in، Attendance %.
  - أزرار: Create event، Details، Edit، Publish، Close registration، Cancel event — والأزرار بتتفعل/تتعطل حسب الحالة (`DRAFT`/`CLOSED` قابلين للنشر، `PUBLISHED` بس يمكن إغلاق تسجيله، الملغى لا يُعدّل ولا يُلغى تاني).
  - Publish/Close/Cancel: تأكيد ثم `PUBLISH_EVENT`/`CLOSE_EVENT_REGISTRATION`/`CANCEL_EVENT` ثم إعادة تحميل الجدول والكروت.
  - Details (أو دبل كليك): `GET_EVENT_STATISTICS` + بيانات الصف + صورة الفعالية (لو موجودة) في نافذة منبثقة.
  - Create/Edit dialog: كل حقول الفعالية، `paymentRequired` بيتبع السعر تلقائيًا للفعالية الجديدة لحد ما المستخدم يغيّره بنفسه، صورة (اختيار/إزالة/معاينة) مع فحص 6MB، تحويل التاريخ من `YYYY-MM-DD HH:MM` أو `T` إلى صيغة الـ API، أرقام محلية (سعر/سعة فاضيين = 0، غير صالح = `invalidNumber`)، الخطأ بيظهر جوه الـ dialog والـ dialog بيفضل مفتوح، وزر الحفظ بيتعطل أثناء الطلب؛ عند النجاح `CREATE_EVENT`/`UPDATE_EVENT` → إغلاق + رسالة `eventSaved` + إعادة تحميل.
- **تاب Registrations**: EventPicker + حالة (`pending`/`accepted`/`rejected` بعرض مترجم) + بحث → `ADMIN_LIST_REGISTRATIONS` (جدول + كارت العدادات واسم الفعالية). Approve/Reject: تأكيد ← `TextInputDialog` لملاحظة اختيارية ← `ADMIN_DECIDE` ← إعادة تحميل. Payment proof: `ADMIN_GET_PAYMENT_PROOF` ← صورة. Attendees & QR: قائمة أزرار لكل حاضر ← `ADMIN_GET_TICKET_QR` ← صورة التذكرة.
- **تاب Attendees & QR**: EventPicker + بحث → `ADMIN_LIST_ATTENDEES`، جدول بكل الحضور وحالة التذكرة ووقت الحضور. Ticket QR (`ADMIN_GET_TICKET_QR`) وResend (`ADMIN_RESEND_TICKET` → رسالة `resendSent`/`resendFailed` حسب `sent`).
- **تاب Reports**: EventPicker → `GET_EVENT_STATISTICS` (ملخص)، Generate report → `ADMIN_REPORT_CSV` (معاينة CSV + عدد الصفوف + اسم الملف)، Save CSV → `FileChooser` وكتابة UTF-8 مع BOM.
- **تاب Volunteers**: إضافة متطوع (اسم + اختيار فعالية أو `None`) → `ADMIN_ADD_VOLUNTEER` ثم نافذة تعرض الـ token في حقل غير قابل للتعديل مع زر Copy (الحقل مش بيظهر في الجدول). جدول: ID، الاسم، Active، Last seen، أسماء الفعاليات المسندة. Toggle (`ADMIN_TOGGLE_VOLUNTEER` بتأكيد)، Assign (`ChoiceDialog<EventOption>` من `GET_ADMIN_EVENTS` → `ADMIN_ASSIGN_VOLUNTEER`)، Unassign (`ChoiceDialog` من فعاليات المتطوع → `ADMIN_UNASSIGN_VOLUNTEER`).

## ClientApp (المشارك)

- **تاب Available events**: `GET_PUBLISHED_EVENTS` (Refresh متاح) → شاشة مراجعة بكروت بصورة: الصورة (من `GET_EVENT_IMAGE` عبر base64، placeholder لو الفعالية مفيش صورة)، الاسم (مختصر)، الوصف المختصر، تاريخ/مكان، السعر (أو Free)، المقاعد المتبقية، شارة الحالة (Open/Upcoming/Fully Booked/Closed/Cancelled). الكروت داخل `ScrollPane` + `TilePane` بعمودين/3 ثابتين حسب عرض النافذة، والنقر على الكرت (أو زر View Details) → `GET_EVENT_DETAILS` + الصورة للحدث المختار، ويبقى مصمم للتفاصيل (صورة كبير مظللة بالـ rounded clip، اسم + شارة، جدول حقول (تواريخ، مكان، سعر، مقاعد، حالة التسجيل، موعد/فتح التسجيل)، وصف كامل، حقل دفع (فقط للفعاليات المدفوعة مع تعليمات الدفع ووسائل الدفع) ونموذج تسجيل مربوط بالحدث المختار (disabled حسب حالة التسجيل).
- **نموذج التسجيل** للفعالية المختارة: الاسم الكامل، البريد، الهاتف، مرافقون (حتى `maxCompanions`، كل صف له Remove)، إثبات دفع (اختيار ملف مع فحص 6MB) مع ملاحظة بتوضح هل الإثبات مطلوب ولا اختياري حسب `paymentRequired`، وزر التسجيل بيتعطل لو `registrationOpen=false` مع رسالة `registrationClosedNote`. عند الإرسال: `REGISTER` بالـ `eventId` (الحدث المختار في التفاصيل) (و`paymentProof` لو موجود) → رسالة بالرقم المرجعي وإعادة بناء الصفحة. لو الحالة غير قابلة للتسجيل تظل الحقول وزر التسجيل disabled.
- **تاب My registrations**: إدخال رقم التسجيل + البريد → `GET_REGISTRATION_STATUS`. يعرض: الاسم/الرقم، الفعالية، الحالة مترجمة، الملاحظة، موعد ومكان الفعالية، السعر، وجدول الحضور (الاسم، هل هو المسجّل الرئيسي، حالة الحضور). زر Ticket QR للمشارك المختار: لو `ticketAvailable=false` يظهر `noTicketYet`، وغير ذلك `GET_MY_TICKET_QR` بنفس `registrationId` + `attendeeId` + البريد المستخدم في الاستعلام → صورة QR. مفيش أي وصول لتذاكر تسجيل آخر (السيرفر بيرفض).

## VolunteerApp (المتطوع)

- **تسجيل الدخول**: `VOLUNTEER_LOGIN` بالـ token (الزر بيتفعل لما الحقل يبقى غير فاضي).
- **اختيار الفعالية**: `VOLUNTEER_EVENTS` → جدول بالفعاليات المسندة للمتطوع فقط (الاسم، البداية، المكان، الحالة، حالة التسجيل، عدد الحضور) + Continue أو دبل كليك + Refresh + رسالة فارغة `noVolunteerEvents` لو مفيش إسناد. عند اختيار فعالية ينتقل لشاشة الـ Check-in.
- **شاشة الـ Check-in**: تعرض الفعالية الحالية + زر Change event.
  - QR/رمز: حقل `scanOrType` + زر Check in (أو Enter) → `VOLUNTEER_CHECK_TICKET` بالمحتوى المُلصق (`QREVENT:TICKET:<token>` أو token خام).
  - نتيجة: لافتة `.ok` (أخضر) أو `.bad` (أحمر)؛ النجاح `outcome_valid — name · email`، والفشل مترجم حسب رسالة السيرفر: `Ticket already used` → `outcome_used`، `Ticket not found` → `outcome_invalid`، `Wrong event…` → `outcome_wrong_event`، `Volunteer is not authorized…` → `outcome_unauthorized`، `Event is cancelled` → `outcome_cancelled`، `Event is not open for check-in` → `outcome_not_open`، `Registration is not accepted` → `outcome_not_accepted`، وأي رسالة أخرى تظهر كما هي. لافتة `.bad` تفضل ظاهرة لحد نتيجة جديدة.
  - Check-in يدوي: بحث بالاسم/البريد/الهاتف → `VOLUNTEER_LOOKUP` للفعالية المختارة → جدول (الاسم، البريد، الهاتف، رئيسي؟، الحالة/وقت الحضور) + Manual check-in → `VOLUNTEER_CHECK_ATTENDEE` ثم إعادة تحميل القائمة.
  - مفيش كاميرا: ملاحظة `cameraNote` بتوضح إن التطبيق بياخد محتوى QR نصًا أو يدوي.
- **تغيير الفعالية** يرجع لشاشة الاختيار؛ **Logout** أو انتهاء الجلسة (401) أو تعطيل الحساب يرجّع لشاشة الدخول.

## i18n و RTL

- `ResourceBundle.getBundle("i18n.text", locale)` مع ملفات UTF-8 (العربية مكتوبة مباشرة). `Gui.t(key)` بترجع المفتاح نفسه لو مش موجود بدل ما تقع.
- زر اللغة في الشريط العلوي بيبدّل `locale` بين `en` و`ar` ويعيد بناء الـ `view()`، والـ `BorderPane` الجذر بياخد `RIGHT_TO_LEFT` للعربية.
- كل النصوص الظاهرة في الواجهات من الملفين، و`I18nTest` بيفشل لو أي مفتاح ناقص في أي لغة أو مستخدم في الكود وغير موجود.
- رسائل أخطاء السيرفر نفسها إنجليزية (زي `Event not found`) وبتظهر كما هي؛ عناوين الأزرار والحالات والنتائج معرّبة.

## التشغيل (PowerShell)

السيرفر لازم يكون شغال الأول، وفي نفس مجلد المشروع:

```powershell
$env:QR_TLS_PASSWORD = "changeit"   # نفس tls.keystore.password
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" javafx:run "-Dgui=AdminApp"
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" javafx:run "-Dgui=ClientApp"
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" javafx:run "-Dgui=VolunteerApp"
```

- الـ truststore الافتراضي في `pom.xml` هو `certs/server-keystore.p12` وكلمة سره من `QR_TLS_PASSWORD`.
- عنوان السيرفر من `qr.host` و`qr.port` (الافتراضي `localhost:9000`).
- المشروع مش فيه كاميرا ولا رفع صور للفعالية من غير AdminApp.

## حالة التحقق (مهم)

- **متحقق آليًا**:
  - `mvn clean verify` ناجح (156 اختبار) وبيشمل تجميع كل كلاسات الواجهات و`I18nTest`.
  - البروتوكول اللي بتستخدمه الواجهات (نفس أسماء الأوامر والحقول) متغطي باختبارات الخدمات و`ServerIntegrationTest` عبر TLS.
- **يحتاج تحقق يدوي على شاشة حقيقية** (ما اتنفذش كاختبار آلي):
  - تشغيل النوافذ فعليًا وفتح كل تاب/حوار والتأكد من الشكل والتمرير.
  - واجهة Available events (ClientApp): كروت بصورة الفعالية (أو placeholder)، الوصف المختصر، تاريخ/مكان/سعر/مقاعد، شارة الحالة، النقر على الكرت أو View Details لفتح تفاصيل الحدث المختار، صفحة التفاصيل (صورة كبير مظللة بالـ rounded clip، وصف كامل، حقول دفع للفعاليات المدفوعة فقط)، أزرار Back/Refresh، دلالة النموذج disabled عندما التسجيل غير مفتوح.
  - تبديل اللغة EN/AR والتأكد من اتجاه RTL ومن النصوص العربية في كل شاشة.
  - دورة الأدمن كاملة من الواجهة: إنشاء فعالية (بصورة)، نشر، تعديل، إغلاق تسجيل، إلغاء، مراجعة تسجيل، عرض إثبات الدفع وQR، حفظ CSV.
  - تسجيل مشارك من الواجهة (بمرافقين وإثبات دفع) ثم الاستعلام برقم التسجيل والبريد وعرض التذكرة.
  - دخول متطوع، اختيار فعالية، Check-in بالـ QR ومحتوى خاطئ وتذكرة مستخدمة وفعالية أخرى، والـ Check-in اليدوي.
  - سلوك مؤشر التحميل وتعطيل المحتوى أثناء الطلبات، وانتهاء الجلسة، وتعطيل حساب المتطوع.
  - فحص `FileChooser` (صور وCSV) على Windows.

## قيود معروفة

- مفيش كاميرا/QR scanner ولا Sidebar design؛ التصميم تابات وكروت بنفس ألوان الواجهة الأصلية.
- بعد حفظ فعالية من الـ dialog يتم إعادة تحميل تاب الفعاليات فقط (وبيفضل نفس التاب).
- `ADMIN_RESEND_TICKET` مع `mail.enabled=false` بيرجع `sent=false` والواجهة بتقول `resendFailed` (وده السلوك الصحيح لأن مفيش بريد متبعت).
- أيقونات/صور مش موجودة في `certs` أو `data` مش هتتشغل غير بإعداد حقيقي.
