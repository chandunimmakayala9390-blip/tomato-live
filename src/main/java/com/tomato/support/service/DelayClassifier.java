package com.tomato.support.service;

import com.tomato.dispatch.RiderOffers;
import com.tomato.dispatch.RiderOffersRepository;
import com.tomato.location.RiderLocationService;
import com.tomato.location.dto.NearbyRider;
import com.tomato.location.dto.RiderLocationResponse;
import com.tomato.order.Orders;
import com.tomato.payment.PaymentsRepository;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Classifies delay reasons strictly from real PostgreSQL and Redis state.
 * Never invents reasons when data is insufficient.
 */
@Service
public class DelayClassifier {

    private final PaymentsRepository paymentsRepository;
    private final RiderOffersRepository riderOffersRepository;
    private final RiderLocationService riderLocationService;
    private final double searchRadiusKm;

    public DelayClassifier(
            PaymentsRepository paymentsRepository,
            RiderOffersRepository riderOffersRepository,
            RiderLocationService riderLocationService,
            @Value("${app.dispatch.radius-km:5.0}") double searchRadiusKm) {
        this.paymentsRepository = paymentsRepository;
        this.riderOffersRepository = riderOffersRepository;
        this.riderLocationService = riderLocationService;
        this.searchRadiusKm = searchRadiusKm;
    }

    public DelayClassification classify(Orders order) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        String status = order.getStatus();
        evidence.put("order_status", status);
        long ageMinutes = order.getCreatedAt() != null
                ? Math.max(0L, Duration.between(order.getCreatedAt(), OffsetDateTime.now()).toMinutes())
                : -1L;
        if (ageMinutes >= 0) {
            evidence.put("order_age_minutes", ageMinutes);
        }

        if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) {
            return new DelayClassification("UNKNOWN", evidence);
        }

        String paymentStatus = paymentsRepository.findById(order.getId())
                .map(payment -> payment.getStatus())
                .orElse("MISSING");
        evidence.put("payment_status", paymentStatus);

        if ("PLACED".equals(status)) {
            if ("PENDING".equals(paymentStatus) || "FAILED".equals(paymentStatus)) {
                return new DelayClassification("PAYMENT_PROCESSING_DELAY", evidence);
            }
            return new DelayClassification("UNKNOWN", evidence);
        }

        if ("ACCEPTED".equals(status)) {
            return new DelayClassification("RESTAURANT_PREPARATION_DELAY", evidence);
        }

        Optional<RiderOffers> assignedOpt = riderOffersRepository.findAssignedByOrderId(order.getId());
        if ("READY".equals(status)) {
            if (assignedOpt.isEmpty()) {
                Optional<RiderOffers> pendingOpt = riderOffersRepository.findPendingByOrderId(order.getId());
                evidence.put("has_pending_offer", pendingOpt.isPresent());
                List<NearbyRider> nearby = riderLocationService.findNearbyOnlineRiders(
                        order.getRestaurant().getLatitude(),
                        order.getRestaurant().getLongitude(),
                        searchRadiusKm, order.getRestaurant().getUser().getEmail());
                evidence.put("nearby_online_riders", nearby.size());
                if (nearby.isEmpty() || pendingOpt.isEmpty()) {
                    return new DelayClassification("NO_RIDER_AVAILABLE", evidence);
                }
                return new DelayClassification("UNKNOWN", evidence);
            }
            Long riderId = assignedOpt.get().getRider().getId();
            evidence.put("assigned_rider_id", riderId);
            Optional<RiderLocationResponse> loc = riderLocationService.getLocation(
                    riderId, assignedOpt.get().getRider().getUser().getEmail());
            if (loc.isEmpty() || !loc.get().online()) {
                evidence.put("rider_online", false);
                return new DelayClassification("RIDER_LOCATION_UNAVAILABLE", evidence);
            }
            evidence.put("rider_online", true);
            return new DelayClassification("RIDER_PICKUP_DELAY", evidence);
        }

        if ("PICKED_UP".equals(status)) {
            if (assignedOpt.isPresent()) {
                Long riderId = assignedOpt.get().getRider().getId();
                evidence.put("assigned_rider_id", riderId);
                Optional<RiderLocationResponse> loc = riderLocationService.getLocation(
                        riderId, assignedOpt.get().getRider().getUser().getEmail());
                if (loc.isEmpty() || !loc.get().online()) {
                    evidence.put("rider_online", false);
                    return new DelayClassification("RIDER_LOCATION_UNAVAILABLE", evidence);
                }
                evidence.put("rider_online", true);
                return new DelayClassification("DELIVERY_TRAVEL_DELAY", evidence);
            }
            return new DelayClassification("UNKNOWN", evidence);
        }

        return new DelayClassification("UNKNOWN", evidence);
    }

    public record DelayClassification(String reason, Map<String, Object> evidence) {
    }
}
