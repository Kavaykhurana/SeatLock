# Accepted architecture decisions

## 1. Serialize competing writes in PostgreSQL

The unit of contention is a single seat. Under READ COMMITTED, lock its permanent row before querying active bookings in a fresh statement. This works even for a seat that has never had a booking. A partial unique index provides a second line of defense. Version retries under concentrated contention add work when almost every caller must lose anyway. The cost is time waiting for locks, so bound writes before the connection pool and keep remote calls outside inventory transactions.

## 2. Let Redis fail independently

Use Redis for retry lookup and shared request counters. Verify retry hits against PostgreSQL. On misses or faults, the database still knows request identities, current status and expiry. No inventory lock leases need rebuilding after a restart. A counter can restart when switching between Redis and SQL windows, so this limit is approximate. Never use it to enforce the four-hold business rule.

## 3. Commit intent before publishing

Booking changes and outbox rows commit together. Broker downtime can delay notifications, but cannot create a paid ticket without a durable record of the transition. Publishing and marking a row delivered are separate operations. Repeated delivery is possible. Deduplicate effects by outbox ID, preserve that ID on replay, and investigate dead letters before resubmission. Outbox retention must account for deduplication and foreign keys.

## 4. One browser origin

Bake the Vite build into the executable jar. The browser can use same-origin session cookies, EventSource and relative API URLs. This removes cross-site cookie configuration and coordinates releases. The trade-off is rebuilding the image for frontend changes. For a larger deployment, cache immutable assets at the edge while preserving the same origin.
