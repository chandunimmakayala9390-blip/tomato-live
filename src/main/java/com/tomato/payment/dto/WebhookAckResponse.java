package com.tomato.payment.dto;

public record WebhookAckResponse(
        boolean received,
        boolean duplicate,
        String eventId,
        Long orderId,
        String orderStatus,
        String paymentStatus) {
}
