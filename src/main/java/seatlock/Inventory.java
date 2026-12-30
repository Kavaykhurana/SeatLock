package seatlock;

import java.time.Duration;
import java.util.List;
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

    // The first booking owns the client key. Additional seats refer to its immutable id.
    private static final String MEMBER = "seatlock:group:v1:";

    private static void validateKey(String key) {
        if (key == null || key.isBlank() || key.length() > 128 || key.indexOf(0) >= 0 || key.startsWith(MEMBER))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid booking key");
    }

    public long hold(long user, long event, long seat, String key) {
        validateKey(key);
        // Redis accelerates retries only. Validate even a cache hit against immutable DB fields.
        String cacheKey = "seatlock:hold:" + user + ":" + key;
        try {
            String cached = redis.opsForValue().get(cacheKey);
            if (cached != null && exists("""
                select 1 from bookings where id=? and user_id=? and event_id=? and seat_id=? and request_key=? and group_id is null
                """, Long.parseLong(cached), user, event, seat, key)) return Long.parseLong(cached);
        } catch (DataAccessException | NumberFormatException ignored) {
            // A miss or outage follows the normal PostgreSQL path.
        }
        long id = tx.execute(ignored -> reserve(user, event, List.of(seat), key).getFirst());
        try {
            redis.opsForValue().set(cacheKey, Long.toString(id), Duration.ofMinutes(5));
        } catch (DataAccessException ignored) {
            // A later retry will repopulate this entry.
        }
        return id;
    }

    private static List<Long> group(List<Long> ids) {
        if (ids == null || ids.size() < 2 || ids.size() > 50 || ids.stream().anyMatch(id -> id == null || id <= 0)
            || ids.stream().distinct().count() != ids.size())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose 2 to 50 distinct IDs");
        return ids.stream().sorted().toList();
    }

    @Transactional
    public List<Long> holdGroup(long user, long event, List<Long> seats, String key) {
        validateKey(key);
        return reserve(user, event, group(seats), key);
    }

    private List<Long> reserve(long user, long event, List<Long> seats, String key) {
        // Serialize retries and hold quota checks across seats for this user.
        db.queryForObject("select id from users where id=? for no key update", Long.class, user);
        var previous = db.queryForList("""
            select b.id,b.seat_id,b.event_id from bookings root
            join bookings b on b.id=root.id or b.group_id=root.id
            where root.user_id=? and root.request_key=? order by b.id
            """, user, key);
        if (!previous.isEmpty()) {
            if (!previous.getFirst().get("event_id").equals(event)
                || !previous.stream().map(row -> row.get("seat_id")).toList().equals(seats))
                throw conflict("Booking key already used for another selection");
            return previous.stream().map(row -> (Long) row.get("id")).toList();
        }

        Long[] selected = seats.toArray(Long[]::new);
        if (db.queryForList("""
            select id from seats where event_id=? and id=any(?) order by id for update
            """, Long.class, event, selected).size() != seats.size())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Seat not found");
        if (demand(event) && !exists("""
            select 1 from waiting_room where event_id=? and user_id=? and admitted_until>clock_timestamp() for share
            """, event, user)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Join the waiting room first");
        // A fresh READ COMMITTED statement sees the previous holder after a lock wait.
        expire("""
            select distinct coalesce(group_id,id) id from bookings
            where seat_id=any(?) and status='HELD' and expires_at<=statement_timestamp()
            """, (Object) selected);
        if (exists("select 1 from bookings where seat_id=any(?) and status in ('HELD','CONFIRMED')", (Object) selected))
            throw conflict("Seat already taken");
        if (exists("""
            select 1 from bookings where user_id=? and event_id=? and status='HELD'
            and expires_at>statement_timestamp() offset ?
            """, user, event, 50 - seats.size())) throw conflict("At most 50 active holds per event");

        var ids = db.queryForList("""
            with root as (select nextval('bookings_id_seq') id), inserted as (
                insert into bookings(id,user_id,event_id,seat_id,request_key,group_id,status,expires_at)
                select case when pos=1 then root.id else nextval('bookings_id_seq') end, ?, ?, seat_id,
                       case when pos=1 then ? else ? || root.id || ':' || (pos-1) end,
                       case when ? > 1 then root.id end, 'HELD', statement_timestamp()+interval '5 minutes'
                from root cross join unnest(?::bigint[]) with ordinality as selection(seat_id,pos)
                returning id
            ) select id from inserted order by id
            """, Long.class, user, event, key, MEMBER, seats.size(), selected);
        emit("HELD", ids.getFirst(), event);
        return ids;
    }

    @Transactional
    public void pay(long user, long booking) {
        change(user, List.of(booking), true);
    }

    @Transactional
    public void cancel(long user, long booking) {
        change(user, List.of(booking), false);
    }

    @Transactional
    public List<Long> payGroup(long user, List<Long> ids) {
        return change(user, group(ids), true);
    }

    @Transactional
    public List<Long> cancelGroup(long user, List<Long> ids) {
        return change(user, group(ids), false);
    }

    private List<Long> change(long user, List<Long> ids, boolean payment) {
        long first = ids.getFirst();
        // Lock only one stored order, always head first, even for a malformed selection.
        var rows = db.queryForList("""
            select id,group_id,status,event_id,checked_in from bookings
            where user_id=? and (id=? or group_id=?) order by id for update
            """, user, first, first);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Booking not found");
        var head = rows.getFirst();
        if ((head.get("group_id") == null) != (ids.size() == 1)
            || !rows.stream().map(row -> row.get("id")).toList().equals(ids))
            throw conflict("Submit all bookings from one order");
        long event = (long) head.get("event_id");
        String status = (String) head.get("status");
        if (rows.stream().anyMatch(row -> !status.equals(row.get("status")) || !row.get("event_id").equals(event)))
            throw conflict("Inconsistent order");
        String next;
        if (payment) {
            if ("CONFIRMED".equals(status)) return ids;
            if (!"HELD".equals(status)) throw conflict("Reservation no longer payable");
            demand(event);
            next = "CONFIRMED";
        } else {
            if (rows.stream().anyMatch(row -> (boolean) row.get("checked_in"))) throw conflict("Ticket already used");
            if ("CANCELLED".equals(status) || "REFUNDED".equals(status)) return ids;
            next = switch (status) {
                case "HELD" -> "CANCELLED";
                case "CONFIRMED" -> "REFUNDED";
                default -> throw conflict("Reservation expired");
            };
        }
        if (db.update("""
            update bookings set status=?, updated_at=statement_timestamp()
            where id=any(?) and (status='CONFIRMED' or expires_at>statement_timestamp())
            """, next, ids.toArray(Long[]::new)) != ids.size()) throw conflict("Reservation expired");
        if (payment) emit("PAYMENT_CONFIRMED", first, event);
        emit(next, first, event);
        return ids;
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

    private void expire(String candidates, Object... args) {
        db.update("""
            with roots as (%s), locked as (
                select b.id from roots r join bookings b on b.id=r.id or b.group_id=r.id
                where b.status='HELD' order by b.id for update of b
            ), expired as (
                update bookings b set status='EXPIRED', updated_at=statement_timestamp()
                from locked where b.id=locked.id returning coalesce(b.group_id,b.id) as root,b.event_id
            )
            insert into outbox(kind,booking_id,event_id) select distinct 'EXPIRED',root,event_id from expired
            """.formatted(candidates), args);
    }

    @Scheduled(fixedDelay = 1000)
    public void cleanup() {
        expire("""
            select id from bookings where status='HELD' and expires_at<=statement_timestamp()
                and (group_id is null or id=group_id) order by expires_at,id limit 500 for update skip locked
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
