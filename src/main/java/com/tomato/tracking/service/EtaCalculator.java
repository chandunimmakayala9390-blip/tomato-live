package com.tomato.tracking.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Estimates travel ETA from straight-line Haversine distance divided by a
 * configurable average urban delivery speed (default 25 km/h).
 */
@Component
public class EtaCalculator {

    private static final double EARTH_RADIUS_KM = 6371.0;

    private final double avgSpeedKmh;

    public EtaCalculator(@Value("${app.tracking.avg-speed-kmh:25.0}") double avgSpeedKmh) {
        this.avgSpeedKmh = avgSpeedKmh > 0 ? avgSpeedKmh : 25.0;
    }

    public double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }

    public long estimateSeconds(double fromLat, double fromLng, double toLat, double toLng) {
        double distanceKm = haversineKm(fromLat, fromLng, toLat, toLng);
        double hours = distanceKm / avgSpeedKmh;
        return Math.max(0L, Math.round(hours * 3600.0));
    }

    public double getAvgSpeedKmh() {
        return avgSpeedKmh;
    }
}
