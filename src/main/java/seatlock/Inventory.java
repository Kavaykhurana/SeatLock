package seatlock;

import java.time.Duration;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Inventory {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final StringRedisTemplate redis;
    private final int capacity;

    Inventory(JdbcTemplate db, TransactionTemplate tx, StringRedisTemplate redis,
              @Value("${seatlock.queue-capacity:10}") int capacity) {
        this.db = db;
        this.tx = tx;
        this.redis = redis;
        this.capacity = capacity;
    }

    public long hold(long user, long event, long seat, String key) {
        if (key == null || key.isBlank() || key.length() > 128 || key.indexOf(0) >= 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid booking key");
        // Redis accelerates retries only. Validate even a cache hit against immutable DB fields.
        String cacheKey = "seatlock:hold:" + user + ":" + key;
        try {
            String cached = redis.opsForValue().get(cacheKey);
            if (cached != null && exists("""
                select 1 from bookings where id=? and user_id=? and event_id=? and seat_id=? and request_key=?
                """, Long.parseLong(cached), user, event, seat, key)) return Long.parseLong(cached);
        } catch (DataAccessException | NumberFormatException ignored) {
            // A miss or outage follows the normal PostgreSQL path.
        }
        long id = tx.execute(ignored -> reserve(user, event, seat, key));
        try {
            redis.opsForValue().set(cacheKey, Long.toString(id), Duration.ofMinutes(5));
        } catch (DataAccessException ignored) {
            // A later retry will repopulate this entry.
        }
        return id;
    }

    private long reserve(long user, long event, long seat, String key) {
        // Serialize retries and hold quota checks across seats for this user.
        db.queryForObject("select id from users where id=? for no key update", Long.class, user);
        var previous = db.queryForList("""
            select id,seat_id,event_id from bookings where user_id=? and request_key=?
            """, user, key);
        if (!previous.isEmpty()) {
            var row = previous.getFirst();
            if (!row.get("seat_id").equals(seat) || !row.get("event_id").equals(event))
                throw conflict("Booking key already used for another seat");
            return (long) row.get("id");
        }
        if (!exists("select 1 from seats where id=? and event_id=? for update", seat, event))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Seat not found");
        if (demand(event) && !exists("""
            select 1 from waiting_room where event_id=? and user_id=? and admitted_until>clock_timestamp() for share
            """, event, user)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Join the waiting room first");
        // A fresh READ COMMITTED statement sees the previous holder after a lock wait.
        expire("seat_id=?", seat);
        if (exists("select 1 from bookings where seat_id=? and status in ('HELD','CONFIRMED')", seat))
            throw conflict("Seat already taken");
        if (exists("""
            select 1 from bookings where user_id=? and event_id=? and status='HELD'
            and expires_at>clock_timestamp() offset 3
            """, user, event)) throw conflict("Four active holds per event allowed");
        long id = db.queryForObject("""
            insert into bookings(user_id,event_id,seat_id,request_key,status,expires_at)
            values (?,?,?,?,'HELD',clock_timestamp()+interval '5 minutes') returning id
            """, Long.class, user, event, seat, key);
        emit("HELD", id, event);
        return id;
    }

    @Transactional
    public void pay(long user, long booking) {
        var row = lock(user, booking);
        if ("CONFIRMED".equals(row.get("status"))) return;
        long event = (long) row.get("event_id");
        demand(event);
        if (db.update("""
            update bookings set status='CONFIRMED', updated_at=clock_timestamp()
            where id=? and status='HELD' and expires_at>clock_timestamp()
            """, booking) != 1) throw conflict("Reservation no longer payable");
        emit("PAYMENT_CONFIRMED", booking, event);
        emit("CONFIRMED", booking, event);
    }

    @Transactional
    public void cancel(long user, long booking) {
        var row = lock(user, booking);
        if ((boolean) row.get("checked_in")) throw conflict("Ticket already used");
        String status = (String) row.get("status");
        if ("CANCELLED".equals(status) || "REFUNDED".equals(status)) return;
        String next = switch (status) {
            case "HELD" -> "CANCELLED";
            case "CONFIRMED" -> "REFUNDED";
            default -> throw conflict("Reservation expired");
        };
        if (db.update("""
            update bookings set status=?, updated_at=clock_timestamp()
            where id=? and (status='CONFIRMED' or expires_at>clock_timestamp())
            """, next, booking) != 1) throw conflict("Reservation expired");
        emit(next, booking, (long) row.get("event_id"));
    }

    private Map<String,Object> lock(long user, long booking) {
        return db.queryForList("""
            select status,event_id,checked_in from bookings where id=? and user_id=? for update
            """, booking, user).stream().findFirst().orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Booking not found"));
    }

    private boolean demand(long event) {
        return db.queryForList("""
            select high_demand from events where id=? and active and starts_at>clock_timestamp() for share
            """, Boolean.class, event).stream().findFirst().orElseThrow(() -> conflict("Event unavailable"));
    }

    private boolean exists(String sql, Object... args) {
        return !db.queryForList(sql, args).isEmpty();
    }

    private void emit(String kind, Long booking, long event) {
        db.update("insert into outbox(kind,booking_id,event_id) values (?,?,?)", kind, booking, event);
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private void expire(String predicate, Object... args) {
        db.update("""
            with expired as (
                update bookings set status='EXPIRED', updated_at=clock_timestamp()
                where status='HELD' and expires_at<=statement_timestamp() and %s returning id,event_id
            )
            insert into outbox(kind,booking_id,event_id) select 'EXPIRED',id,event_id from expired
            """.formatted(predicate), args);
    }

    @Scheduled(fixedDelay = 1000)
    public void cleanup() {
        expire("""
            id in (select id from bookings where status='HELD' and expires_at<=statement_timestamp()
                   order by expires_at limit 500 for update skip locked)
            """);
        db.update("delete from rate_limits where expires_at<=statement_timestamp()");
        db.queryForList("select distinct event_id from waiting_room where " + STALE, Long.class)
            .forEach(event -> tx.executeWithoutResult(ignored -> advance(event, null)));
    }

    private static final String STALE = """
        (admitted_until<=statement_timestamp() or
         (admitted_until is null and last_seen<=statement_timestamp()-interval '60 seconds'))
        """;

    @Transactional
    public Map<String,Object> join(long user, long event) {
        if (!demand(event)) return Map.of("position", 0, "admitted", true);
        advance(event, user);
        return db.queryForMap("""
            select admitted_until is not null as admitted,
                   (select count(*) from waiting_room w where w.event_id=q.event_id
                    and w.admitted_until is null and w.id<=q.id) as position
            from waiting_room q where event_id=? and user_id=?
            """, event, user);
    }

    private void advance(long event, Long user) {
        // Lock one event's admission calculation only. Polling never renews an admitted slot.
        db.queryForList("select pg_advisory_xact_lock(?)", event);
        int removed = db.update("delete from waiting_room where event_id=? and " + STALE, event);
        if (user != null) db.update("""
            insert into waiting_room(event_id,user_id) values (?,?)
            on conflict(event_id,user_id) do update set last_seen=clock_timestamp()
            """, event, user);
        int admitted = db.update("""
            update waiting_room set admitted_until=clock_timestamp()+interval '120 seconds'
            where id in (select id from waiting_room where event_id=? and admitted_until is null
              order by id limit (select greatest(0,?-count(*)) from waiting_room
                                 where event_id=? and admitted_until is not null))
            """, event, capacity, event);
        if (removed + admitted > 0) emit("QUEUE", null, event);
    }
}
