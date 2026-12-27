package seatlock;

import java.security.Principal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
class Updates {
    private final JdbcTemplate db;
    private final Set<SseEmitter> clients = ConcurrentHashMap.newKeySet();
    private long latest = -1;
    private int ticks;

    Updates(JdbcTemplate db) { this.db = db; }

    @GetMapping("/api/notifications")
    List<Map<String,Object>> inbox(Principal principal) {
        return db.queryForList("""
            select id,message,created_at as "createdAt" from notifications
            where user_id=? order by id desc limit 50
            """, Long.parseLong(principal.getName()));
    }

    @GetMapping(value="/api/stream", produces="text/event-stream")
    SseEmitter connect() {
        var emitter = new SseEmitter(180000L);
        clients.add(emitter);
        emitter.onCompletion(() -> clients.remove(emitter));
        emitter.onTimeout(emitter::complete);
        emitter.onError(e -> clients.remove(emitter));
        return emitter;
    }

    // Only invalidate. Periodic refresh covers clock expiry and late transaction commits.
    @Scheduled(fixedDelay=1000)
    void broadcast() {
        if (clients.isEmpty()) return;
        long now = db.queryForObject("select coalesce(max(id),0) from outbox", Long.class);
        if (++ticks % 10 != 0 && now == latest) return;
        latest = now;
        for (var client : clients) {
            try { client.send(Map.of("refresh",true)); }
            catch (Exception disconnected) { clients.remove(client); }
        }
    }
}
