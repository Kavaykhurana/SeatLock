# Interview preparation

**What if two customers see the same available seat?** Both reads may be accurate. Only the transaction that takes the seat lock first and passes the subsequent checks can reserve it. The other reads the committed hold and receives a conflict. The partial index also rejects a conflicting insert from a second code path.

**Why lock the user too?** Two different seats have different locks. A single user could otherwise cross the hold limit or submit the same key twice concurrently. A user row serializes these checks across application instances.

**Can a stale countdown lead to payment?** The conditional PostgreSQL update checks database time after taking the booking lock. The cleanup schedule affects when the row changes state, never the payment deadline. Cancellation before payment voids a hold. Cancellation after payment refunds an eligible ticket.

**What happens after a crash between Kafka acknowledgement and the database update?** The publisher may send the same outbox item again. Reuse its ID so that duplicate delivery cannot increment a projection twice. Check the dead-letter topic if a notification never arrives.

**What does the load test establish?** One seat, many authenticated contenders, one payment attempt per successful hold. Explain the difference between a conflict, backpressure, a server failure and a duplicate. Quote measured latency with the machine, user count and environment. A hot-seat race cannot predict sustained throughput across a whole venue.

**What would you scale first?** Inspect pool waiters, PostgreSQL lock waits, 429 responses and CPU together. More application replicas can exhaust database connections. At high spectator counts, scope SSE invalidation to the affected event to limit repeated reads.
