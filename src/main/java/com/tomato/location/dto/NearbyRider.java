package com.tomato.location.dto;

public record NearbyRider(
        Long riderId,
        double latitude,
        double longitude,
        double distanceKm) {
}
