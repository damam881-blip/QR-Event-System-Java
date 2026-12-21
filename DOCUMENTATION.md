# QR Event System — Complete Technical Documentation

**Project:** QR Event System  
**Repository:** https://github.com/damam881-blip/QR-Event-System-Java  
**Documentation language:** English  
**Implementation:** Java 21, Maven, JavaFX, TLS/TCP, SQLite

## Project Team

This project was developed collaboratively by:

1. **Deyaa El-Din Mohamed Emam** (ضياء الدين محمد امام)
2. **Marwan Mohamed Abdelbaqy** (مروان محمد عبد الباقي)
3. **Habiba Ali Abdelrahman** (حبيبة علي عبد الرحمن)
4. **Kholoud Gamal Salem** (خلود جمال سالم)
5. **Yasmin El-Zanaty** (ياسمين الزناتي)

> The English spellings above are transliterations of the Arabic names supplied by the project team. Please adjust any spelling to match the students' official university records.

---

## 1. Introduction

QR Event System is a client-server application for managing multiple events and their attendee journeys. It provides an administrative desktop application for event organizers, a participant application for browsing and registering for events, and a volunteer application for validating tickets at event entrances.

The system centralizes event and registration data on a server. Desktop clients communicate with that server over an encrypted TCP connection using TLS and a versioned JSON protocol. The server owns the SQLite database and enforces business rules; clients do not connect to the database directly.

The main workflow is:

1. An administrator creates an event and configures its dates, venue, capacity, ticket price, registration window, payment instructions, and optional event cover image.
2. The administrator publishes the event.
3. Participants browse published events and register for a selected event. A registration can include companions and, for paid events, payment proof.
4. Registrations start in a pending state. The administrator reviews each registration and accepts or rejects it.
5. Accepted attendees receive unique ticket tokens represented as QR codes. Email delivery can be enabled through SMTP.
6. An assigned volunteer signs in and selects an event they are authorized to serve.
7. The volunteer validates the QR ticket (or searches for an attendee manually). The server marks a valid ticket as used so that it cannot be checked in twice.

The application is designed around event-scoped authorization, transactional capacity management, one-time ticket use, and database backup/migration safety.

## 2. Goals and Scope

### 2.1 Goals

- Manage more than one event in the same installation.
- Publish an event catalogue for participants.
- Collect participant details and companion details.
- Support paid and free events.
- Allow an administrator to review registrations and payment evidence.
- Generate unique QR tickets for approved attendees.
- Support volunteer assignment to specific events.
- Prevent ticket reuse and cross-event ticket validation.
- Preserve data while migrating the earlier single-event database.
- Provide English and Arabic desktop user interfaces.
- Keep database access and business-rule enforcement on the server.

### 2.2 User Roles

| Role | Responsibilities | Access boundary |
|---|---|---|
| Administrator | Configure events, review registrations, manage attendees and tickets, export reports, manage volunteers and assignments | Administrative commands require an administrator session |
| Participant | Browse published events, register, check registration status, retrieve own approved ticket QR | Public catalogue and registration operations; private lookups require registration reference and matching email |
| Volunteer | View assigned events, search eligible attendees, validate tickets and perform check-in | Only assigned events; only valid approved tickets; no administrative access |

### 2.3 Out of Scope / Explicit Limitations

- The current repository implements JavaFX desktop clients. It does not implement a web frontend or a mobile application.
- The volunteer client accepts QR content pasted or typed into the interface. The current GUI does not open a webcam or device camera to scan a QR code.
- The server uses TLS/TCP. UDP heartbeat and multicast discovery are not part of the current implementation.
- The current persistence layer is SQLite, not PostgreSQL.
- Email delivery is optional and disabled by default until SMTP settings are supplied.
- This document describes the source present on the repository's `main` branch; it does not claim that planned or unmerged functionality is implemented.

## 3. Technology Stack

| Technology | Purpose |
|---|---|
| Java 21 | Main programming language and runtime |
| Maven | Dependency management, compilation, tests, packaging, and JavaFX launch |
| JavaFX 21 | Admin, participant, and volunteer desktop user interfaces |
| Java Sockets / JSSE | TCP connections and TLS encryption |
| Gson | JSON serialization, parsing, and protocol payloads |
| SQLite | Server-side relational persistence |
| SQLite JDBC | Java database connectivity |
| ZXing | QR-code generation |
| Angus Mail | SMTP email delivery |
| TwelveMonkeys WebP ImageIO | WebP image decoding support |
| JUnit 5 | Automated unit and integration tests |

Dependency versions are managed in `pom.xml`. The project compiler release is Java 21.

## 4. High-Level Architecture

The system follows a client-server architecture with clear separation between presentation, transport, application services, and persistence.

```text
+----------------------+     +------------------------+
| Admin JavaFX Client  |     | Participant JavaFX     |
| AdminApp             |     | ClientApp              |
+----------+-----------+     +------------+-----------+
           |                              |
           |         TLS over TCP         |
           +---------------+--------------+
                           |
                 +---------v----------+
                 |      TlsServer     |
                 | accept + workers   |
                 +---------+----------+
                           |
                 +---------v----------+
                 |       Router       |
                 | command dispatch   |
                 +---------+----------+
                           |
       +-------------------+--------------------+
       |                   |                    |
+------v------+    +-------v--------+   +-------v---------+
| EventService|    |Registration    |   | AdminService    |
|             |    |Service         |   |                 |
+------+------+    +-------+--------+   +-------+---------+
       |                   |                    |
       +-------------------+--------------------+
                           |
                  +--------v---------+
                  | VolunteerService |
                  +--------+---------+
                           |
                  +--------v---------+
                  | Repositories /   |
                  | Transactions     |
                  +--------+---------+
                           |
                  +--------v---------+
                  | SQLite Database |
                  +------------------+

+-----------------------+
| Volunteer JavaFX      |
| VolunteerApp          |
+-----------+-----------+
            |
            +------------- TLS/TCP to the same server
```

### 4.1 Presentation Layer

The three JavaFX entry points are:

- `com.qrevent.gui.AdminApp`
- `com.qrevent.gui.ClientApp`
- `com.qrevent.gui.VolunteerApp`

They share common UI and client-network functionality through `Gui`. The user interface is responsible for collecting user input, displaying server responses, and invoking protocol commands. It is not the authority for permissions, ticket validity, or event capacity; those checks are repeated by the server.

### 4.2 Transport Layer

`TlsServer` creates an SSL server socket, accepts TCP connections, performs the TLS handshake, reads protocol frames, and delegates valid requests to `Router`. A bounded worker pool handles clients so that one connection does not monopolize the accept loop.

### 4.3 Routing Layer

`Router` maps a parsed `Command` to the appropriate service method. It performs role/session checks for protected operations and converts expected service failures into protocol error responses. Unexpected runtime errors are logged using a safe summary and returned as a generic internal-server error.

### 4.4 Service Layer

- `EventService`: event creation, editing, publishing, closing, cancellation, catalogue, availability, statistics, and event images.
- `RegistrationService`: public registration, validation coordination, capacity and duplicate enforcement, status lookup, and participant ticket retrieval.
- `AdminService`: administrator login, registration review, payment-proof retrieval, attendee and ticket administration, CSV export, volunteer management, and assignments.
- `VolunteerService`: volunteer authentication, assigned-event listing, attendee lookup, and ticket check-in.

### 4.5 Persistence Layer

`Database`, `Repositories`, and `Transactions` isolate SQLite connectivity, schema management, SQL operations, and transactional execution. Application services use repositories rather than embedding database access throughout the UI or router.

## 5. Repository Structure

The current repository is a single Maven Java application (not a Maven multi-module build).

```text
QR-Event-System-Java/
├── pom.xml
├── README.md
├── HANDOFF.md
├── HANDOFF-GUI.md
├── config/
│   └── server.properties.example
└── src/
    ├── main/
    │   ├── java/com/qrevent/
    │   │   ├── App.java
    │   │   ├── Auth.java
    │   │   ├── Config.java
    │   │   ├── RateLimiter.java
    │   │   ├── ServiceException.java
    │   │   ├── admin/
    │   │   │   └── AdminService.java
    │   │   ├── db/
    │   │   │   ├── Database.java
    │   │   │   ├── Repositories.java
    │   │   │   └── Transactions.java
    │   │   ├── event/
    │   │   │   └── EventService.java
    │   │   ├── gui/
    │   │   │   ├── Gui.java
    │   │   │   ├── AdminApp.java
    │   │   │   ├── ClientApp.java
    │   │   │   ├── VolunteerApp.java
    │   │   │   ├── EventPresentation.java
    │   │   │   ├── EventImageCache.java
    │   │   │   └── LruCache.java
    │   │   ├── protocol/
    │   │   │   ├── Codec.java
    │   │   │   ├── Command.java
    │   │   │   ├── Message.java
    │   │   │   ├── Payload.java
    │   │   │   ├── ProtocolException.java
    │   │   │   └── ResponseCode.java
    │   │   ├── registration/
    │   │   │   ├── ImageStore.java
    │   │   │   ├── RegistrationService.java
    │   │   │   └── RegistrationValidator.java
    │   │   ├── server/
    │   │   │   ├── Router.java
    │   │   │   └── TlsServer.java
    │   │   ├── tickets/
    │   │   │   ├── EmailSender.java
    │   │   │   └── QrTickets.java
    │   │   └── volunteer/
    │   │       └── VolunteerService.java
    │   └── resources/
    │       ├── schema.sql
    │       └── i18n/
    │           ├── app.css
    │           ├── text.properties
    │           └── text_ar.properties
    └── test/
        ├── java/com/qrevent/...
        └── resources/tls/...
```

## 6. Application Startup and Runtime

### 6.1 Server Entry Point

`com.qrevent.App` is the executable entry point. It parses command-line arguments, loads configuration, configures logging, performs requested database maintenance operations, constructs the services and router, starts the TLS server, and installs a shutdown hook.

Supported command-line options:

| Option | Description |
|---|---|
| `--help` | Print usage |
| `--config <path>` | Load an explicit properties file |
| `--db <path>` | Override the configured database path |
| `--init-db` | Create a new empty database; refuses to overwrite an existing database |
| `--migrate` | Migrate a legacy database after writing a verified backup |
| `--backup <path>` | Write a verified consistent database copy and exit |
| `--hash-password` | Read a password and print its PBKDF2 hash |

### 6.2 Configuration

Copy `config/server.properties.example` to `config/server.properties`. The real configuration file should remain local and must not be committed with passwords or private credentials.

Important settings include:

| Key | Purpose |
|---|---|
| `server.bind.host` | Network interface to bind; example uses `0.0.0.0` |
| `server.tcp.port` | TCP listener port; default example is `9000` |
| `server.workerThreads` | Fixed number of request workers |
| `server.queueCapacity` | Maximum queued accepted connections |
| `server.handshakeTimeoutSeconds` | TLS handshake timeout |
| `server.readTimeoutSeconds` | Socket read timeout |
| `database.path` | SQLite database file |
| `runtime.uploads.dir` | Directory for uploaded images/payment proofs |
| `runtime.logs.dir` | Runtime logs directory |
| `runtime.backups.dir` | Database backup directory |
| `tls.keystore.path` | PKCS#12 keystore path |
| `tls.keystore.password` | Keystore password |
| `tls.protocols` | Enabled TLS versions; example supports TLS 1.3 and TLS 1.2 |
| `admin.username` | Administrator login name |
| `admin.passwordHash` | PBKDF2 password hash |
| `security.session.ttlSeconds` | Session lifetime |
| `security.rateLimit.*` | Registration attempt limits |
| `security.lookup.*` | Participant status/ticket lookup limits |
| `security.adminLogin.*` | Admin and volunteer login throttling |
| `mail.*` | Optional SMTP delivery settings |
| `image.maxConcurrent` | Maximum concurrent image processing operations |

Do not expose the server port publicly without an appropriate network and firewall policy. Use a strong, unique keystore password and protect the keystore and configuration file.

## 7. Build and Run

### 7.1 Prerequisites

- JDK 21.
- Maven 3.9 or later (the repository's README documents Maven 3.10.3 on the development machine).
- Network access to Maven Central during the first build so dependencies can be downloaded.
- A terminal such as PowerShell on Windows or a shell on Linux/macOS.

JavaFX dependencies are resolved by Maven; a separate JavaFX SDK installation is not required for the documented Maven workflow.

### 7.2 Build and Run Tests

From the repository root:

```powershell
mvn clean verify
```

If Maven is not on the Windows PATH, use the installed Maven executable:

```powershell
& "C:\Tools\apache-maven-3.10.3\bin\mvn.cmd" clean verify
```

The build uses Maven Compiler, Surefire, JavaFX Maven, and Shade plugins. The packaged server JAR is documented as:

```text
target/qr-event-system-2.0.0.jar
```

### 7.3 Create Local TLS Material

The example README uses a local development certificate:

```powershell
New-Item -ItemType Directory -Force certs | Out-Null
keytool -genkeypair -alias qrevent-server -keyalg RSA -keysize 2048 -validity 365 `
  -storetype PKCS12 -keystore certs\server-keystore.p12 `
  -storepass changeit -keypass changeit `
  -dname "CN=localhost, O=QR Event System (Dev)" `
  -ext "SAN=dns:localhost,ip:127.0.0.1"
```

The password above is for local demonstration only. Replace it before using the system beyond a disposable local environment. Set the same password in `tls.keystore.password` and in the client trust configuration/environment used to launch JavaFX clients.

### 7.4 Initialize the Database

For a fresh installation:

```powershell
java -jar target\qr-event-system-2.0.0.jar --init-db --config config\server.properties
```

The database schema is version 2 and starts empty. No demonstration event is automatically inserted.

### 7.5 Configure Administrator Credentials

Generate a PBKDF2 hash interactively:

```powershell
"Use-A-Strong-Password" | java -jar target\qr-event-system-2.0.0.jar --hash-password
```

Place the generated hash in `admin.passwordHash` and set `admin.username` in the local configuration file. Avoid putting a real password in shell history; use the interactive prompt where possible. Admin login is disabled when the username or password hash is empty.

### 7.6 Start the Server

```powershell
java -jar target\qr-event-system-2.0.0.jar --config config\server.properties
```

The server reports the bind address, port, and database path. The configured example uses port 9000 and TLS.

### 7.7 Launch the Desktop Applications

Start the server first. Then, in another terminal from the project directory:

```powershell
$env:QR_TLS_PASSWORD = "your-keystore-password"

mvn javafx:run "-Dgui=AdminApp"
mvn javafx:run "-Dgui=ClientApp"
mvn javafx:run "-Dgui=VolunteerApp"
```

Run one command per terminal session. The client host and port can be set with Java system properties `qr.host` and `qr.port`; defaults are `localhost` and `9000`.

## 8. Functional Modules

### 8.1 Event Management

The administrator can create and edit events with:
- Name and description.
- Start and end date/time.
- Location.
- Capacity.
- Ticket price and currency.
- Registration opening time and deadline.
- Whether payment is required.
- Payment instructions and supported payment-account details.
- Optional cover image (JPEG, PNG, or WebP).

Events have the following lifecycle:

```text
DRAFT  --->  PUBLISHED  --->  CLOSED
  |              |             |
  +--------------+-------------+----> CANCELLED
```

- `DRAFT`: editable event not visible in the public catalogue.
- `PUBLISHED`: event appears to participants and may accept registrations when its date/time and capacity rules allow.
- `CLOSED`: registration is closed; a valid closed event may be published again.
- `CANCELLED`: terminal state. A cancelled event cannot be restored through the normal lifecycle.

Events are not hard-deleted. This preserves the relationship between events, registrations, attendees, and reports.

Publishing validates essential event fields, including dates, location, capacity, deadline, and payment instructions for paid events.

### 8.2 Participant Registration

Participants can browse published event cards, view event details, and register for a selected event. Registration fields include the main participant's name, phone, email, companions (within the configured maximum), and payment proof when required.

A successful registration is initially `pending`. A participant can later query their registration using the registration ID and the same email address supplied at registration.

### 8.3 Administrator Review

Administrators can filter/search registrations for an event, inspect payment proof, and accept or reject a registration with an optional note.

- Accepting a registration makes the attendees eligible for tickets.
- Rejecting a registration releases its reserved capacity.
- Administrative operations are event-scoped and verify that the target record belongs to the selected event.

### 8.4 QR Ticket Generation

Each attendee has an independent random ticket token. QR content follows this format:

```text
QREVENT:TICKET:<attendee-token>
```

ZXing generates QR PNG images from that content. The ticket image can include event name, date, attendee name, and status. Ticket generation and ticket validity are distinct from email delivery: a ticket can be generated and retrieved even when SMTP is disabled.

Participant self-service ticket retrieval is limited to approved attendees belonging to the registration identified by both registration ID and registrant email.

### 8.5 Volunteer Check-In

A volunteer signs in with the token issued by an administrator. The client loads only events assigned to that volunteer. After selecting an event, the volunteer can submit:
- Full QR content (`QREVENT:TICKET:<token>`).
- A raw ticket token.
- A manual attendee lookup followed by check-in.

The server checks the volunteer's active status, event assignment, event state, ticket identity, ticket/event relationship, registration acceptance, and whether the ticket has already been used. A successful check-in is recorded with timestamp and volunteer ID.

### 8.6 Reports

Administrators can request an event-scoped CSV report. The CSV output uses CRLF line endings and neutralizes formula-leading spreadsheet cells to reduce CSV formula-injection risk. The GUI supports previewing and saving the report.

### 8.7 Localization

The shared JavaFX GUI supports English and Arabic. Text is loaded from:
- `src/main/resources/i18n/text.properties`
- `src/main/resources/i18n/text_ar.properties`

Switching to Arabic also switches the JavaFX node orientation to right-to-left. The test suite checks localization key parity.

## 9. Network Programming Design

Networking is a core part of this project.

### 9.1 Why TCP?

TCP provides a reliable, ordered byte stream between the client and server. It does not preserve application message boundaries. Therefore, the application adds an explicit framing protocol so the receiver knows exactly how many bytes belong to a request or response.

### 9.2 TLS

The server uses `SSLServerSocket` and clients use `SSLSocket`. TLS protects data in transit and allows clients to authenticate the server certificate through their trust configuration. The server enables only configured TLS protocol versions (the example lists TLS 1.3 and TLS 1.2). There is no application-level plaintext fallback.

The server does not require client certificates (`setNeedClientAuth(false)`); application roles are authenticated using administrator credentials or volunteer tokens after the TLS connection is established.

### 9.3 Message Framing

Each message is encoded as:

```text
+-------------------------+-------------------------------+
| 4-byte length (big-end) | UTF-8 JSON payload            |
+-------------------------+-------------------------------+
```

The length is a signed Java integer represented in network byte order (big-endian). The receiver reads exactly four header bytes, validates that the payload length is positive and no greater than 16 MiB, then reads exactly that many bytes.

This prevents ambiguity caused by TCP packet boundaries. One TCP read is not assumed to equal one entire application message.

### 9.4 Request Envelope

```json
{
  "version": 1,
  "requestId": "unique-request-id",
  "command": "GET_PUBLISHED_EVENTS",
  "sessionToken": null,
  "payload": {}
}
```

Fields:
- `version`: protocol version; currently 1.
- `requestId`: non-empty identifier (maximum 128 characters) echoed in the response.
- `command`: command name defined by the `Command` enum.
- `sessionToken`: optional application session token for protected operations.
- `payload`: command-specific JSON object.

### 9.5 Response Envelope

Success:

```json
{
  "version": 1,
  "requestId": "unique-request-id",
  "success": true,
  "code": "OK",
  "message": "OK",
  "payload": {}
}
```

Error:

```json
{
  "version": 1,
  "requestId": "unique-request-id",
  "success": false,
  "code": "VALIDATION_ERROR",
  "message": "A safe explanation",
  "payload": {}
}
```

### 9.6 Connection and Threading Model

The server accepts TLS connections on its listener thread and delegates each accepted socket to a bounded worker executor. This allows multiple clients to be served concurrently while placing an upper bound on worker and queue resources.

The current server handles multiple request frames on one established socket until the client closes, times out, or the server shuts down. The documented JavaFX client exchanges requests through TLS sockets and performs network work away from the JavaFX application thread. A busy indicator is displayed while an operation is in progress.

No UDP heartbeat or multicast announcement mechanism is used in the current source.

## 10. Protocol Command Reference

All commands are defined by the protocol command enum and dispatched by `Router`.

### 10.1 Public Commands

| Command | Main payload fields | Purpose |
|---|---|---|
| `PING` | none | Connectivity check |
| `GET_PUBLISHED_EVENTS` | none | Retrieve public published event catalogue |
| `GET_EVENT_DETAILS` | `eventId` | Retrieve details for a non-draft event |
| `GET_EVENT_IMAGE` | `eventId` | Retrieve event image |
| `REGISTER` | `eventId`, participant details, `companions`, optional/required `paymentProof` | Create a pending registration |
| `GET_REGISTRATION_STATUS` | `registrationId`, `email` | Retrieve matching registration status |
| `GET_MY_TICKET_QR` | `registrationId`, `attendeeId`, `email` | Retrieve QR for own approved attendee |
| `GET_PUBLIC_CONFIG` | none | Deprecated legacy single-event compatibility response |

### 10.2 Administrator Commands

| Command | Main payload fields | Purpose |
|---|---|---|
| `ADMIN_LOGIN` | `username`, `password` | Authenticate administrator |
| `LOGOUT` | none | Invalidate supplied session |
| `CREATE_EVENT` | event fields | Create a draft event |
| `UPDATE_EVENT` | `eventId` plus event fields | Update an event |
| `PUBLISH_EVENT` | `eventId` | Publish a valid event |
| `CLOSE_EVENT_REGISTRATION` | `eventId` | Close registration |
| `CANCEL_EVENT` | `eventId` | Cancel an event |
| `GET_ADMIN_EVENTS` | optional status/query | Admin event list and dashboard metrics |
| `GET_EVENT_STATISTICS` | `eventId` | Event capacity and attendance statistics |
| `ADMIN_LIST_REGISTRATIONS` | `eventId`, optional status/query | List registrations for one event |
| `ADMIN_GET_PAYMENT_PROOF` | `eventId`, `registrationId` | Retrieve payment proof |
| `ADMIN_DECIDE` | `eventId`, `registrationId`, action, optional note | Accept or reject registration |
| `ADMIN_LIST_ATTENDEES` | `eventId`, optional query | List event attendees |
| `ADMIN_GET_TICKET_QR` | `eventId`, `attendeeId` | Admin ticket viewer |
| `ADMIN_RESEND_TICKET` | `eventId`, `attendeeId` | Resend ticket when email is enabled |
| `ADMIN_REPORT_CSV` | `eventId` | Generate event CSV report |
| `ADMIN_LIST_VOLUNTEERS` | none | List volunteers and assignments |
| `ADMIN_ADD_VOLUNTEER` | `name`, optional `eventId` | Create volunteer and issue token |
| `ADMIN_TOGGLE_VOLUNTEER` | `volunteerId`, `active` | Enable/disable volunteer |
| `ADMIN_ASSIGN_VOLUNTEER` | `volunteerId`, `eventId` | Assign volunteer to event |
| `ADMIN_UNASSIGN_VOLUNTEER` | `volunteerId`, `eventId` | Remove assignment |

All administrator commands other than login require an administrator session.

### 10.3 Volunteer Commands

| Command | Main payload fields | Purpose |
|---|---|---|
| `VOLUNTEER_LOGIN` | `token` | Authenticate volunteer |
| `VOLUNTEER_PING` | none | Confirm volunteer is still active |
| `VOLUNTEER_EVENTS` | none | List only assigned events |
| `VOLUNTEER_CHECK_TICKET` | `eventId`, `qrContent` | Validate ticket and check attendee in |
| `VOLUNTEER_CHECK_ATTENDEE` | `eventId`, `attendeeId` | Manual check-in |
| `VOLUNTEER_LOOKUP` | `eventId`, `query` | Search eligible attendees |

Error codes include `OK`, `PROTOCOL_ERROR`, `VALIDATION_ERROR`, `UNAUTHORIZED`, `SESSION_EXPIRED`, `FORBIDDEN`, `NOT_FOUND`, `CONFLICT`, `CAPACITY_FULL`, `RATE_LIMITED`, `PAYLOAD_TOO_LARGE`, `UNSUPPORTED_MEDIA_TYPE`, `SERVER_BUSY`, `UNKNOWN_COMMAND`, and `INTERNAL_ERROR`.

## 11. Database Design

### 11.1 Database Engine

SQLite is embedded in the server process. Only the server opens the production database; clients send commands and receive data through the protocol.

The current schema version is 2, tracked using `PRAGMA user_version`.

### 11.2 Main Tables

| Table | Purpose |
|---|---|
| `events` | Event metadata, lifecycle state, capacity, dates, price, payment settings, image path |
| `registrations` | Main registration record for a participant and one event |
| `attendees` | Main participant and companions, each with a ticket token and check-in state |
| `volunteers` | Volunteer identity token and active state |
| `volunteer_events` | Many-to-many assignment between volunteers and events |
| `settings` | Application and migration compatibility settings |

### 11.3 Relationships

- One event has many registrations.
- One registration belongs to exactly one event.
- One registration can have multiple attendee rows: the leader plus companions.
- Each attendee has an individual unique ticket token.
- One volunteer can be assigned to multiple events.
- One event can have multiple assigned volunteers.
- The `volunteer_events` table represents the many-to-many relationship.

### 11.4 Capacity Accounting

Pending and accepted registrations reserve seats. The number of seats consumed by a registration includes the main participant and all companions. Rejected registrations no longer consume capacity.

The server performs the final capacity and duplicate checks inside a SQLite `BEGIN IMMEDIATE` transaction. This serializes competing writers at the database level and prevents two simultaneous registrations from both claiming the same final seat.

The SQLite connection configuration includes a busy timeout. When the database remains locked beyond the supported wait, the server maps the condition to a controlled `SERVER_BUSY` response rather than silently accepting an invalid operation.

### 11.5 Indexes

The schema creates indexes for event status, registration event/status/email, attendee token/registration/used/event, volunteer token, and volunteer-event lookup. These indexes support common catalogue, review, ticket, and check-in queries.

## 12. Database Migration, Backup, and Recovery

The project supports migration from the legacy single-event schema (version 0) to the multi-event schema (version 2).

The migration process:
1. Creates a consistent backup using SQLite `VACUUM INTO`.
2. Verifies the backup before changing the source database.
3. Runs migration statements in one immediate transaction.
4. Creates the events and volunteer assignment structures and adds event ownership to existing registration/attendee data.
5. Creates one published legacy event using the old event settings.
6. Preserves existing record IDs, attendee tokens, statuses, and notes.
7. Sets `PRAGMA user_version = 2`.
8. Verifies the schema, row counts, and database integrity.
9. Restores the pre-migration backup if migration fails.

Running migration against a database already at version 2 is an idempotent no-op.

Manual backup:

```powershell
java -jar target\qr-event-system-2.0.0.jar --backup data\backups\manual.db --config config\server.properties
```

Rollback requires stopping the server and restoring a verified backup over the database file. SQLite WAL/SHM sidecar files should be removed only after the server is stopped and the correct backup is selected.

## 13. Security Design

### 13.1 Encryption in Transit

TLS protects request and response data while travelling over the network. The server uses a PKCS#12 keystore and enables configured TLS versions. Production deployments should use a certificate and trust configuration appropriate to the deployment environment rather than the self-signed local development certificate.

### 13.2 Password Storage

Administrator passwords are not stored as plaintext. `Auth.PasswordHasher` uses PBKDF2-HMAC-SHA256 with a random salt and 210,000 iterations, producing a 256-bit derived key. Verification uses a constant-time byte comparison.

### 13.3 Sessions and Roles

After successful authentication, the server creates a random 256-bit session token. Sessions have a configured expiration time and are stored in a bounded in-memory map. Each protected command verifies that the token exists, has not expired, and has the required role.

Sessions are in memory, so a server restart invalidates existing sessions.

### 13.4 Volunteer Tokens

Volunteer tokens are random credentials created by the administrator workflow. A volunteer must be active to sign in and remains subject to active-state checks during volunteer operations. Deactivating a volunteer prevents further authorized activity even if a session had previously been created.

### 13.5 Authorization and Event Scoping

- Admin commands require the ADMIN role.
- Volunteer commands require the VOLUNTEER role.
- Volunteers can access only events assigned to them.
- Event-specific admin operations verify that a registration or attendee belongs to the event ID supplied in the command.
- Participant private lookups require both registration ID and the matching registration email.
- Ticket retrieval checks that the attendee belongs to the registration and that the registration is accepted.

These checks are performed on the server. Hiding a button in the GUI is not treated as a security boundary.

### 13.6 Rate Limiting

Separate in-memory rate limiters are used for registration attempts, participant lookups, administrator login, and volunteer login. Limits are tracked per remote address according to configuration. Localhost registration exemption is configurable.

### 13.7 Input and Protocol Validation

The protocol parser enforces:
- Supported protocol version.
- A non-empty bounded request ID.
- Required command string.
- Object-shaped payload.
- Strict JSON syntax.
- Strict UTF-8 decoding.
- Positive bounded frame length (up to 16 MiB).

Business services validate user-supplied fields, image formats, event state, email values, capacity, and command-specific identifiers.

### 13.8 Safe Error Handling

Expected business failures produce stable error codes and safe messages. Unexpected runtime failures are logged without returning implementation details or stack traces to clients. This reduces accidental disclosure of internal paths, SQL details, or sensitive state.

### 13.9 Ticket Uniqueness and Replay Prevention

Each attendee receives a high-entropy random ticket token. Check-in uses a transaction and a conditional update that succeeds only when `used = 0`. A second scan cannot mark the same ticket as valid again. The server also verifies the ticket's event and registration state before marking it used.

### 13.10 Operational Security Notes

- Never commit `config/server.properties`, live keystores, SMTP passwords, or production database files.
- Replace all sample passwords and development certificates.
- Restrict write permissions on the database, upload, backup, and certificate directories.
- Back up the SQLite database regularly and test restoration.
- Keep Java and project dependencies patched.
- Use firewall rules to restrict access to the TLS listener.
- Consider external centralized secret management and monitoring for production deployments.

## 14. Concurrency and Reliability

Concurrency is handled at multiple levels:

- A bounded thread pool handles simultaneous socket connections.
- A separate worker thread prevents the JavaFX UI from blocking during network calls.
- SQLite immediate transactions serialize critical write workflows.
- Conditional updates enforce one-time ticket check-in.
- Unique database constraints protect ticket tokens and volunteer tokens.
- Image concurrency can be limited through configuration.
- Event-image caching reduces repeated network calls and decoding work on the participant client.

The server has explicit handshake and read timeouts and closes connections during shutdown. The shutdown hook stops accepting connections, shuts down workers, and closes active sockets.

## 15. Testing Strategy

The repository includes JUnit 5 tests covering configuration, authentication, database migration, event workflows, registrations, QR tickets, protocol parsing/framing, server integration, GUI localization/presentation, and volunteer check-in.

Representative test areas include:

| Area | What is exercised |
|---|---|
| Protocol | Strict JSON, UTF-8 and frame parsing, malformed messages and payloads |
| Authentication | Password hash/verification and session behavior |
| Configuration | Valid values, invalid values, defaults, and safety validation |
| Database | Schema initialization, migration, backup, integrity, and rollback behavior |
| Events | Event lifecycle, publication, availability, capacity, image access, and statistics |
| Registration | Field validation, duplicate prevention, companion rules, payment proof handling, and capacity |
| Admin | Authorization, registration decisions, reports, tickets, event scope, volunteer management |
| Volunteer | Assignment checks, ticket ownership, wrong-event tickets, duplicate scans, inactive volunteers |
| Server integration | Full multi-event workflow over a TLS socket |
| GUI | Localization key parity, event presentation, image cache behavior, and LRU cache |

Run the complete verification suite with:

```powershell
mvn clean verify
```

The integration tests use temporary directories and test TLS material so they do not need to modify the developer's live `data/event.db`.

The documentation does not state a fixed test count because the count can change as tests are added or removed. Use the current Maven test report as the authoritative result for a particular commit.

## 16. End-to-End Example Workflow

1. The administrator starts the server and signs in.
2. The administrator creates an event named “Technology Meetup” with dates, venue, capacity, price, registration window, and optional image.
3. The administrator publishes the event.
4. A participant launches the participant application and opens the published event catalogue.
5. The participant views event details and submits a registration with personal information and any required payment proof.
6. The server validates the request and stores the registration as pending, reserving seats for the main participant and companions.
7. The administrator opens the event's registration list and reviews the payment proof if one exists.
8. The administrator accepts the registration.
9. The system makes attendee tickets available and can send ticket emails if SMTP is enabled.
10. The participant opens “My Registrations”, enters the registration ID and email, and retrieves ticket QR codes for approved attendees.
11. The administrator assigns a volunteer to the event and shares the volunteer token securely.
12. The volunteer signs in, selects the assigned event, and enters/scans the QR payload using an external scanner or pasted text.
13. The server validates the ticket and atomically records the check-in.
14. A subsequent attempt to use the same ticket is rejected as already used.
15. The administrator can inspect attendee state and export the event CSV report.

## 17. Troubleshooting

| Symptom | Likely cause | Suggested checks |
|---|---|---|
| Server cannot start because the keystore is missing | TLS keystore path is wrong or file is absent | Check `tls.keystore.path` and generate/import the local PKCS#12 keystore |
| Keystore password error | Password does not match the PKCS#12 file | Confirm local configuration and client trust configuration use the correct password |
| Client cannot connect | Server is stopped, wrong host/port, firewall, or certificate trust problem | Confirm server startup output, `qr.host`, `qr.port`, and truststore settings |
| Admin login is disabled | Username or password hash is empty | Configure both `admin.username` and `admin.passwordHash` |
| Registration is rejected | Event not open, full, invalid participant data, duplicate active registration, or payment proof missing | Check event availability, capacity, duplicate email, validation message, and payment settings |
| Volunteer cannot see an event | Volunteer inactive or not assigned to that event | Check volunteer active state and assignment in the admin application |
| Ticket reports already used | The ticket has a successful previous check-in | Review attendee check-in state; do not reset without an authorized operational procedure |
| Ticket belongs to another event | QR token is valid but is not associated with the selected event | Select the correct event and verify ticket/attendee details |
| Database is busy | Concurrent writes or an external process holds a lock | Ensure no second server instance or database browser is writing to the same file; retry after contention clears |
| Email is not sent | SMTP is disabled or credentials/host/port are incomplete | Review `mail.enabled` and `mail.*` configuration; tickets remain available in-app |

## 18. Future Improvements

The following are potential enhancements, not claims about current functionality:

- Add direct camera-based QR scanning to the volunteer client.
- Add a secure deployment guide for production certificate issuance and rotation.
- Add structured audit-event export and operational monitoring.
- Add configurable administrator accounts and finer-grained administrative permissions.
- Add automated backup retention and scheduled restore verification.
- Add deployment automation and a CI pipeline with test and artifact publication.
- Add pagination for very large event, attendee, and registration datasets.
- Add a formal API compatibility policy and generated protocol reference.
- Evaluate a server database other than SQLite only if deployment scale and operational requirements justify the added complexity.

## 19. Glossary

| Term | Meaning |
|---|---|
| TCP | Reliable, ordered byte-stream transport protocol |
| TLS | Cryptographic protocol that protects the client-server connection |
| Frame | Application message boundary encoded as a length prefix plus payload |
| JSON | Text-based structured data format used by the protocol |
| Session token | Random credential representing an authenticated user session |
| Registration | Participant's request to attend a particular event |
| Attendee | A ticket-bearing person (main registrant or companion) |
| Companion | Additional attendee included in a registration |
| QR ticket | Machine-readable code containing an attendee-specific ticket token |
| Check-in | The operation that validates a ticket and marks it as used |
| Idempotent migration | A migration that can safely be run again after it has completed |
| WAL | SQLite write-ahead logging mode |

## 20. Source of Truth and Maintenance

This document is intended to accompany the implementation. When code changes, update the relevant documentation sections and command tables in the same change. The implementation and tests are authoritative if a discrepancy is found.

For a review of the current repository version, see:
- [Repository](https://github.com/damam881-blip/QR-Event-System-Java)
- [README](https://github.com/damam881-blip/QR-Event-System-Java/blob/main/README.md)
- [Maven build](https://github.com/damam881-blip/QR-Event-System-Java/blob/main/pom.xml)
- [Database schema](https://github.com/damam881-blip/QR-Event-System-Java/blob/main/src/main/resources/schema.sql)
