package seatlock;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
@Slf4j
public class TicketController {
    private final JdbcTemplate db;
    private final Venues venues;
    private final Inventory inventory;
    @Value("${app.secret}") private String secret;
    private static final String MANAGE = "hasAnyRole('ORGANIZER','ADMIN')";

    private static long uid(Authentication a) {
        return a == null ? -1L : Long.parseLong(a.getName());
    }
    private static boolean admin(Authentication a) {
        return a != null && a.getAuthorities().stream().anyMatch(r -> "ROLE_ADMIN".equals(r.getAuthority()));
    }
    private Map<String,Object> one(String sql, Object... args) {
        return db.queryForList(sql,args).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(NOT_FOUND,"Record not found"));
    }

    private static final String EVENTS = """
        SELECT e.id,e.title,e.description,e.category,e.starts_at "startsAt",e.venue_id "venueId",
          v.name venue,v.city,v.rows_count "rows",v.cols_count cols,e.owner_id "ownerId",
          e.high_demand "highDemand",e.active,(SELECT min(price) FROM seats WHERE event_id=e.id) "minPrice"
        FROM events e JOIN venues v ON v.id=e.venue_id
        WHERE ((e.active AND e.starts_at>now()) OR e.owner_id=? OR ?)
        """;

    @GetMapping("/events")
    public List<Map<String,Object>> events(Authentication a) {
        return db.queryForList(EVENTS+" ORDER BY e.starts_at,e.id",uid(a),admin(a));
    }
    @GetMapping("/events/{id}")
    public Map<String,Object> event(Authentication a,@PathVariable long id) {
        return one(EVENTS+" AND e.id=?",uid(a),admin(a),id);
    }
    @GetMapping("/events/{id}/seats")
    public List<Map<String,Object>> seats(Authentication a,@PathVariable long id) {
        event(a,id);
        return db.queryForList("""
            SELECT s.id,s.label,s.category,s.price,coalesce(b.status,'AVAILABLE') status
            FROM seats s LEFT JOIN bookings b ON b.seat_id=s.id
              AND (b.status='CONFIRMED' OR (b.status='HELD' AND b.expires_at>statement_timestamp()))
            WHERE s.event_id=? ORDER BY s.id
            """,id);
    }

    record Layout(@NotBlank @Size(max=120) String name,@NotBlank @Size(max=80) String city,
                  @Min(1) @Max(26) int rows,@Min(1) @Max(100) int cols) {}

    @PreAuthorize(MANAGE) @GetMapping("/venues")
    public List<Venue> listVenues(Authentication a) {
        return admin(a) ? venues.findAll() : venues.findByOwnerIdOrderById(uid(a));
    }
    @PreAuthorize(MANAGE) @PostMapping("/venues")
    public Venue createVenue(Authentication a,@Valid @RequestBody Layout v) {
        return venues.save(new Venue(v.name.strip(),v.city.strip(),v.rows,v.cols,uid(a)));
    }

    record Show(@NotBlank @Size(max=120) String title,@NotBlank @Size(max=4000) String description,
                @NotBlank @Size(max=50) String category,@NotNull @Future Instant startsAt,
                @Positive long venueId,boolean highDemand,@Positive @Max(1000000) int price,
                @Positive @Max(1000000) int premiumPrice) {}

    @Transactional @PreAuthorize(MANAGE) @PostMapping("/events")
    public Map<String,Object> create(Authentication a,@Valid @RequestBody Show s) {
        venues.findById(s.venueId).filter(v -> admin(a) || v.getOwnerId()==uid(a))
            .orElseThrow(() -> new ResponseStatusException(NOT_FOUND,"Venue not found"));
        long id = db.queryForObject("""
            INSERT INTO events(title,description,category,starts_at,venue_id,owner_id,high_demand)
            VALUES (?,?,?,?,?,?,?) RETURNING id
            """,Long.class,s.title.strip(),s.description.strip(),s.category.strip(),
            java.sql.Timestamp.from(s.startsAt),s.venueId,uid(a),s.highDemand);
        db.queryForList("SELECT populate_seats(?,?,?)",id,s.price,s.premiumPrice);
        return event(a,id);
    }
    record Visibility(@NotNull Boolean active) {}
    @Transactional @PreAuthorize(MANAGE) @PatchMapping("/events/{id}")
    public Map<String,Object> toggle(Authentication a,@PathVariable long id,@Valid @RequestBody Visibility v) {
        if (db.update("UPDATE events SET active=? WHERE id=? AND (owner_id=? OR ?)",v.active,id,uid(a),admin(a))!=1)
            throw new ResponseStatusException(NOT_FOUND,"Event not found");
        return event(a,id);
    }
    @PreAuthorize(MANAGE) @GetMapping("/analytics")
    public List<Map<String,Object>> analytics(Authentication a) {
        return db.queryForList("""
            SELECT e.id "eventId",e.title,count(*) FILTER(WHERE b.status='CONFIRMED') sold,
              coalesce(sum(s.price) FILTER(WHERE b.status='CONFIRMED'),0) revenue,
              count(*) FILTER(WHERE b.status='HELD') held,count(s.id) capacity
            FROM events e JOIN seats s ON s.event_id=e.id LEFT JOIN bookings b ON b.seat_id=s.id
              AND (b.status='CONFIRMED' OR (b.status='HELD' AND b.expires_at>statement_timestamp()))
            WHERE e.owner_id=? OR ? GROUP BY e.id ORDER BY e.id
            """,uid(a),admin(a));
    }
    @PreAuthorize("hasRole('ADMIN')") @GetMapping("/users")
    public List<Map<String,Object>> users() {
        return db.queryForList("SELECT id,name,email,role FROM users ORDER BY id");
    }
    record RoleChange(@NotNull @Pattern(regexp="CUSTOMER|ORGANIZER|ADMIN") String role) {}
    @PreAuthorize("hasRole('ADMIN')") @PatchMapping("/users/{id}")
    public Map<String,Object> role(Authentication a,@PathVariable long id,@Valid @RequestBody RoleChange r) {
        if (uid(a)==id) throw new ResponseStatusException(CONFLICT,"Cannot change your own role");
        var user = one("UPDATE users SET role=? WHERE id=? RETURNING id,name,email,role",r.role,id);
        log.info("Role changed actor={} user={} role={}",uid(a),id,r.role);
        return user;
    }

    private static final String BOOKINGS = """
        SELECT b.id,b.group_id "groupId",b.event_id "eventId",b.seat_id "seatId",e.title,s.label,s.price,
          CASE WHEN b.status='HELD' AND b.expires_at<=statement_timestamp() THEN 'EXPIRED'
               ELSE b.status END status,b.expires_at "expiresAt",b.checked_in "checkedIn"
        FROM bookings b JOIN events e ON e.id=b.event_id JOIN seats s ON s.id=b.seat_id
        WHERE b.user_id=?
        """;

    private String signed(long id) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(secret.getBytes(UTF_8),"HmacSHA256"));
            byte[] signature = hmac.doFinal(("seatlock:ticket:v1:"+id).getBytes(UTF_8));
            return id+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Map<String,Object> ticket(Map<String,Object> row) {
        Long id = (Long) row.get("id");
        boolean primary = row.get("groupId") == null || id.equals(row.get("groupId"));
        row.put("token",primary && "CONFIRMED".equals(row.get("status"))
                && !Boolean.TRUE.equals(row.get("checkedIn")) ? signed(id) : null);
        return row;
    }
    private Map<String,Object> booking(Authentication a,long id) {
        return ticket(one(BOOKINGS+" AND b.id=?",uid(a),id));
    }
    @GetMapping("/bookings")
    public List<Map<String,Object>> history(Authentication a) {
        return db.queryForList(BOOKINGS+" ORDER BY b.id DESC",uid(a)).stream().map(this::ticket).toList();
    }
    record RequestSeat(@Positive long eventId,@Positive long seatId,@NotBlank @Size(max=128) String key) {}
    @PostMapping("/bookings")
    public Map<String,Object> hold(Authentication a,@Valid @RequestBody RequestSeat r) {
        return booking(a,inventory.hold(uid(a),r.eventId,r.seatId,r.key));
    }
    record GroupHold(@Positive long eventId, List<Long> seatIds, @NotBlank @Size(max=128) String key) {}
    record GroupBookings(List<Long> ids) {}

    private List<Map<String,Object>> tickets(Authentication a, List<Long> ids) {
        return db.queryForList(BOOKINGS+" AND b.group_id=? ORDER BY b.id",uid(a),ids.getFirst())
                .stream().map(this::ticket).toList();
    }

    @PostMapping("/bookings/group")
    public List<Map<String,Object>> holdGroup(Authentication a,@Valid @RequestBody GroupHold r) {
        return tickets(a,inventory.holdGroup(uid(a),r.eventId,r.seatIds,r.key));
    }
    @PostMapping("/bookings/group/pay")
    public List<Map<String,Object>> payGroup(Authentication a,@RequestBody GroupBookings r) {
        return tickets(a,inventory.payGroup(uid(a),r.ids));
    }
    @PostMapping("/bookings/group/cancel")
    public List<Map<String,Object>> cancelGroup(Authentication a,@RequestBody GroupBookings r) {
        return tickets(a,inventory.cancelGroup(uid(a),r.ids));
    }
    @PostMapping("/bookings/{id}/pay")
    public Map<String,Object> pay(Authentication a,@PathVariable long id) {
        inventory.pay(uid(a),id);
        return booking(a,id);
    }
    @PostMapping("/bookings/{id}/cancel")
    public Map<String,Object> cancel(Authentication a,@PathVariable long id) {
        inventory.cancel(uid(a),id);
        return booking(a,id);
    }
    @PostMapping("/events/{id}/queue")
    public Map<String,Object> queue(Authentication a,@PathVariable long id) {
        return inventory.join(uid(a),id);
    }
    record Scan(@NotNull @Pattern(regexp="[1-9][0-9]{0,18}[.][a-zA-Z0-9_-]{43}") String token,
                @Min(1) @Max(50) @Digits(integer=2,fraction=0) java.math.BigDecimal count,
                @Min(1) @Max(50) @Digits(integer=2,fraction=0) java.math.BigDecimal expectedRemaining) {}
    @Transactional @PreAuthorize(MANAGE) @PostMapping("/checkin/preview")
    public Map<String,Object> preview(Authentication a,@Valid @RequestBody Scan r) {
        return admission(a,r,true);
    }
    @Transactional @PreAuthorize(MANAGE) @PostMapping("/checkin")
    public Map<String,Object> scan(Authentication a,@Valid @RequestBody Scan r) {
        return admission(a,r,false);
    }
    private Map<String,Object> admission(Authentication a,Scan r,boolean preview) {
        long id;
        try {
            id = Long.parseLong(r.token.substring(0,r.token.indexOf('.')));
        } catch (NumberFormatException ex) {
            throw new ResponseStatusException(BAD_REQUEST,"Invalid ticket");
        }
        if (!MessageDigest.isEqual(signed(id).getBytes(UTF_8),r.token.getBytes(UTF_8)))
            throw new ResponseStatusException(BAD_REQUEST,"Invalid ticket");
        // Use the same lock order as payment and refund.
        var seats = db.queryForList("""
            SELECT b.status,b.checked_in FROM bookings b JOIN events e ON e.id=b.event_id
            WHERE ((b.id=? AND b.group_id IS NULL) OR b.group_id=?) AND (e.owner_id=? OR ?)
            ORDER BY b.id FOR UPDATE OF b
            """,id,id,uid(a),admin(a));
        int total = seats.size();
        int remaining = (int) seats.stream().filter(s -> !(boolean)s.get("checked_in")).count();
        if (remaining == 0 || seats.stream().anyMatch(s -> !"CONFIRMED".equals(s.get("status"))))
            throw new ResponseStatusException(CONFLICT,"Ticket unavailable or already checked in");
        if (preview) return Map.of("total",total,"remaining",remaining);
        // Legacy token-only requests can only redeem an untouched order in full.
        if ((r.count == null) != (r.expectedRemaining == null))
            throw new ResponseStatusException(BAD_REQUEST,"Provide count and expectedRemaining together");
        int count = r.count == null ? total : r.count.intValueExact();
        if (remaining != (r.expectedRemaining == null ? total : r.expectedRemaining.intValueExact()))
            throw new ResponseStatusException(CONFLICT,"Check-in count changed. Scan the pass again.");
        if (count > remaining)
            throw new ResponseStatusException(CONFLICT,"Only "+remaining+" guests remaining");
        // Use the QR-bearing primary row last so the wallet retains the original pass.
        int updated = db.update("""
            UPDATE bookings SET checked_in=true,updated_at=clock_timestamp()
            WHERE id IN (SELECT id FROM bookings
                WHERE ((id=? AND group_id IS NULL) OR group_id=?) AND NOT checked_in
                ORDER BY (id=?),id LIMIT ?)
            """,id,id,id,count);
        if (updated != count) throw new ResponseStatusException(CONFLICT,"Invalid booking");
        log.info("Check-in actor={} booking={} count={}",uid(a),id,count);
        return Map.of("id",id,"checkedIn",count==remaining,"count",count,"total",total,"remaining",remaining-count);
    }
}
