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
    @Autowired Outbox outbox;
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
        return request(body==null?"GET":"POST",path,cookies,body,expected);
    }

    HttpResponse<String> request(String method,String path,String cookies,String body,int expected) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/"+path))
                .timeout(Duration.ofSeconds(10)).header("Content-Type","application/json");
        if (cookies!=null) req.header("X-Requested-With","SeatLock");
        if (cookies!=null && !cookies.isEmpty()) req.header("Cookie",cookies);
        req.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body));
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

    String actor(String role) throws Exception {
        String email=UUID.randomUUID()+"@example.org";
        String session=register(email);
        db.update("update users set role=? where email=?",role,email);
        return session;
    }

    long createEvent(String organizer,boolean highDemand) throws Exception {
        return createEvent(organizer,highDemand,2);
    }

    long createEvent(String organizer,boolean highDemand,int rows) throws Exception {
        long venue=json.readTree(http("venues",organizer,
                json.writeValueAsString(Map.of("name","Test Hall","city","Delhi","rows",rows,"cols",6)),200).body()).get("id").asLong();
        return json.readTree(http("events",organizer,json.writeValueAsString(Map.of(
                "title","HTTP show","description","Integration journey","category","Culture",
                "startsAt",java.time.Instant.now().plusSeconds(86400).toString(),"venueId",venue,
                "highDemand",highDemand,"price",100,"premiumPrice",200)),200).body()).get("id").asLong();
    }

    @Test void organizerCatalogOwnershipAndRolesOverHttp() throws Exception {
        String owner=actor("ORGANIZER"), other=actor("ORGANIZER"), customer=actor("CUSTOMER"), admin=actor("ADMIN");
        http("venues",customer,null,403);
        http("analytics",customer,null,403);
        http("venues",owner,"{\"name\":\"Bad\",\"city\":\"Delhi\",\"rows\":0,\"cols\":1}",400);
        long event=createEvent(owner,false);
        var show=json.readTree(http("events/"+event,"",null,200).body());
        long venue=show.get("venueId").asLong();
        assertEquals(12,json.readTree(http("events/"+event+"/seats","",null,200).body()).size());
        http("events",other,json.writeValueAsString(Map.of("title","Foreign venue","description","Denied",
                "category","Music","startsAt",java.time.Instant.now().plusSeconds(86400).toString(),
                "venueId",venue,"highDemand",false,"price",100,"premiumPrice",200)),404);
        request("PATCH","events/"+event,other,"{\"active\":false}",404);
        request("PATCH","events/"+event,customer,"{\"active\":false}",403);
        request("PATCH","events/"+event,owner,"{\"active\":false}",200);
        http("events/"+event,"",null,404);
        http("events/"+event+"/seats","",null,404);
        http("events/"+event,other,null,404);
        http("events/"+event,owner,null,200);
        request("PATCH","events/"+event,admin,"{\"active\":true}",200);
        http("events/"+event,"",null,200);
        var me=json.readTree(http("auth/me",customer,null,200).body());
        long customerId=me.get("id").asLong();
        request("PATCH","users/"+customerId,owner,"{\"role\":\"ADMIN\"}",403);
        request("PATCH","users/"+customerId,admin,"{\"role\":\"INVALID\"}",400);
        request("PATCH","users/"+customerId,admin,"{\"role\":\"ORGANIZER\"}",200);
        http("venues",customer,null,200); // Existing sessions pick up role changes immediately.
        long adminId=json.readTree(http("auth/me",admin,null,200).body()).get("id").asLong();
        request("PATCH","users/"+adminId,admin,"{\"role\":\"CUSTOMER\"}",409);
        assertTrue(json.readTree(http("analytics",owner,null,200).body()).isArray());
    }

    @Test void refundsIdempotencyAndNotificationsOverHttp() throws Exception {
        String owner=actor("ORGANIZER"), buyer=actor("CUSTOMER"), other=actor("CUSTOMER");
        long event=createEvent(owner,false);
        var seats=json.readTree(http("events/"+event+"/seats","",null,200).body());
        long seat=seats.get(0).get("id").asLong(), second=seats.get(1).get("id").asLong();
        String body=json.writeValueAsString(Map.of("eventId",event,"seatId",seat,"key","refund"));
        long id=json.readTree(http("bookings",buyer,body,200).body()).get("id").asLong();
        assertEquals(id,json.readTree(http("bookings",buyer,body,200).body()).get("id").asLong());
        http("bookings",buyer,json.writeValueAsString(Map.of("eventId",event,"seatId",second,"key","refund")),409);
        http("bookings",other,json.writeValueAsString(Map.of("eventId",event,"seatId",seat,"key","taken")),409);
        var paid=json.readTree(http("bookings/"+id+"/pay",buyer,"{}",200).body());
        http("bookings/"+id+"/pay",buyer,"{}",200);
        assertEquals("REFUNDED",json.readTree(http("bookings/"+id+"/cancel",buyer,"{}",200).body()).get("status").asString());
        http("bookings/"+id+"/cancel",buyer,"{}",200);
        http("bookings/"+id+"/pay",buyer,"{}",409);
        http("checkin",owner,json.writeValueAsString(Map.of("token",paid.get("token").asString())),409);
        http("checkin",owner,json.writeValueAsString(Map.of("token",id+"."+"A".repeat(43))),400);
        http("checkin",owner,"{\"token\":\"bad\"}",400);
        http("bookings",other,json.writeValueAsString(Map.of("eventId",event,"seatId",seat,"key","released")),200);
        long notification=db.queryForObject("select id from outbox where booking_id=? and kind='REFUNDED'",Long.class,id);
        outbox.project(Long.toString(notification));
        outbox.project(Long.toString(notification));
        assertEquals(1,db.queryForObject("select count(*) from notifications where id=?",Integer.class,notification));
        assertEquals(1,db.queryForObject("select total from event_counts where event_id=? and kind='REFUNDED'",Integer.class,event));
        var inbox=json.readTree(http("notifications",buyer,null,200).body());
        assertTrue(java.util.stream.StreamSupport.stream(inbox.spliterator(),false).anyMatch(n->n.get("id").asLong()==notification));
        assertFalse(java.util.stream.StreamSupport.stream(json.readTree(http("notifications",other,null,200).body()).spliterator(),false)
                .anyMatch(n->n.get("id").asLong()==notification));
    }

    String group(long event,Long... seats) {
        return json.writeValueAsString(Map.of("eventId",event,"seatIds",seats,"key","checkout"));
    }

    @Test void groupCheckoutAndReplayOverHttp() throws Exception {
        String buyer=actor("CUSTOMER"), other=actor("CUSTOMER");
        long event=createEvent(actor("ORGANIZER"),false);
        var seats=json.readTree(http("events/"+event+"/seats","",null,200).body());
        long a=seats.get(0).get("id").asLong(), b=seats.get(1).get("id").asLong(), c=seats.get(2).get("id").asLong();
        String path="bookings/group", body=group(event,a,b,c);
        var held=json.readTree(http(path,buyer,body,200).body());
        assertEquals(3,held.size());
        assertEquals(Set.of(a,b,c),held.valueStream().map(n->n.get("seatId").asLong()).collect(Collectors.toSet()));
        var ids=held.valueStream().map(n->n.get("id").asLong()).toList();
        assertEquals(ids,json.readTree(http(path,buyer,body,200).body()).valueStream().map(n->n.get("id").asLong()).toList());
        http(path,buyer,group(event,a,b),409);
        String payment=json.writeValueAsString(Map.of("ids",ids));
        http(path+"/pay",other,payment,404);
        http(path+"/cancel",other,payment,404);
        ids.forEach(id->assertEquals("HELD",status(id)));
        var paid=json.readTree(http(path+"/pay",buyer,payment,200).body());
        assertEquals(3,paid.size());
        assertEquals(1,paid.valueStream().filter(n->!n.get("token").isNull()).count());
        String scan=json.writeValueAsString(Map.of("token",paid.get(0).get("token").asString()));
        http(path+"/pay",buyer,payment,200);
        ids.forEach(id->assertEquals("CONFIRMED",status(id)));
        assertEquals(1,db.queryForObject("select count(*) from outbox o join bookings b on b.id=o.booking_id where b.group_id=? and o.kind='PAYMENT_CONFIRMED'",Integer.class,ids.getFirst()));
        http("bookings/"+ids.getFirst()+"/cancel",buyer,"{}",409);
        http(path+"/cancel",buyer,payment,200);
        http(path+"/cancel",buyer,payment,200);
        ids.forEach(id->assertEquals("REFUNDED",status(id)));
        http("checkin",actor("ADMIN"),scan,409);
    }

    @Test void groupConflictAndFailedPaymentRollBackOverHttp() throws Exception {
        String buyer=actor("CUSTOMER"), other=actor("CUSTOMER");
        long event=createEvent(actor("ORGANIZER"),false);
        var seats=json.readTree(http("events/"+event+"/seats","",null,200).body());
        long a=seats.get(0).get("id").asLong(), b=seats.get(1).get("id").asLong(), c=seats.get(2).get("id").asLong();
        http("bookings",other,json.writeValueAsString(Map.of("eventId",event,"seatId",c,"key","taken")),200);
        http("bookings/group",buyer,group(event,a,c),409);
        assertEquals("[]",http("bookings",buyer,null,200).body());
        var held=json.readTree(http("bookings/group",buyer,group(event,a,b),200).body());
        long first=held.get(0).get("id").asLong(), last=held.get(1).get("id").asLong();
        http("bookings/"+last+"/cancel",buyer,"{}",409);
        http("bookings/"+first+"/pay",buyer,"{}",409);
        db.update("update bookings set expires_at=now()-interval '1 minute' where group_id=?",first);
        http("bookings/group/pay",buyer,json.writeValueAsString(Map.of("ids",List.of(first,last))),409);
        inventory.cleanup();
        assertEquals("EXPIRED",status(first));
        assertEquals("EXPIRED",status(last));
        assertEquals(0,db.queryForObject("select count(*) from outbox where booking_id=? and kind='PAYMENT_CONFIRMED'",Integer.class,first));
    }

    @Test void fiftySeatOrderHasOnePaymentAndTwoArrivals() throws Exception {
        String owner=actor("ORGANIZER"), buyer=actor("CUSTOMER");
        long event=createEvent(owner,true,9);
        var seats=db.queryForList("select id from seats where event_id=? order by id",Long.class,event);
        String path="bookings/group", body=group(event,seats.subList(0,50).toArray(Long[]::new));
        http(path,buyer,body,403);
        assertTrue(json.readTree(http("events/"+event+"/queue",buyer,"{}",200).body()).get("admitted").asBoolean());
        http(path,buyer,group(event,seats.subList(0,51).toArray(Long[]::new)),400);
        http(path,buyer,group(event,seats.getFirst(),seats.getFirst()),400);
        var held=json.readTree(http(path,buyer,body,200).body());
        var ids=held.valueStream().map(n->n.get("id").asLong()).toList();
        assertEquals(50,ids.size());
        long order=ids.getFirst();
        assertTrue(held.valueStream().allMatch(n->n.get("groupId").asLong()==order));
        assertEquals(1,held.valueStream().map(n->n.get("expiresAt").asString()).distinct().count());
        assertEquals(ids,json.readTree(http(path,buyer,body,200).body()).valueStream().map(n->n.get("id").asLong()).toList());
        http("bookings",buyer,json.writeValueAsString(Map.of("eventId",event,"seatId",seats.get(50),"key","extra")),409);
        String partial=json.writeValueAsString(Map.of("ids",ids.subList(0,49)));
        http(path+"/pay",buyer,partial,409);
        http(path+"/cancel",buyer,partial,409);
        String payment=json.writeValueAsString(Map.of("ids",ids));
        var paid=json.readTree(http(path+"/pay",buyer,payment,200).body());
        http(path+"/pay",buyer,payment,200);
        assertEquals(50,paid.size());
        assertTrue(paid.valueStream().allMatch(n->"CONFIRMED".equals(n.get("status").asString())));
        assertEquals(1,paid.valueStream().filter(n->!n.get("token").isNull()).count());
        assertEquals(1,db.queryForObject("select count(*) from outbox where event_id=? and kind='PAYMENT_CONFIRMED'",Integer.class,event));
        String scan=json.writeValueAsString(Map.of("token",paid.get(0).get("token").asString()));
        String outsider=actor("ORGANIZER");
        http("checkin/preview",buyer,scan,403);
        http("checkin/preview",outsider,scan,409);
        http("checkin",outsider,scan,409);
        String token=paid.get(0).get("token").asString();
        String first=json.writeValueAsString(Map.of("token",token,"count",30,"expectedRemaining",50));
        assertEquals(20,json.readTree(http("checkin",owner,first,200).body()).get("remaining").asInt());
        http("checkin",owner,first,409);
        http(path+"/cancel",buyer,payment,409);
        assertEquals(20,json.readTree(http("checkin/preview",owner,scan,200).body()).get("remaining").asInt());
        for (Number invalid : List.of(0,-1,1.5,21))
            http("checkin",owner,json.writeValueAsString(Map.of("token",token,"count",invalid,"expectedRemaining",20)),invalid.intValue()==21?409:400);
        assertEquals(30,db.queryForObject("select count(*) from bookings where group_id=? and checked_in",Integer.class,order));
        String last=json.writeValueAsString(Map.of("token",token,"count",20,"expectedRemaining",20));
        assertEquals(0,json.readTree(http("checkin",owner,last,200).body()).get("remaining").asInt());
        http("checkin/preview",owner,scan,409);
        http("checkin",owner,scan,409);
        http(path+"/cancel",buyer,payment,409);
        assertEquals(50,db.queryForObject("select count(*) from bookings where group_id=? and checked_in",Integer.class,order));
        request("PATCH","events/"+event,owner,"{\"active\":false}",200);
        http("events/"+event+"/queue",buyer,"{}",409);
    }

    @Test void overlappingFiftySeatRequestsHaveOneWinner() throws Exception {
        long event=createEvent(actor("ORGANIZER"),false,9), a=user(), b=user();
        var seats=db.queryForList("select id from seats where event_id=? order by id",Long.class,event);
        var codes=race(List.of(()->inventory.holdGroup(a,event,seats.subList(0,50),"a"),
                ()->inventory.holdGroup(b,event,seats.subList(4,54).reversed(),"b")));
        assertEquals(List.of(200,409),codes.stream().sorted().toList());
        assertEquals(50,db.queryForObject("select count(*) from bookings where event_id=?",Integer.class,event));
    }

    @Test void waitingRoomAdmissionRaceAndDuplicateProjection() throws Exception {
        String owner=actor("ORGANIZER");
        long event=createEvent(owner,true);
        var users=LongStream.generate(this::user).limit(16).boxed().toList();
        assertEquals(16,Collections.frequency(race(users.stream().<Runnable>map(u->()->inventory.join(u,event)).toList()),200));
        assertEquals(1,db.queryForObject("select count(*) from waiting_room where event_id=? and admitted_until is not null",Integer.class,event));
        assertEquals(16,db.queryForObject("select count(*) from waiting_room where event_id=?",Integer.class,event));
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
