package seatlock;

import java.util.List;
import java.util.concurrent.Semaphore;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Component
class WriteLimit implements WebMvcConfigurer, HandlerInterceptor {
    private static final DefaultRedisScript<Long> COUNT = new DefaultRedisScript<>("""
        local hits = redis.call('INCR', KEYS[1])
        if hits == 1 then redis.call('EXPIRE', KEYS[1], 60) end
        return hits
        """, Long.class);
    private final Semaphore slots = new Semaphore(32);
    private final StringRedisTemplate redis;
    private final JdbcTemplate db;
    private final int limit;

    WriteLimit(StringRedisTemplate redis, JdbcTemplate db, @Value("${seatlock.rate-limit:120}") int limit) {
        this.redis = redis;
        this.db = db;
        this.limit = limit;
    }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**");
    }

    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        switch (request.getMethod()) {
            case "GET", "HEAD", "OPTIONS" -> { return true; }
        }
        if (slots.tryAcquire()) {
            boolean accepted = false;
            try {
                var principal = request.getUserPrincipal();
                int allowed = principal == null ? Math.max(1, limit / 2) : limit;
                String bucket = principal == null ? "ip:" + request.getRemoteAddr() : "user:" + principal.getName();
                accepted = limit == 0 || count("seatlock:writes:" + bucket) <= allowed;
                if (accepted) {
                    request.setAttribute(WriteLimit.class.getName(), true);
                    return true;
                }
            } finally {
                if (!accepted) slots.release();
            }
        }
        response.setHeader("Retry-After", "1");
        throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many requests. Please retry shortly.");
    }

    @Override public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                          Object handler, Exception ex) {
        if (request.getAttribute(WriteLimit.class.getName()) != null) slots.release();
    }

    private long count(String bucket) {
        try {
            return redis.execute(COUNT, List.of(bucket));
        } catch (DataAccessException unavailable) {
            // Independent fallback window, shared by all nodes during Redis outages.
            return db.queryForObject("""
                insert into rate_limits as r(bucket,hits,expires_at) values (?,1,clock_timestamp()+interval '60 seconds')
                on conflict(bucket) do update set
                    hits=case when r.expires_at<=statement_timestamp() then 1 else r.hits+1 end,
                    expires_at=case when r.expires_at<=statement_timestamp() then excluded.expires_at else r.expires_at end
                returning hits
                """, Long.class, bucket);
        }
    }
}
