package seatlock;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.spec.SecretKeySpec;
import java.security.*;
import java.time.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.*;

@Service
class Accounts implements ApplicationRunner {
    record User(long id,String name,String email,String role) {}
    record Credentials(@NotBlank @Email @Size(max=254) String email,
                       @NotBlank @Size(min=10,max=72) String password) {}
    private static final org.slf4j.Logger audit = LoggerFactory.getLogger(Accounts.class);
    private static final SecureRandom random = new SecureRandom();
    private static final Duration accessLife = Duration.ofMinutes(15);
    private static final Duration sessionLife = Duration.ofDays(14);
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(11);
    private final String dummy = bcrypt.encode(UUID.randomUUID().toString());
    private final JdbcTemplate db;
    private final Environment env;
    private final JwtEncoder encoder;
    private final JwtDecoder decoder;

    Accounts(JdbcTemplate db, Environment env, @Value("${app.secret}") String secret) {
        this.db = db;
        this.env = env;
        if (secret.length() < 32) throw new IllegalStateException("JWT_SECRET requires 32 or more characters");
        var key = new SecretKeySpec(secret.getBytes(UTF_8),"HmacSHA256");
        encoder = NimbusJwtEncoder.withSecretKey(key).build();
        var verifier = NimbusJwtDecoder.withSecretKey(key).build();
        verifier.setJwtValidator(JwtValidators.createDefaultWithIssuer("seatlock"));
        decoder = verifier;
    }

    @Override public void run(ApplicationArguments args) {
        for (String role : List.of("ADMIN","ORGANIZER")) {
            String email = env.getProperty(role+"_EMAIL","");
            String password = env.getProperty(role+"_PASSWORD","");
            if (password.isBlank() && email.isBlank()) continue;
            if (!email.contains("@") || password.isBlank() || password.length()<10 || password.getBytes(UTF_8).length>72)
                throw new IllegalStateException("Invalid bootstrap credentials for "+role);
            db.update("""
                INSERT INTO users(name,email,password_hash,role) VALUES (?,?,?,?)
                ON CONFLICT(email) DO UPDATE SET password_hash=excluded.password_hash
                WHERE users.password_hash IS NULL AND users.google_id IS NULL AND users.role=excluded.role
                """,role,normalize(email),bcrypt.encode(password),role);
        }
    }

    private String normalize(String email) { return email.strip().toLowerCase(Locale.ROOT); }

    long password(Credentials credentials, String registerName) {
        String email = normalize(credentials.email());
        String password = credentials.password();
        if (password.getBytes(UTF_8).length>72)
            throw new ResponseStatusException(BAD_REQUEST,"Password exceeds 72 bytes");
        if (registerName != null) {
            try {
                return db.queryForObject("insert into users(name,email,password_hash) values(?,?,?) returning id",
                        Long.class,registerName.strip(),email,bcrypt.encode(password));
            } catch (DuplicateKeyException ex) {
                throw new ResponseStatusException(CONFLICT,"Email is unavailable");
            }
        }
        var rows = db.queryForList("select id,password_hash from users where email=?",email);
        String hash = rows.isEmpty()?null:(String) rows.getFirst().get("password_hash");
        if (!bcrypt.matches(password,hash==null?dummy:hash) || hash==null) {
            audit.warn("Password login rejected");
            throw new ResponseStatusException(UNAUTHORIZED,"Invalid email or password");
        }
        return (long) rows.getFirst().get("id");
    }

    long google(String subject,String email,String name) {
        // Never link an existing password or privileged account based on email alone.
        return db.queryForObject("""
            insert into users(name,email,google_id) values(?,?,?)
            on conflict(google_id) do update set name=excluded.name returning id
            """,Long.class,name==null?email:name,normalize(email),subject);
    }

    User user(long id) {
        return db.queryForObject("select id,name,email,role from users where id=?",
                (r,i)->new User(id,r.getString("name"),r.getString("email"),r.getString("role")),id);
    }

    User authenticate(String access) {
        if (access==null || access.isBlank()) return null;
        try {
            var token = decoder.decode(access);
            long id = Long.parseLong(token.getSubject());
            UUID sid = UUID.fromString(token.getId());
            return db.query("""
                select name,email,role from users join login_sessions s on users.id=s.user_id
                where users.id=? and s.id=? and expires_at>now()
                """,(r,i)->new User(id,r.getString(1),r.getString(2),r.getString(3)),id,sid)
                .stream().findFirst().orElse(null);
        } catch (JwtException | IllegalArgumentException ex) {
            return null;
        }
    }

    static String cookie(HttpServletRequest req,String name) {
        if (req.getCookies()!=null)
            for (var cookie:req.getCookies()) if (cookie.getName().equals(name)) return cookie.getValue();
        return null;
    }

    private byte[] hash(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private void cookies(HttpServletResponse res,String access,String refresh,boolean clear) {
        for (boolean first : List.of(true,false)) {
            var cookie = ResponseCookie.from(first?"SL_ACCESS":"SL_REFRESH",first?access:refresh)
                    .path(first?"/":"/api/auth").httpOnly(true).sameSite("Lax")
                    .secure(env.getProperty("COOKIE_SECURE",Boolean.class,false))
                    .maxAge(clear?Duration.ZERO:first?accessLife:sessionLife).build();
            res.addHeader(HttpHeaders.SET_COOKIE,cookie.toString());
        }
    }

    @Transactional
    public User login(long id,HttpServletResponse res) {
        UUID sid = UUID.randomUUID();
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String refresh = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer("seatlock").subject(Long.toString(id))
                .id(sid.toString()).issuedAt(now).expiresAt(now.plus(accessLife)).build();
        String access = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),claims)).getTokenValue();
        db.update("insert into login_sessions values(?,?,?,?)",sid,id,hash(refresh),now.plus(sessionLife).atOffset(ZoneOffset.UTC));
        cookies(res,access,refresh,false);
        audit.info("Session issued user={}",id);
        return user(id);
    }

    @Transactional
    public User rotate(HttpServletRequest req,HttpServletResponse res,boolean logout) {
        String token = cookie(req,"SL_REFRESH");
        var ids = db.queryForList("delete from login_sessions where refresh_hash=? and expires_at>now() returning user_id",
                Long.class,hash(token==null?"":token));
        if (logout) {
            cookies(res,"","",true);
            if (!ids.isEmpty()) audit.info("Logout user={}",ids.getFirst());
            return null;
        }
        if (ids.isEmpty()) throw new ResponseStatusException(UNAUTHORIZED,"Sign in again");
        return login(ids.getFirst(),res);
    }

    @Scheduled(fixedDelay=3600000)
    void prune() { db.update("delete from login_sessions where expires_at<=now()"); }
}
