package com.tomato.payment;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface PaymentWebhookEventsRepository extends JpaRepository<PaymentWebhookEvents, String> {
    @Modifying
    @Query(value = """
            INSERT INTO payment_webhook_events (provider_event_id, order_id, event_type)
            VALUES (?1, ?2, ?3) ON CONFLICT (provider_event_id) DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(String eventId, Long orderId, String eventType);
}
