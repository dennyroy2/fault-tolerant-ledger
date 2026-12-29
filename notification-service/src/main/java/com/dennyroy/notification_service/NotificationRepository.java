package com.dennyroy.notification_service;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class NotificationRepository {

    private final JdbcClient jdbc;

    public NotificationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Table names are schema-qualified so queries never depend on search_path. */
    public void insert(PaymentCompletedEvent event, String message) {
        jdbc.sql("""
                INSERT INTO notification.notifications
                    (event_id, payment_id, recipient_account_id, amount, message)
                VALUES (:eventId, :paymentId, :recipient, :amount, :message)
                """)
                .param("eventId", event.eventId())
                .param("paymentId", event.paymentId())
                .param("recipient", event.toAccountId())
                .param("amount", event.amount())
                .param("message", message)
                .update();
    }
}
