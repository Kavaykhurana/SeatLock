package seatlock;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import static org.mockito.Mockito.*;

class DeliveryTest {
    @Test @SuppressWarnings("unchecked")
    void brokerFailureLeavesEventPendingForRetry() {
        JdbcTemplate db=mock(JdbcTemplate.class);
        KafkaTemplate<String,String> broker=mock(KafkaTemplate.class);
        when(db.queryForList(anyString())).thenReturn(List.of(Map.of("id",5L,"booking_id",9L)));
        when(broker.send("seatlock.events","9","5"))
            .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("offline")))
            .thenReturn(CompletableFuture.completedFuture(null));
        Outbox outbox=new Outbox(db,broker,true);
        outbox.publish();
        verify(db,never()).update(anyString(),eq(5L));
        outbox.publish();
        verify(db).update(contains("published_at"),eq(5L));
    }
}
