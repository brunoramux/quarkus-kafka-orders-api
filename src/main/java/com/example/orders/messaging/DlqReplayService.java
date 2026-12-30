package com.example.orders.messaging;

import com.example.orders.audit.AuditService;
import com.example.orders.common.error.InvalidRequestException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.smallrye.reactive.messaging.MutinyEmitter;
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.reactive.messaging.Channel;
import org.eclipse.microprofile.reactive.messaging.Message;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * Replay administrativo de DLQ: lê os registros ainda não replayed de
 * {@code order-events-dlq} ou {@code payment-events-dlq} e os republica no
 * tópico original. A tabela {@code dlq_replays} garante que cada
 * (tópico, partição, offset) seja reenviado no máximo uma vez; como o envio ao
 * Kafka e o registro no banco não são atômicos, uma queda entre eles pode
 * causar duplicata — absorvida pela idempotência dos consumidores.
 */
@ApplicationScoped
public class DlqReplayService {

    private static final Logger LOG = Logger.getLogger(DlqReplayService.class);

    private static final Map<String, String> TARGETS = Map.of(
            "order-events-dlq", "order-events",
            "payment-events-dlq", "payment-events");

    private final DlqReplayRepository replayRepository;
    private final Instance<MutinyEmitter<String>> orderEmitter;
    private final Instance<MutinyEmitter<String>> paymentEmitter;
    private final AuditService audit;
    private final Clock clock;
    private final Counter replayedCounter;

    @Inject
    public DlqReplayService(DlqReplayRepository replayRepository,
                            @Channel("order-events-out") Instance<MutinyEmitter<String>> orderEmitter,
                            @Channel("payment-events-out") Instance<MutinyEmitter<String>> paymentEmitter,
                            AuditService audit, Clock clock, MeterRegistry meterRegistry) {
        this.replayRepository = replayRepository;
        this.orderEmitter = orderEmitter;
        this.paymentEmitter = paymentEmitter;
        this.audit = audit;
        this.clock = clock;
        this.replayedCounter = meterRegistry.counter("dlq.replayed");
    }

    public int replay(String sourceTopic, int limit) {
        String targetTopic = TARGETS.get(sourceTopic);
        if (targetTopic == null) {
            throw new InvalidRequestException("INVALID_DLQ_TOPIC",
                    "sourceTopic deve ser order-events-dlq ou payment-events-dlq.");
        }
        if (limit < 1 || limit > 100) {
            throw new InvalidRequestException("INVALID_LIMIT", "limit deve estar entre 1 e 100.");
        }
        String bootstrapServers = ConfigProvider.getConfig().getValue("kafka.bootstrap.servers", String.class);
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "dlq-replay-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());

        int replayed = 0;
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            List<PartitionInfo> infos = consumer.partitionsFor(sourceTopic, Duration.ofSeconds(10));
            if (infos == null || infos.isEmpty()) {
                return 0;
            }
            List<TopicPartition> partitions = infos.stream()
                    .map(info -> new TopicPartition(sourceTopic, info.partition()))
                    .toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> endOffsets = new HashMap<>(consumer.endOffsets(partitions, Duration.ofSeconds(10)));

            int idlePolls = 0;
            while (replayed < limit && idlePolls < 8) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(250));
                if (records.isEmpty()) {
                    idlePolls++;
                    boolean exhausted = partitions.stream()
                            .allMatch(tp -> consumer.position(tp) >= endOffsets.getOrDefault(tp, 0L));
                    if (exhausted) {
                        break;
                    }
                    continue;
                }
                idlePolls = 0;
                for (ConsumerRecord<String, String> record : records) {
                    if (replayed >= limit) {
                        break;
                    }
                    if (record.value() == null) {
                        continue;
                    }
                    if (replayRepository.isReplayed(sourceTopic, record.partition(), record.offset())) {
                        continue;
                    }
                    publish(targetTopic, record);
                    replayRepository.markReplayed(sourceTopic, record.partition(), record.offset(), clock.instant());
                    replayed++;
                    replayedCounter.increment();
                }
            }
        }
        if (replayed > 0) {
            audit.record("admin", "admin", "DLQ_REPLAYED", "topic", sourceTopic, null,
                    Map.of("targetTopic", targetTopic, "replayed", replayed));
            LOG.infof("DLQ replay: %d registro(s) de %s republicado(s) em %s", replayed, sourceTopic, targetTopic);
        }
        return replayed;
    }

    private void publish(String targetTopic, ConsumerRecord<String, String> record) {
        MutinyEmitter<String> emitter = "payment-events".equals(targetTopic) ? paymentEmitter.get() : orderEmitter.get();
        Message<String> message = Message.of(record.value());
        if (record.key() != null) {
            message = message.addMetadata(OutgoingKafkaRecordMetadata.<String>builder()
                    .withKey(record.key())
                    .build());
        }
        try {
            emitter.sendMessage(message).await().atMost(Duration.ofSeconds(10));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Falha ao republicar registro da DLQ offset=" + record.offset(), e);
        }
    }
}
