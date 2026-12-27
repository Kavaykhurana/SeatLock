# Local contention report

Apple M5, 10 CPU cores, 16 GiB RAM. Docker Desktop ARM64 Linux had 10 vCPUs and 8,321,515,520 bytes of RAM shared with other workloads. One Temurin 21 app container, PostgreSQL 16, Redis 7, Kafka 4.1.1 and k6 1.4.2 on the same Docker network. No Render load test.

Each run registered unique users in setup, then each virtual user submitted one request for the same available seat. Only the winner attempted simulated payment. IP rate limits disabled for setup and race, 32 in-flight write slots retained. Latencies include fast rejections. RPS includes setup and payment, so it measures neither peak throughput nor sales per second.

| VUs | Confirmed | Conflict 409 | Busy 429 | Unexpected errors | Overall HTTP/s | Hold p50 / p95 / p99 ms |
|---:|---:|---:|---:|---:|---:|---:|
|100|1|31|68|0|55.59|46.56 / 258.35 / 260.82|
|500|1|240|259|0|64.11|63.19 / 105.90 / 110.89|
|1000|1|471|528|0|63.90|71.44 / 143.50 / 175.87|

Post-run SQL found exactly one active booking for each of seats 1, 2 and 3. Zero duplicate active rows, zero oversold seats observed, zero PostgreSQL deadlocks. Kafka projections reported three holds, three payment confirmations and three confirmations. These are three single-seat bursts. High 429 rates mean many callers never reached the lock. The 742 conflicts measure rejected competing writes, not lock duration.

A separate SQL probe inserted 20 staggered near-expiry holds. All expired, with cleanup lag of 20.171 ms minimum, 435.736 ms mean and 949.896 ms maximum. These were shortened deadlines to test the one-second sweep. The normal hold lasts five minutes. Payment uses database time even before cleanup.

## Reproduce on an isolated local stack

    SEATLOCK_RATELIMIT=0 docker compose up --build -d --wait
    for n in 100 500 1000; do
      docker run --rm -i --network seatlock_default -e BASE_URL=http://app:8080 -e USERS=$n grafana/k6:1.4.2 run -q - < load/booking.js
    done
    docker compose exec postgres psql -U seatlock -c "select seat_id,count(*) from bookings where status in ('CONFIRMED','HELD') group by seat_id having count(*)>1"
    docker compose exec postgres psql -U seatlock -c "select deadlocks from pg_stat_database where datname='seatlock'"
    docker compose up -d app

Use a fresh volume for comparable results. Load tests create accounts and confirmed tickets. Never disable rate limiting on a public instance.
