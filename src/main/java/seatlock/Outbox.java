package seatlock;

import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.backoff.FixedBackOff;

@Service
@Slf4j
public class Outbox {
    private final JdbcTemplate db;
    private final KafkaTemplate<String,String> kafka;
    private final boolean enabled;

    Outbox(JdbcTemplate db, KafkaTemplate<String,String> kafka,
           @Value("${KAFKA_ENABLED:false}") boolean enabled) {
        this.db = db;
        this.kafka = kafka;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay=500)
    @Transactional
    public void publish() {
        var batch = db.queryForList("""
            select id,booking_id from outbox where published_at is null
            order by id limit 100 for update skip locked
            """);
        for (var row : batch) {
            long id = (Long)row.get("id");
            if (row.get("booking_id") != null) {
                if (enabled) {
                    try {
                        kafka.send("seatlock.events",row.get("booking_id").toString(),Long.toString(id))
                            .get(7,TimeUnit.SECONDS);
                    } catch (Exception e) {
                        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                        log.warn("Publication deferred id={} cause={}",id,e.toString());
                        return;
                    }
                } else project(Long.toString(id));
            }
            db.update("update outbox set published_at=clock_timestamp() where id=?",id);
        }
    }

    @Transactional
    @KafkaListener(topics="seatlock.events",groupId="inbox",autoStartup="${KAFKA_ENABLED:false}")
    public void project(String key) {
        db.update("""
            with delivered as (
              insert into notifications(id,user_id,message,created_at)
              select o.id,b.user_id,e.title || ' · ' ||
                case when b.group_id is null then s.label else
                    (select count(*) from bookings m where m.group_id=b.group_id) || ' seats' end || ' · ' ||
                initcap(replace(o.kind,'_',' ')),o.created_at
              from outbox o join bookings b on b.id=o.booking_id
              join events e on e.id=b.event_id join seats s on s.id=b.seat_id
              where o.id=? on conflict do nothing returning id
            )
            insert into event_counts(event_id,kind,total)
            select event_id,kind,1 from delivered join outbox using(id)
            on conflict(event_id,kind) do update set total=event_counts.total+1
            """,Long.parseLong(key));
    }
}

@Configuration
@ConditionalOnProperty(name="KAFKA_ENABLED",havingValue="true")
class DeliveryConfig {
    @Bean NewTopic eventsTopic() { return TopicBuilder.name("seatlock.events").partitions(3).replicas(1).build(); }
    @Bean NewTopic deadTopic() { return TopicBuilder.name("seatlock.events.DLT").partitions(3).replicas(1).build(); }
    @Bean CommonErrorHandler deliveryErrors(KafkaTemplate<String,String> kafka) {
        var recoverer = new DeadLetterPublishingRecoverer(kafka,(record,error) ->
            new org.apache.kafka.common.TopicPartition(record.topic()+".DLT",record.partition()));
        recoverer.setFailIfSendResultIsError(true);
        return new DefaultErrorHandler(recoverer,new FixedBackOff(1000,3));
    }
}
