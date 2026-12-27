package seatlock;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "management.server.port=0","seatlock.queue-capacity=1","KAFKA_ENABLED=false",
        "spring.data.redis.host=127.0.0.1","spring.data.redis.port=1","app.secret=${random.uuid}",
        "ADMIN_EMAIL=","ADMIN_PASSWORD=","ORGANIZER_EMAIL=","ORGANIZER_PASSWORD="})
class BookingTest {
    static final HttpClient client = HttpClient.newHttpClient();
    static final ObjectMapper json = new ObjectMapper();
    @Autowired JdbcTemplate db;
    @Autowired Inventory inventory;
    @Autowired TransactionTemplate tx;
    @Value("${local.server.port}") int port;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        String url = System.getenv("TEST_DATABASE_URL");
        if (url==null) {
            var pg = new PostgreSQLContainer("postgres:16-alpine");
            pg.start();
            properties.add("spring.datasource.url",pg::getJdbcUrl);
            properties.add("spring.datasource.username",pg::getUsername);
            properties.add("spring.datasource.password",pg::getPassword);
        } else {
            String schema = "test_"+UUID.randomUUID().toString().replace("-","");
            properties.add("spring.datasource.url",()->url);
            properties.add("spring.flyway.default-schema",()->schema);
            properties.add("spring.datasource.hikari.schema",()->schema);
        }
    }

    HttpResponse<String> http(String path,String cookies,String body,int expected) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/"+path))
                .timeout(Duration.ofSeconds(10)).header("Content-Type","application/json");
        if (cookies!=null) req.header("X-Requested-With","SeatLock");
        if (cookies!=null && !cookies.isEmpty()) req.header("Cookie",cookies);
        if (body!=null) req.POST(HttpRequest.BodyPublishers.ofString(body));
        var response = client.send(req.build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(expected,response.statusCode(),path+" "+response.body());
        return response;
    }

    String cookies(HttpResponse<String> response) {
        var headers = response.headers().allValues("Set-Cookie");
        assertTrue(headers.stream().allMatch(h->h.contains("HttpOnly") && h.contains("SameSite=Lax")));
        return headers.stream().map(h->h.split(";",2)[0]).collect(Collectors.joining("; "));
    }

    String register(String email) throws Exception {
        return cookies(http("auth/register","",json.writeValueAsString(Map.of("email",email,
                "name","Test","password",UUID.randomUUID().toString(),"role","ADMIN")),200));
    }

    @Test void authenticationAndRotation() throws Exception {
        String password = UUID.randomUUID().toString();
        String body = json.writeValueAsString(Map.of("name","Test","email","alice@example.org","password",password));
        http("auth/register",null,body,403);
        http("auth/register","",body,200);
        http("auth/login","",body.replace(password,UUID.randomUUID().toString()),401);
        String first = cookies(http("auth/login","",body,200));
        http("auth/me",first,null,200);
        http("users",first,null,403);
        String next = cookies(http("auth/refresh",first,"{}",200));
        http("auth/refresh",first,"{}",401);
        http("auth/me",first,null,401);
        http("auth/me",next,null,200);
        http("auth/logout",next,"{}",204);
        http("auth/me",next,null,401);
        http("auth/refresh",next,"{}",401);
    }

    @Test void ticketJourneyOverHttp() throws Exception {
        http("bookings","",null,401);
        String buyer = register("buyer@example.org");
        String other = register("other@example.org");
        http("users",other,null,403);
        String request = "{\"eventId\":1,\"seatId\":1,\"key\":\"purchase\"}";
        var held = json.readTree(http("bookings",buyer,request,200).body());
        long id = held.get("id").asLong();
        String path = "bookings/"+id;
        http(path+"/pay",other,"{}",404);
        http(path+"/cancel",other,"{}",404);
        assertEquals("[]",http("bookings",other,null,200).body());
        var paid = json.readTree(http(path+"/pay",buyer,"{}",200).body());
        assertEquals("CONFIRMED",paid.get("status").asString());
        String scan = json.writeValueAsString(Map.of("token",paid.get("token").asString()));
        http("checkin",buyer,scan,403);
        db.update("update users set role='ORGANIZER' where email='other@example.org'");
        http("checkin",other,scan,409);
        db.update("update users set role='ADMIN' where email='other@example.org'");
        http("users",other,null,200);
        http("checkin",other,scan,200);
        http("checkin",other,scan,409);
        http(path+"/cancel",buyer,"{}",409);
    }

    long user() {
        return db.queryForObject("insert into users(name,email) values ('Tester',?) returning id",
                Long.class,UUID.randomUUID()+"@example.org");
    }

    List<Integer> race(List<Runnable> tasks) throws Exception {
        var barrier = new CyclicBarrier(tasks.size());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = tasks.stream().map(task->executor.submit(()->{
                barrier.await(10,TimeUnit.SECONDS);
                try { task.run(); return 200; }
                catch (ResponseStatusException ex) { return ex.getStatusCode().value(); }
            })).toList();
            var codes = new ArrayList<Integer>();
            for (var result:results) codes.add(result.get(20,TimeUnit.SECONDS));
            return codes;
        }
    }

    @Test void oneWinnerWhileRedisOffline() throws Exception {
        var users = LongStream.generate(this::user).limit(24).boxed().toList();
        var codes = race(users.stream().<Runnable>map(id->()->inventory.hold(id,1,2,"race")).toList());
        assertEquals(1,Collections.frequency(codes,200));
        assertEquals(23,Collections.frequency(codes,409));
        assertEquals(1,db.queryForObject("select count(*) from bookings where seat_id=2",Integer.class));
    }

    @Test void duplicateRequestsAndCallbacks() throws Exception {
        long user = user();
        assertEquals(List.of(200,200),race(Collections.nCopies(2,()->inventory.hold(user,1,3,"retry"))));
        long booking = inventory.hold(user,1,3,"retry");
        assertEquals(List.of(200,200),race(Collections.nCopies(2,()->inventory.pay(user,booking))));
        assertEquals(1,db.queryForObject("select count(*) from outbox where booking_id=? and kind='PAYMENT_CONFIRMED'",Integer.class,booking));
    }

    @Test void concurrentCancellation() throws Exception {
        long user = user();
        long booking = inventory.hold(user,1,4,"cancel");
        var results = race(List.of(()->inventory.pay(user,booking),()->inventory.cancel(user,booking),()->inventory.cancel(user,booking)));
        assertEquals(List.of(200,200),results.subList(1,3));
        assertTrue(Set.of(200,409).contains(results.getFirst()));
        assertEquals(results.getFirst()==200?"REFUNDED":"CANCELLED",status(booking));
    }

    String status(long booking) {
        return db.queryForObject("select status from bookings where id=?",String.class,booking);
    }

    @Test void expirationWinsAgainstLatePayment() throws Exception {
        long user = user();
        long booking = inventory.hold(user,1,5,"late");
        db.update("update bookings set expires_at=now()-interval '1 second' where id=?",booking);
        assertEquals(List.of(409,200),race(List.of(()->inventory.pay(user,booking),inventory::cleanup)));
        // SKIP LOCKED may bypass a contested row until the next sweep.
        for (int attempt=0;attempt<30 && "HELD".equals(status(booking));attempt++) Thread.sleep(100);
        assertEquals("EXPIRED",status(booking));
        assertNotEquals(booking,inventory.hold(user,1,5,"new"));
    }

    @Test void rollbackIncludesOutbox() {
        long user = user();
        Long id = tx.execute(transaction->{
            long booking = inventory.hold(user,1,6,"rollback");
            transaction.setRollbackOnly();
            return booking;
        });
        assertEquals(0,db.queryForObject("select count(*) from bookings where id=?",Integer.class,id));
        assertEquals(0,db.queryForObject("select count(*) from outbox where booking_id=?",Integer.class,id));
    }

    @Test void waitingRoomFifo() {
        long first=user(), second=user(), third=user();
        long seat = db.queryForObject("select min(id) from seats where event_id=4",Long.class);
        assertEquals(true,inventory.join(first,4).get("admitted"));
        assertEquals(1,((Number) inventory.join(second,4).get("position")).intValue());
        assertEquals(false,inventory.join(third,4).get("admitted"));
        assertEquals(403,assertThrows(ResponseStatusException.class,()->inventory.hold(second,4,seat,"early")).getStatusCode().value());
        db.update("update waiting_room set admitted_until=now()-interval '1 second' where user_id=?",first);
        assertEquals(false,inventory.join(third,4).get("admitted"));
        assertEquals(true,inventory.join(second,4).get("admitted"));
        inventory.hold(second,4,seat,"admitted");
    }
}
