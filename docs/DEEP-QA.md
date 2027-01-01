# Full feature audit

Three specialists started the backend, browser and infrastructure audit. Two sessions exhausted their usage quota after writing tests. The primary agent completed and debugged their work and the infrastructure checks. No production accounts or real payments were used.

## Group checkout

The split admission release passed 16 Java tests and 13 browser tests against an isolated PostgreSQL database. The browser suite covers selection on a 375px viewport, recovery through sign-in and checkout reload, one payment, one QR, a full refund, and a second 50-person order with organizer check-in and duplicate rejection. HTTP and database assertions cover the 51-seat rejection, quota across requests, key reuse, overlapping 50-seat holds, one payment event on retry, group expiry, partial-order rejection and refund refusal after admission.

## Phone camera check-in

The [recorded demo](SeatLock-50-tickets.mp4) uses disposable local accounts and a simulated payment. A simulated camera stream carries the buyer’s saved QR code into the built-in scanner. The organizer admits 30 guests and later admits the remaining 20 on the same QR. A third scan returns HTTP 409. The browser test also verifies that the wallet preserves the original QR after 30 admissions and removes it after all 50 guests have checked in.

The browser tests exercise QR decoding at a 390px viewport, one admission request per confirmation, camera shutdown, cancellation during a permission prompt, denied permission, manual entry and invalid codes. Physical phone cameras and device-specific permission prompts remain untested.

## Original audit coverage

| Area | Evidence and outcome |
|---|---|
| Account creation, password rules, login, logout, session rotation | Browser forms and HTTP integration tests passed. HttpOnly cookies, refresh rotation/reuse rejection and immediate role enforcement checked. |
| Discovery | Featured arrows, search, category and city filters, no-results recovery, failed-request reload and mobile layout passed. |
| Venues and event management | Organizer created a venue and event, checked capacity, paused/resumed sales and read analytics. HTTP tests rejected foreign venues, other organizers and customer mutations. |
| Roles | Administrator promoted and restored an account. Invalid roles and self-demotion rejected. Existing sessions pick up server-side role changes. |
| Reservation and checkout | Selection survives sign-in, timer renders, holds release, payments confirm, refunds release inventory, retries retain the same booking. A forced 429 payment response recovered automatically. |
| Tickets | Wallet history and status, signed QR rendering, clipboard copy, owner-organizer check-in, duplicate check-in rejection and checked-in refund rejection passed. |
| Live availability | Two separate browser sessions observed a seat become HELD after another buyer reserved it and AVAILABLE after release. SSE emitted refresh messages. |
| Waiting room | Browser guest signs in, joins and is admitted. HTTP tests cover admission enforcement, the original four-hold quota (now 50 seats), event closure and a 16-user concurrent admission race with one configured slot. |
| Security and concurrency | Unauthorized history/payment/cancellation/check-in, altered QR tokens, booking retries, competing seat holds, cancellation/payment race, expiration/payment race, rollback and notification ownership passed. |
| Delivery and failures | Redis outage retained reservation idempotency and readiness. Kafka outage allowed payment, left three pending outbox rows and recovered all projections after restart. Triplicate messages left notification/projection counts unchanged. |
| Database rollback | Injected an outbox failure, received HTTP 500, and confirmed booking count stayed unchanged. Removed the trigger and retried successfully. |
| Operations | Readiness, Swagger UI, OpenAPI, SSE, Grafana health and a healthy Prometheus scrape passed. Malformed event reached seatlock.events.DLT after the fix. |

Original local suite: **13 Java tests and 10 browser tests passed**. Browser suite completed in 23.2 seconds on its final run. Tests use real PostgreSQL and the full local Kafka/Redis stack for failure checks. Java tests also exercise an unreachable Redis port and a mocked broker failure. The HTTP integration suite uses Testcontainers. Initial attempts interrupted by Colima shutdown or missing services are excluded from passed results. Retests on a pinned Docker Desktop engine completed.

## Bugs and corrections

- Configured the Kafka recovery destination explicitly. The installed library default selected seatlock.events-dlt while the app created and documented seatlock.events.DLT. The original DLT probe timed out. After correction, its malformed message was consumed from the intended topic.
- Added bounded retries to payment and cancellation when the server returns 429. Those operations are idempotent. The browser test injects a 429 before a successful payment and verifies recovery. Other writes are never automatically retried.
- Added an explicit accessible label to the organizer venue selector.
- Corrected a test payload missing required highDemand, made logout tests wait for completion, and adjusted seed-count checks to tolerate newly created events.
- CI now creates disposable privileged accounts and masks their generated passwords. Vite supports API_TARGET for an isolated audit stack.

The original 500- and 1,000-user stress attempts each held one seat but did not confirm payment, failing their thresholds. The old script did not log the payment status. The revised script retries 429 payments and logs other failures. All final runs passed. These failures were not overselling incidents.

## Final contention runs

Apple M5 host, 16 GiB RAM. Docker Desktop ARM64 VM had 10 CPUs and 8,321,515,520 bytes RAM, shared with other projects. One Java 21 app with startup-focused C1 compilation, PostgreSQL 16, Redis 7, Kafka 4.1.1 and k6 1.4.2. Isolated seatlock-audit project, IP rate limiting disabled only in that project, 32-write backpressure retained.

| Users racing one seat | Confirmed | 409 conflicts | 429 throttled holds | Unexpected errors | Hold p50 / p95 / p99 ms |
|---:|---:|---:|---:|---:|---:|
|100|1|31|68|0|20.39 / 251.17 / 253.25|
|500|1|167|332|0|96.44 / 152.46 / 170.78|
|1000|1|435|564|0|114.18 / 204.00 / 246.19|

Final PostgreSQL queries found zero duplicate active seat allocations and zero deadlocks. These are single-seat bursts with many fast rejections. They establish observed correctness in these tests, not a sustained bookings-per-second capacity.

## Reproduction

Run ./mvnw verify with Java 21 and Docker. If using Colima, set DOCKER_HOST to its socket and TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock. Pin an engine throughout a run.

Run the browser suite with one worker after the app is ready. For the privileged flows, set QA_ACCOUNTS to an absolute path to a JSON file containing admin and organizer objects, each with email and password. Bootstrap those same accounts via ADMIN_EMAIL, ADMIN_PASSWORD, ORGANIZER_EMAIL and ORGANIZER_PASSWORD before starting the app. See .github/workflows/verify.yml for the complete disposable setup. Use LOCAL_CHROME=1 for installed Chrome. API_TARGET can point Vite at an isolated backend.

The load/booking.js scenarios and scripts/failure-smoke.py are runnable checks. The failure script is specifically for a disposable project named seatlock-audit using localhost ports 38080, 39090 and 33000. It stops that project's Redis/Kafka and briefly installs a rollback trigger. Never target a shared or production database. It removes its trigger in a finally block.

## Deployment loading and limits

The deployed startup optimization reported a 68.72-second process startup versus 165.704 seconds in the previous observed wake. These are individual Render logs under varying shared CPU load. They are not controlled repeated benchmarks. A later three-run warm browser sample rendered the hero in 2.218–3.306 seconds, with events requested alongside session lookup. Local host load and network conditions differed from the earlier baseline, so no browser-speedup percentage is claimed.

Google OAuth remains unverified because provider credentials are absent. Venue edit/delete and full event edit/delete are not implemented API/UI features. Payments and notifications are simulated/in-app. Free Render still sleeps after idle periods. Its database expires January 26, 2027. Those limits remain.
