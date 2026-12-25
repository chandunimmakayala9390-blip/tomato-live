package com.tomato.location.dto;

public record RiderLocationResponse(
        Long riderId,
        double latitude,
        double longitude,
        long updatedAtEpochMs,
        boolean online) {
}
