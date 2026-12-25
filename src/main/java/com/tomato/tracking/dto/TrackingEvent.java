package com.tomato.tracking.dto;

import java.time.OffsetDateTime;

public record TrackingEvent(
        Long orderId,
        String status,
        Long riderId,
        Double riderLatitude,
        Double riderLongitude,
        Long etaSeconds,
        Integer etaMinutes,
        String etaSource,
        OffsetDateTime timestamp) {
}
