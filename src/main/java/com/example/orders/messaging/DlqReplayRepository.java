package com.example.orders.messaging;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;

import java.time.Instant;

@ApplicationScoped
public class DlqReplayRepository {

    private final EntityManager entityManager;

    @Inject
    public DlqReplayRepository(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Transactional
    public boolean isReplayed(String sourceTopic, int partition, long offset) {
        return ((Number) entityManager.createNativeQuery("""
                        SELECT COUNT(*) FROM dlq_replays
                        WHERE source_topic = :topic AND partition = :partition AND record_offset = :offset
                        """)
                .setParameter("topic", sourceTopic)
                .setParameter("partition", partition)
                .setParameter("offset", offset)
                .getSingleResult()).longValue() > 0;
    }

    @Transactional
    public void markReplayed(String sourceTopic, int partition, long offset, Instant now) {
        entityManager.createNativeQuery("""
                        INSERT INTO dlq_replays (source_topic, partition, record_offset, replayed_at)
                        VALUES (:topic, :partition, :offset, :now)
                        ON CONFLICT (source_topic, partition, record_offset) DO NOTHING
                        """)
                .setParameter("topic", sourceTopic)
                .setParameter("partition", partition)
                .setParameter("offset", offset)
                .setParameter("now", now)
                .executeUpdate();
    }
}
