package com.tomato.location;

import com.tomato.location.dto.NearbyRider;
import com.tomato.location.dto.RiderLocationResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

@Service
public class RiderLocationService {

    public static final String GEO_KEY = "riders:geo";
    // Only server-created simulator identities carry this immutable batch marker.
    private static final Pattern SIMULATOR = Pattern.compile(
            "eval-(?:rider|restaurant)-sim([0-9a-f]{32})-[0-9]+@tomato[.]local");

    static String geoKey(String email) {
        if (email == null) return GEO_KEY;
        var match = SIMULATOR.matcher(email);
        return match.matches() ? GEO_KEY + ":sim:" + match.group(1) : GEO_KEY;
    }

    private static final String LAST_SEEN_PREFIX = "rider:last_seen:";
    private static final Duration LAST_SEEN_TTL = Duration.ofHours(24);

    private final StringRedisTemplate redisTemplate;
    private final long offlineTimeoutMs;

    public RiderLocationService(
            StringRedisTemplate redisTemplate,
            @Value("${app.dispatch.rider-offline-seconds:60}") long offlineTimeoutSeconds) {
        this.redisTemplate = redisTemplate;
        this.offlineTimeoutMs = offlineTimeoutSeconds * 1000L;
    }

    public RiderLocationResponse updateLocation(Long riderId, double latitude, double longitude) {
        return updateLocation(riderId, latitude, longitude, null);
    }

    public RiderLocationResponse updateLocation(Long riderId, double latitude, double longitude, String email) {
        String key = geoKey(email);
        long nowMs = System.currentTimeMillis();
        String member = riderId.toString();

        // Redis GEO stores (longitude, latitude) — X = lng, Y = lat!
        redisTemplate.opsForGeo().add(key, new Point(longitude, latitude), member);
        if (!GEO_KEY.equals(key)) {
            redisTemplate.expire(key, LAST_SEEN_TTL);
        }
        redisTemplate.opsForValue().set(LAST_SEEN_PREFIX + member, Long.toString(nowMs), LAST_SEEN_TTL);

        return new RiderLocationResponse(riderId, latitude, longitude, nowMs, true);
    }

    public Optional<RiderLocationResponse> getLocation(Long riderId, String email) {
        String member = riderId.toString();
        List<Point> positions = redisTemplate.opsForGeo().position(geoKey(email), member);
        if (positions == null || positions.isEmpty() || positions.get(0) == null) {
            return Optional.empty();
        }
        Point point = positions.get(0);
        String lastSeenStr = redisTemplate.opsForValue().get(LAST_SEEN_PREFIX + member);
        if (lastSeenStr == null) {
            return Optional.empty();
        }
        long lastSeenMs = parseLongSafe(lastSeenStr, 0L);
        boolean online = (System.currentTimeMillis() - lastSeenMs) <= offlineTimeoutMs;
        return Optional.of(new RiderLocationResponse(
                riderId,
                point.getY(),
                point.getX(),
                lastSeenMs,
                online));
    }

    public List<NearbyRider> findNearbyOnlineRiders(double latitude, double longitude, double radiusKm) {
        return findNearbyOnlineRiders(latitude, longitude, radiusKm, null);
    }

    public List<NearbyRider> findNearbyOnlineRiders(double latitude, double longitude, double radiusKm,
                                                   String restaurantEmail) {
        GeoResults<RedisGeoCommands.GeoLocation<String>> results = redisTemplate.opsForGeo().search(
                geoKey(restaurantEmail),
                GeoReference.fromCoordinate(longitude, latitude),
                new Distance(radiusKm, Metrics.KILOMETERS),
                RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                        .includeDistance()
                        .includeCoordinates()
                        .sortAscending());

        if (results == null || results.getContent().isEmpty()) {
            return List.of();
        }

        List<GeoResult<RedisGeoCommands.GeoLocation<String>>> entries = results.getContent();
        List<String> lastSeenKeys = new ArrayList<>(entries.size());
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> entry : entries) {
            lastSeenKeys.add(LAST_SEEN_PREFIX + entry.getContent().getName());
        }

        List<String> lastSeenValues = redisTemplate.opsForValue().multiGet(lastSeenKeys);
        long nowMs = System.currentTimeMillis();

        List<NearbyRider> onlineRiders = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            String lastSeenStr = (lastSeenValues != null && i < lastSeenValues.size()) ? lastSeenValues.get(i) : null;
            if (lastSeenStr == null) {
                continue;
            }
            long lastSeenMs = parseLongSafe(lastSeenStr, 0L);
            if ((nowMs - lastSeenMs) > offlineTimeoutMs) {
                continue;
            }

            GeoResult<RedisGeoCommands.GeoLocation<String>> entry = entries.get(i);
            String member = entry.getContent().getName();
            Point point = entry.getContent().getPoint();
            Distance distance = entry.getDistance();
            if (point == null) {
                continue;
            }
            double distKm = distance != null ? distance.getValue() : 0.0;
            onlineRiders.add(new NearbyRider(Long.parseLong(member), point.getY(), point.getX(), distKm));
        }
        return onlineRiders;
    }

    /**
     * Test helper / administrative helper to explicitly set a rider's last-seen timestamp.
     */
    public void setLastSeenEpochMs(Long riderId, long epochMs) {
        redisTemplate.opsForValue().set(LAST_SEEN_PREFIX + riderId, Long.toString(epochMs), LAST_SEEN_TTL);
    }

    public void removeRider(Long riderId) {
        removeRider(riderId, null);
    }

    public void removeRider(Long riderId, String email) {
        String member = riderId.toString();
        redisTemplate.opsForGeo().remove(geoKey(email), member);
        redisTemplate.delete(LAST_SEEN_PREFIX + member);
    }

    private long parseLongSafe(String value, long fallback) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}
