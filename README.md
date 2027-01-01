# SeatLock

**Live deployment on Render** · <https://seatlock-kavay.onrender.com>

A Java 21 ticketing platform that keeps the last seat sellable exactly once. Browse 15 fictional events, select up to 50 seats, pay once in a simulation and receive one signed QR code for the entire booking. Organizers manage venues, pause sales, scan passes with a phone camera and track revenue. Administrators also manage account roles. No money moves.

![Discovery](docs/screenshots/home.png)
![Selecting a seat](docs/screenshots/seats.png)

[Watch 50 guests arrive in two groups on one QR code](https://raw.githubusercontent.com/Kavaykhurana/SeatLock/main/docs/SeatLock-50-tickets.mp4)

## Book a group

Open a screening with at least 50 available seats. Enter **50** under **Number of seats** and click **Select seats**. SeatLock chooses adjacent blocks of Standard seats first, then Premium seats if needed. Check the highlighted seats and price breakdown. Select **Reserve 50 seats** and pay once before the five-minute hold expires. Open **My tickets** for the shared QR code.

## Scan a pass at the door

Open SeatLock over HTTPS on a phone and sign in as the event organizer. Under **Organizer → Ticket check-in**, tap **Scan QR code**, allow camera access and center the guest’s QR code. Single tickets check in automatically. For a group, enter the number present under **Guests arriving**, then tap **Admit guests**. Wait for confirmation before letting guests through.

For example, admit 30 of 50 now. The buyer can refresh **My tickets** to see 20 remaining alongside the same QR. Scan it again when the next guests arrive. After the final 20 enter, the QR disappears and saved copies are rejected. Anyone holding a copy can present it while admissions remain, so share it only with trusted group members.

Tap **Stop camera** to cancel. If camera access is unavailable, paste the signed code from **My tickets → Copy ticket code** and tap **Check in**. The browser decodes frames locally with [jsQR](frontend/public/jsqr-LICENSE.txt). The server receives the signed code and admission counts. Camera images stay on the device.

The demo uses a simulated phone camera and a saved copy of the buyer’s QR code. At **0:45** the organizer selects 30 guests. At **0:55** the same code is scanned for the remaining 20. At **1:10** SeatLock rejects the third scan.

## Run locally

With Docker Desktop or Docker Engine and Compose v2, run from the repository root

    docker compose up --build

Open [SeatLock](http://localhost:28080), [Swagger UI](http://localhost:28080/swagger-ui/index.html), [Prometheus](http://localhost:9090) or [Grafana](http://localhost:3000). Check [readiness](http://localhost:28080/readyz). Compose generates signing and database secrets in a named volume. Stop with `docker compose down`. Keep the volumes to preserve bookings and keys.

Register a customer with a 10–72 byte password. To manage seeded events, copy .env.example to .env before starting, set ORGANIZER_EMAIL to organizer@seatlock.test and choose a strong ORGANIZER_PASSWORD. Set ADMIN_EMAIL and ADMIN_PASSWORD together for a new admin. Bootstrap never overwrites a password. Google sign-in is optional. Supply GOOGLE_CLIENT_ID and GOOGLE_CLIENT_SECRET and register the callback /login/oauth2/code/google on your origin.

## Architecture

```mermaid
flowchart LR
  React -->|REST and SSE| Spring[Spring Boot 4]
  Spring -->|JPA and JDBC| PG[(PostgreSQL)]
  Spring -->|rate counters and retry hints| Redis
  PG --> Outbox --> Kafka --> Consumer
  Consumer -->|inbox and event counts| PG
  Grafana --> Prometheus --> Spring
```

```mermaid
erDiagram
  USERS ||--o{ LOGIN_SESSIONS : authenticates
  USERS ||--o{ VENUES : manages
  VENUES ||--o{ EVENTS : hosts
  EVENTS ||--|{ SEATS : allocates
  EVENTS ||--o{ WAITING_ROOM : admits
  USERS ||--o{ BOOKINGS : owns
  SEATS ||--o{ BOOKINGS : history
  BOOKINGS o|--o{ OUTBOX : emits
  OUTBOX ||--o| NOTIFICATIONS : projects
```

### Reservation and checkout

1. For high-demand events, POST /api/events/{id}/queue. An event-scoped advisory lock admits the first ten in sequence order. Admission lasts 120 seconds. Waiting users heartbeat within 60 seconds.
2. POST /api/bookings with eventId, seatId and a unique key. READ COMMITTED transactions lock the user for retry and quota checks, lock the permanent seat, validate admission and event availability, retire stale holds and insert one HELD row. A partial unique index covers HELD and CONFIRMED. Each customer may hold up to 50 seats per event at once. Redis hints are validated against PostgreSQL and repopulated on retry.
3. POST /api/bookings/{id}/pay locks the owned booking. Only a live hold can become CONFIRMED. Repeated payment returns the same ticket. A one-second cleanup loop skips locked rows and retries. Expired holds become EXPIRED.
4. POST /api/bookings/{id}/cancel releases a hold as CANCELLED or marks a paid ticket REFUNDED. POST /api/checkin checks the signature and organizer ownership, then atomically marks a confirmed ticket used once. Used tickets cannot be refunded.

For two to 50 seats, POST `/api/bookings/group` with `eventId`, distinct `seatIds` and a unique `key`. A conflict rolls back the entire hold. The response lists one booking per seat. Send the booking IDs as `{"ids":[1,2,3]}` to `/api/bookings/group/pay` or `/api/bookings/group/cancel`. Each operation runs in one transaction for the same customer and event. All rows share one `groupId` and expiry. Only the first booking carries the signed token. A full refund is available until the first guest checks in. Partial payments and partial refunds are rejected.

POST `/api/checkin/preview` with `{"token":"…"}` to read the total and remaining admissions. POST `/api/checkin` with `{"token":"…","count":30,"expectedRemaining":50}` to admit 30 guests. If another gate has changed the balance, scan again. The server rejects stale counts, overbooking and exhausted passes. Sending only a token admits an untouched order in full.

GET /api/events and /api/events/{id}/seats are public. GET /api/bookings and /api/notifications are personal. GET /api/analytics reads live inventory. GET /api/stream invalidates browser views on outbox changes with periodic reconciliation. The browser clock has no authority. See the [OpenAPI document](http://localhost:28080/v3/api-docs) for routes. Send the X-Requested-With header with value SeatLock on writes and retain cookies from /api/auth/register or /api/auth/login.

### Delivery and security

The outbox commits with the booking. Its numeric ID correlates Kafka messages with immutable event details. Publishing retries pending rows after failure. The seatlock.events consumer retries three times before seatlock.events.DLT. Investigate the fault, then replay the original message with the same ID. Notification insertion and analytics counting share a transaction and deduplicate by ID. Delivery is at least once and projections can lag. Without Kafka the same projection runs directly from the durable outbox.

Spring Security uses BCrypt, a 15-minute JWT and rotating hashed 14-day refresh credentials in HttpOnly SameSite cookies. Roles and sessions are checked server-side. Cross-origin API writes cannot supply the required custom header without a successful preflight. Production requires HTTPS, secure cookies and a persistent random JWT_SECRET. Redis counters fall back to SQL during outages. A 32-write semaphore returns 429 under pressure. Idempotent payment and cancellation calls retry short 429 responses up to three times. Account and check-in actions are logged. Keep management port 9091 internal.

## Verification and deployment

The [full feature audit](docs/DEEP-QA.md) records 16 backend and 13 browser checks, outage simulations, load results, fixes and remaining limitations. For full browser tests, set QA_ACCOUNTS to the absolute path of a JSON file containing admin and organizer objects, each with email and password matching the disposable local bootstrap accounts. GitHub Actions generates them automatically. Never run the privileged suite against production.


- Java 21 and Docker required for `./mvnw verify`. Tests start a disposable PostgreSQL container. Redis is intentionally offline in the integration suite. Broker failure is simulated with Mockito.
- With the stack running, use `cd frontend && npm ci && npm run build && npx playwright install chromium && npm run e2e -- --workers=1`. For installed Chrome set LOCAL_CHROME=1. For Vite development use npm run dev. Set API_TARGET to proxy requests to a different backend.
- [Benchmark results and k6 commands](docs/BENCHMARKS.md) · [Architecture decisions](docs/DECISIONS.md) · [Interview guide](docs/INTERVIEW.md)
- GitHub Actions verifies the Java build, Docker startup and Playwright flows. Render can deploy the root Dockerfile on passing checks. Use render.yaml and provide a dedicated PostgreSQL database via JDBC DATABASE_URL, DB_USER and DB_PASSWORD. Set SPRING_PROFILES_ACTIVE=prod, COOKIE_SECURE=true and JWT_SECRET of at least 32 random characters. The default dev profile uses local services. React is bundled in the jar. No separate frontend host is needed.

## Loading on the free Render plan

Public discovery loads in parallel with the session check. Booking and organizer bundles load on demand. JavaScript and JSON responses are compressed, fingerprinted assets cache for a year, and photos cache for one day. Personal API responses retain no-store headers.

Docker builds fetch Maven Central artifacts through the Google-hosted mirror to avoid shared build-server rate limits. Local Maven commands keep their existing repository settings.

The Docker image runs an extracted Spring Boot jar and defaults to C1 compilation through JDK_JAVA_OPTIONS=-XX:TieredStopAtLevel=1. This favors startup on shared CPU and may lower sustained throughput. Override that variable for a throughput-focused deployment and remeasure. Redis repository scanning is disabled, while Redis templates remain active. The database pool starts with one idle connection and retains its configured maximum.

Render still spins a free web service down after 15 idle minutes. The next visit must wait for Render and Java to wake. These changes reduce application overhead. They cannot remove the platform's idle spin-down. Readiness, migration validation, database constraints and authorization remain enabled.

## Scope and limitations

Seed bookings belong to a passwordless demo account and count toward organizer totals. Seed shows are illustrative and age out after their dates. Create more in the organizer studio. The free Render configuration uses PostgreSQL fallback without a broker or cache. Local Compose runs both. The single-node stack has no high availability. SSE broadcasts invalidations to all viewers. History and outbox retention are unbounded. Plan archival and pagination before sustained production use. The demo supports simulated payments and in-app notifications only.

Design adapted from [Bella on Refero](https://styles.refero.design/style/e327d332-270d-4779-a55c-cd82b8624d2a) with DM Sans. Event photography from Unsplash, with source photo IDs preserved in frontend/public.
