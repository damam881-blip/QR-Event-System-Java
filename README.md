# QR Event System (Java)

A TLS/TCP server with three JavaFX front ends for running multi-event
registration and QR check-in, built with Java 21, Maven, JavaFX 21, SQLite, and
Gson. It keeps the Phase 1–5 foundations (strict JSON/UTF-8 protocol, payment
proofs, admin review, QR tickets by email, volunteer check-in) and extends them
into a **Multi-Event Management System**.

## Features

| Area | What it does |
| --- | --- |
| Protocol | Framed JSON over TLS (`4-byte length + UTF-8 JSON`), strict validation, safe error messages |
| Events | Create/edit events, publish, close registration, cancel; public catalogue of published events with details and image |
| Capacity | Server-side seat reservation inside `BEGIN IMMEDIATE` transactions: pending + accepted attendees (including companions) reserve seats, rejected release them, no overbooking under concurrency |
| Duplicates | One active (non-rejected) registration per email per event; the same email may register for different events |
| Registrations | Event-scoped list/search/counts, payment proof, approve/reject with note, CSV report |
| Participants | Public registration, plus self-service status and own ticket QR with registration id + email (no IDOR) |
| Tickets | QR PNG tickets (`QREVENT:TICKET:<token>`), optional email delivery and resend, admin ticket viewer |
| Volunteers | Token sign-in, per-event assignments, check-in by scanned QR content / raw ticket token or manual lookup, single-use enforcement |
| GUI | Admin, Participant, and Volunteer JavaFX applications with English/Arabic (RTL) UI, async network calls and a busy indicator |
| Data safety | Versioned transactional schema migration from the legacy single-event database with a verified backup and automatic restore on failure |

## Requirements

- JDK 21
- Maven 3.9+
- JavaFX 21 (resolved by Maven; no separate SDK install needed)

## Build and test

```powershell
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" clean verify
```

(or `mvn clean verify` when Maven is on `PATH`). This runs all unit and TLS
integration tests and builds the executable jar at
`target/qr-event-system-2.0.0.jar`. The tests use temporary directories and
never touch `data/event.db`.

## Database, migration, backup and rollback

Schema versions are tracked in `PRAGMA user_version`:

- `0` — legacy single-event database (`registrations`, `attendees`, `volunteers`, `settings`).
- `2` — multi-event database (adds `events` and `volunteer_events`, plus `event_id` on `registrations` and `attendees`).

`--init-db` creates a fresh empty version-2 database (no fake events).
A legacy version-0 database is migrated automatically on server start or
explicitly with `--migrate`:

1. A consistent, integrity-checked backup is written with `VACUUM INTO` to
   `runtime.backups.dir` as `pre-v2-<timestamp>.db` before anything changes.
2. One `BEGIN IMMEDIATE` transaction creates the `events` table, inserts one
   `PUBLISHED` legacy event built from the `event.*` settings (name and payment
   fields prefer the legacy `settings` table when present, capacity/price come
   from `event.maxSeats`/`event.ticketPrice`), adds `event_id` columns, links
   every existing registration and attendee to the legacy event, creates
   `volunteer_events`, assigns every existing volunteer to the legacy event,
   creates indexes, records `legacy_event_id` in `settings`, and sets
   `user_version = 2`.
3. Existing ids, attendee tokens, statuses and notes are preserved.
4. After commit the version, row counts, and `PRAGMA integrity_check` are
   verified. On any failure the database file is restored from the backup.
5. Running `--migrate` again on a migrated database is a safe no-op.

Manual backup and rollback:

```powershell
# Consistent online backup to an exact file (target must not exist)
java -jar target\qr-event-system-2.0.0.jar --backup data\backups\manual.db --config config\server.properties

# Roll back: stop the server, then copy a pre-migration backup over the database
Copy-Item data\backups\pre-v2-<timestamp>.db data\event.db -Force
Remove-Item data\event.db-wal, data\event.db-shm -ErrorAction SilentlyContinue
```

## Quick start (PowerShell on Windows)

```powershell
# 1. Configuration
Copy-Item config\server.properties.example config\server.properties

# 2. Local TLS material (example password: changeit)
New-Item -ItemType Directory -Force certs | Out-Null
keytool -genkeypair -alias qrevent-server -keyalg RSA -keysize 2048 -validity 365 `
  -storetype PKCS12 -keystore certs\server-keystore.p12 `
  -storepass changeit -keypass changeit `
  -dname "CN=localhost, O=QR Event System (Dev)" `
  -ext "SAN=dns:localhost,ip:127.0.0.1"

# 3. Set tls.keystore.password=changeit in config\server.properties.
#    Fresh install: create an empty multi-event database.
java -jar target\qr-event-system-2.0.0.jar --init-db --config config\server.properties
#    Existing legacy database: back it up and migrate it explicitly.
java -jar target\qr-event-system-2.0.0.jar --backup data\backups\before-migration.db --config config\server.properties
java -jar target\qr-event-system-2.0.0.jar --migrate --config config\server.properties

# 4. Admin password hash -> admin.username / admin.passwordHash in config
"admin12345" | java -jar target\qr-event-system-2.0.0.jar --hash-password

# 5. Run (prints "QR Event System listening on 0.0.0.0:9000 (TLS)")
java -jar target\qr-event-system-2.0.0.jar --config config\server.properties
```

On Linux/macOS the same steps use `cp`, `mkdir -p`, `keytool` and forward
slashes. `keytool` ships with the JDK. Forward slashes work in `.properties`
paths on every OS; a literal backslash inside `.properties` must be doubled.
Maven on this machine is not on `PATH`; use
`& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" ...` instead of `mvn`.

### CLI options

```text
--config <path>   Load a properties file
--db <path>       Override database.path
--init-db         Create a new empty multi-event database (refuses an existing one)
--migrate         Upgrade a legacy database (verified backup first, idempotent)
--backup <path>   Write a verified consistent copy of the database and exit
--hash-password   Read a password and print its PBKDF2 hash
--help            Usage
```

## JavaFX applications

Three applications live in `com.qrevent.gui` and speak the same TLS protocol to
the running server:

| App | Main class (`-Dgui=`) | Purpose |
| --- | --- | --- |
| Admin | `AdminApp` | Events dashboard + lifecycle, event create/edit with image, registrations review, attendees & QR tickets, CSV reports, volunteers & assignments |
| Participant | `ClientApp` | Browse published events as image cards (real cover image via `GET_EVENT_IMAGE`, name, short description, date/time, location, price, available seats, availability badge), view details with image/full description/payment info, register for the selected event with companions and optional payment proof, look up own registration and ticket QRs |
| Volunteer | `VolunteerApp` | Token sign-in, choose an assigned event, check in by QR content/ticket code or manual lookup |

Start the server first, then in another PowerShell window from the project
folder:

```powershell
$env:QR_TLS_PASSWORD = "changeit"   # must equal tls.keystore.password
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" javafx:run "-Dgui=AdminApp"
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" javafx:run "-Dgui=ClientApp"
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" javafx:run "-Dgui=VolunteerApp"
```

The GUI reads the server address from the `qr.host` and `qr.port` system
properties (defaults `localhost` and `9000`); the default truststore is
`certs/server-keystore.p12` as configured in `pom.xml`.

GUI behaviour highlights:

- **Languages**: the top-bar button switches English/Arabic; the whole scene
  switches to right-to-left orientation for Arabic. All labels come from
  `src/main/resources/i18n/text.properties` and `text_ar.properties` (key parity
  is enforced by `I18nTest`).
- **Async calls**: every request runs off the JavaFX thread with a busy
  indicator in the top bar; the window content is disabled while a request is
  in flight. An expired/invalid session returns to the sign-in view.
- **Admin events**: dashboard cards (total/draft/published/closed/cancelled,
  registrations, approved attendees), status filter + search, table with
  seat/attendance figures, Create/Details/Edit/Publish/Close registration/Cancel
  actions (enabled by lifecycle state), double-click for details.
- **Admin registrations**: event picker, status filter (pending/accepted/
  rejected), search, approve/reject with confirmation + optional note, payment
  proof viewer, per-registration attendee ticket list.
- **Admin attendees & QR**: event picker, search, ticket QR popup, resend
  ticket.
- **Admin reports**: event statistics, `ADMIN_REPORT_CSV` preview, save as
  UTF-8 CSV with BOM.
- **Admin volunteers**: add volunteer (optionally assigned to an event), one-time
  token popup with copy button, enable/disable, assign/unassign events, assigned
  event names in the table.
- **Participant**: available events shown as image cards (real cover images
  from `GET_EVENT_IMAGE`, placeholder when an event has no image; name,
  short description, date/time, location, price, available seats, availability
  badge; column count adapts to window width; click a card or View Details to
  open the details page for that exact event), details with hero image, full
  description, facts grid (start/end, location, price, seats, availability,
  registration deadline/opens), payment details for paid events only, register
  form for the selected event (fields disabled when registration is not
  open); "My registrations" tab looks up status by registration reference +
  email and shows ticket QRs only for approved attendees.
- **Volunteer**: token login, assignment-aware event selection, check-in screen
  showing the current event, outcome banner (VALID / ALREADY USED / INVALID
  TICKET / WRONG EVENT / UNAUTHORIZED VOLUNTEER / CANCELLED EVENT / not open /
  not accepted) and manual attendee lookup + check-in.

The GUI does not open a camera; the volunteer screen accepts pasted or typed
QR content (`QREVENT:TICKET:<token>`) or a raw ticket token.

## Protocol

Transport: TLS socket, one request per connection. Request:
`{"version":1,"requestId":"...","command":"...","sessionToken":"...","payload":{...}}`.
Response: `{"version":1,"requestId":"...","success":true|false,"code":"OK","payload":{...}}`
or `success:false` with `code` and safe `message` (`VALIDATION_ERROR`,
`UNAUTHORIZED`, `FORBIDDEN`, `NOT_FOUND`, `CONFLICT`, `CAPACITY_FULL`,
`RATE_LIMITED`, `PAYLOAD_TOO_LARGE`, `UNSUPPORTED_MEDIA_TYPE`, `SERVER_BUSY`,
`UNKNOWN_COMMAND`, `INTERNAL_ERROR`). Datetimes are local `yyyy-MM-ddTHH:mm`.

### Public

| Command | Payload | Response / notes |
| --- | --- | --- |
| `PING` | `{}` | `{pong:true}` |
| `GET_PUBLISHED_EVENTS` | `{}` | `{events:[{id,name,description,startDatetime,endDatetime,location,imageAvailable,ticketPrice,currency,maxCapacity,remainingSeats,registrationDeadline,registrationOpens,paymentRequired,paymentInstructions,vodafoneCash,instapay,status,availability,registrationOpen,maxCompanions}], maxCompanions}` |
| `GET_EVENT_DETAILS` | `{eventId}` | `{event:{...same public fields...}}`; `NOT_FOUND` for missing or draft events |
| `GET_EVENT_IMAGE` | `{eventId}` | `{eventId,mimeType:"image/jpeg",data:<base64>}` |
| `REGISTER` | `{eventId, name, phone, email, companions:[{name,email}], paymentProof?:{data,fileName?}}` | `{registrationId,status:"pending",eventId}`. `paymentProof` is required when the event requires payment, optional otherwise. |
| `GET_REGISTRATION_STATUS` | `{registrationId, email}` | Registration status, event summary, attendees with `ticketAvailable`; `NOT_FOUND` when id+email do not match, `VALIDATION_ERROR` for a malformed email |
| `GET_MY_TICKET_QR` | `{registrationId, attendeeId, email}` | QR PNG (base64) for an approved attendee of that registration; `NOT_FOUND` otherwise (no IDOR) |
| `GET_PUBLIC_CONFIG` | `{}` | Deprecated legacy single-event view kept for backward compatibility |

`availability` is one of `REGISTRATION_OPEN`, `UPCOMING`, `FULLY_BOOKED`,
`REGISTRATION_CLOSED`, `CANCELLED` (and `DRAFT` for draft events in admin and
volunteer views).

### Admin

All admin commands except `ADMIN_LOGIN` require an admin `sessionToken`
(`UNAUTHORIZED`/`SESSION_EXPIRED` otherwise, `FORBIDDEN` for another role).

| Command | Payload | Notes |
| --- | --- | --- |
| `ADMIN_LOGIN` | `{username,password}` | `{sessionToken,role:"ADMIN",username,expiresAt}` |
| `LOGOUT` | `{}` | Invalidates the session |
| `CREATE_EVENT` | event fields (below) | Creates a `DRAFT`; `{eventId,status,imageAvailable}` |
| `UPDATE_EVENT` | `{eventId,...event fields}` | `CONFLICT` for cancelled events or capacity below reserved seats |
| `PUBLISH_EVENT` | `{eventId}` | `DRAFT`/`CLOSED` → `PUBLISHED`; validates required fields and future end/deadline |
| `CLOSE_EVENT_REGISTRATION` | `{eventId}` | `PUBLISHED` → `CLOSED` |
| `CANCEL_EVENT` | `{eventId}` | Any non-cancelled → `CANCELLED` (terminal) |
| `GET_ADMIN_EVENTS` | `{status?, query?}` | `{events:[...admin event fields...], dashboard:{totalEvents,publishedEvents,draftEvents,closedEvents,cancelledEvents,totalRegistrations,totalApprovedAttendees}}`; dashboard ignores filter |
| `GET_EVENT_STATISTICS` | `{eventId}` | Counts, reserved/remaining seats, attendance percentage, availability |
| `ADMIN_LIST_REGISTRATIONS` | `{eventId,status?,query?}` | `status` is `pending` (default), `accepted`, or `rejected`; `{eventId,eventName,price,currency,rows:[...],counts:{pending,accepted,rejected}}` |
| `ADMIN_LIST_ATTENDEES` | `{eventId,query?}` | `{eventId,eventName,attendees:[{attendeeId,registrationId,name,email,leader,registrationStatus,used,usedAt,ticketAvailable}]}` |
| `ADMIN_GET_PAYMENT_PROOF` | `{eventId,registrationId}` | Base64 JPEG of the payment proof |
| `ADMIN_DECIDE` | `{eventId,registrationId,action:"accept"|"reject",note?}` | Acceptance issues tickets (email when enabled); rejection releases seats |
| `ADMIN_GET_TICKET_QR` | `{eventId,attendeeId}` | QR PNG with `ticketStatus` (`NOT APPROVED` / `VALID` / `USED`) |
| `ADMIN_RESEND_TICKET` | `{eventId,attendeeId}` | `{sent:boolean}`; `CONFLICT` if registration is not accepted |
| `ADMIN_REPORT_CSV` | `{eventId}` | `{eventId,eventName,filename,rowCount,csv}`; CSV uses CRLF and neutralizes formula-leading cells with `'` |
| `ADMIN_LIST_VOLUNTEERS` | `{}` | `{volunteers:[{id,name,token,active,lastSeen,createdAt,events:[{id,name,status}]}]}` |
| `ADMIN_ADD_VOLUNTEER` | `{name,eventId?}` | `{id,name,token,active,events}` |
| `ADMIN_TOGGLE_VOLUNTEER` | `{volunteerId,active}` | Enable/disable |
| `ADMIN_ASSIGN_VOLUNTEER` | `{volunteerId,eventId}` | Idempotent assignment |
| `ADMIN_UNASSIGN_VOLUNTEER` | `{volunteerId,eventId}` | `{assigned:false,removed:boolean}` |

Event fields for create/update: `name` (3–150 chars), `description`, `location`,
`startDatetime`, `endDatetime`, `registrationDeadline`, `registrationOpens`,
`ticketPrice` (≥ 0), `currency` (3-letter code, default `event.currency`),
`maxCapacity`, `paymentRequired` (defaults to `ticketPrice > 0`),
`paymentInstructions`, `vodafoneCash`, `instapay`, `imageBase64` (JPEG/PNG/WebP,
raw bytes ≤ 6 MiB), `removeImage` (boolean). Publishing requires start, end,
location, capacity ≥ 1, deadline (not after end, in the future), and payment
instructions when payment is required.

### Volunteer

| Command | Payload | Notes |
| --- | --- | --- |
| `VOLUNTEER_LOGIN` | `{token}` | `{sessionToken,role:"VOLUNTEER",name,expiresAt}` |
| `VOLUNTEER_PING` | `{}` | Also checks the account is still active |
| `VOLUNTEER_EVENTS` | `{}` | `{volunteerId,volunteer,events:[{id,name,description,startDatetime,endDatetime,location,status,availability,maxCapacity,reservedSeats,checkedInAttendees}]}` — only events assigned to the volunteer |
| `VOLUNTEER_CHECK_TICKET` | `{eventId, qrContent}` | `qrContent` may be `QREVENT:TICKET:<token>` or a raw ticket token |
| `VOLUNTEER_CHECK_ATTENDEE` | `{eventId, attendeeId}` | Manual check-in |
| `VOLUNTEER_LOOKUP` | `{eventId, query}` | Accepted attendees of that event matching name/email/phone |

Check-in runs in one `BEGIN IMMEDIATE` transaction and re-checks the volunteer
(active), assignment to the event, event status, ticket ownership, registration
status, and a conditional `UPDATE ... WHERE used = 0`, so a ticket can be used
only once even under concurrent requests. Outcomes: `VALID`, `ALREADY USED`
(`CONFLICT`, "Ticket already used"), `INVALID TICKET` (`NOT_FOUND`, "Ticket not
found"), `WRONG EVENT` (`CONFLICT`), `UNAUTHORIZED VOLUNTEER` (`FORBIDDEN`), and
`CANCELLED EVENT` (`CONFLICT`); draft events are refused as not open for
check-in and non-accepted registrations as not accepted.

## Business rules

- **Event lifecycle**: `DRAFT → PUBLISHED → CLOSED`; any non-cancelled status
  can move to `CANCELLED` (terminal); `CLOSED` can be published again while
  valid. Events are never hard-deleted.
- **Capacity**: pending and accepted attendees (leader + companions) reserve
  seats; rejected registrations release them. Registration is checked again
  inside the final `BEGIN IMMEDIATE` transaction so concurrent requests cannot
  overbook; a request that needs more seats than remain fails with
  `CAPACITY_FULL`.
- **Duplicates**: at most one active (pending or accepted) registration per
  email address per event; the same email may register for multiple events.
  Companion duplicates within one registration are rejected.
- **Companions**: at most `event.maxCompanions` (4) per registration.
- **Participant lookups**: `GET_REGISTRATION_STATUS` and `GET_MY_TICKET_QR`
  require both the registration id and the registrant's email; lookups are rate
  limited (`security.lookup.*`).
- **Concurrency**: server connections use `BEGIN IMMEDIATE` transactions and a
  15 s SQLite busy timeout; a busy database maps to `SERVER_BUSY`.

## Ticket email

```properties
mail.enabled=true
mail.host=smtp.example.com
mail.port=465
mail.username=user@example.com
mail.password=
mail.from=user@example.com
mail.ssl=true
```

When disabled (default), tickets are still generated on demand and on
acceptance, and `ADMIN_RESEND_TICKET` returns `{sent:false}`; the admin GUI
reports that nothing was sent.

## Configuration

See `config/server.properties.example` for all keys and defaults. Important
groups: `server.*`, `database.path`, `runtime.*`, `tls.*`, `event.*` (legacy
event values used by migration and `event.currency`/`event.maxCompanions`
defaults), `security.rateLimit.*` (registration), `security.lookup.*`
(participant lookups), `admin.*`, `security.session.ttlSeconds`,
`security.adminLogin.*`, `mail.*`, `image.maxConcurrent`. No real credentials
are stored in the example file.

## Project layout

```text
src/main/java/com/qrevent/
├── App.java                  entry point and CLI
├── Config.java               all settings
├── Auth.java                 PBKDF2 hashing + sessions
├── RateLimiter.java          per-address sliding window
├── ServiceException.java     safe business error
├── protocol/                 Command, ResponseCode, Message, Codec, Payload
├── db/                       Database (schema/migration/backup), Repositories, Transactions
├── server/                   Router, TlsServer
├── event/                    EventService (events, lifecycle, availability, statistics)
├── registration/             RegistrationValidator, RegistrationService, ImageStore
├── admin/                    AdminService
├── tickets/                  QrTickets, EmailSender
├── volunteer/                VolunteerService
└── gui/                      Gui (shared base), AdminApp, ClientApp, EventPresentation, EventImageCache, LruCache, VolunteerApp
src/main/resources/
├── schema.sql                fresh multi-event schema (read by Database.initialize)
└── i18n/                     text.properties, text_ar.properties, app.css
src/test/java/com/qrevent/    unit + TLS integration tests (see HANDOFF.md)
```

All SQL lives in `db/Repositories.java`, migration DDL in `db/Database.java`,
and command dispatch in `server/Router.java`.

## Not implemented / limitations

- Announcements / multicast notifications.
- In-app event settings stored back into `server.properties` (events are stored
  in the database; `event.*` only seeds the migrated legacy event and defaults).
- Legacy Python data import beyond the in-place SQLite schema migration.
- Camera/QR scanning in the GUI (paste/type QR content or manual lookup instead).
- Localized server error messages: the GUI shows server messages in English and
  localizes its own labels and known check-in outcomes.
- Automatic background backup scheduler (`--backup` and pre-migration backups
  are provided).
