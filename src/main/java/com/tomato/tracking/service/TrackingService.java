package com.tomato.tracking.service;

import com.tomato.dispatch.RiderOffers;
import com.tomato.dispatch.RiderOffersRepository;
import com.tomato.location.RiderLocationService;
import com.tomato.location.dto.RiderLocationResponse;
import com.tomato.order.Orders;
import com.tomato.order.OrdersRepository;
import com.tomato.order.service.OrderAccessService;
import com.tomato.tracking.dto.TrackingEvent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private final OrderAccessService orderAccessService;
    private final OrdersRepository ordersRepository;
    private final RiderOffersRepository riderOffersRepository;
    private final RiderLocationService riderLocationService;
    private final EtaCalculator etaCalculator;
    private final long sseTimeoutMs;

    private record Subscription(SseEmitter emitter, Long riderId) {}

    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<Subscription>> emittersByOrder =
            new ConcurrentHashMap<>();

    public TrackingService(
            OrderAccessService orderAccessService,
            OrdersRepository ordersRepository,
            RiderOffersRepository riderOffersRepository,
            RiderLocationService riderLocationService,
            EtaCalculator etaCalculator,
            @Value("${app.tracking.sse-timeout-ms:300000}") long sseTimeoutMs) {
        this.orderAccessService = orderAccessService;
        this.ordersRepository = ordersRepository;
        this.riderOffersRepository = riderOffersRepository;
        this.riderLocationService = riderLocationService;
        this.etaCalculator = etaCalculator;
        this.sseTimeoutMs = sseTimeoutMs;
    }

    @Transactional(readOnly = true)
    public SseEmitter subscribe(Long orderId) {
        var viewer = orderAccessService.requireViewer(orderId);
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        Subscription subscription = new Subscription(emitter, viewer.riderId());
        emittersByOrder.compute(orderId, (id, current) -> {
            var list = current == null ? new CopyOnWriteArrayList<Subscription>() : current;
            list.add(subscription);
            return list;
        });

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        try {
            sendIfAuthorized(orderId, subscription, buildEvent(viewer.order()));
        } catch (RuntimeException ex) {
            cleanup.run();
            throw ex;
        }
        return emitter;
    }

    @Transactional(readOnly = true)
    public TrackingEvent getCurrentSnapshot(Long orderId) {
        Orders order = ordersRepository.findByIdWithDetails(orderId).orElse(null);
        if (order == null) {
            return null;
        }
        return buildEvent(order);
    }

    @Transactional(readOnly = true)
    public void publishOrderUpdate(Long orderId) {
        List<Subscription> emitters = emittersByOrder.get(orderId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        Orders order = ordersRepository.findByIdWithDetails(orderId).orElse(null);
        if (order == null) {
            return;
        }
        TrackingEvent event = buildEvent(order);
        for (Subscription subscription : emitters) {
            sendIfAuthorized(orderId, subscription, event);
        }
    }

    @Transactional(readOnly = true)
    public void publishRiderLocationUpdate(Long riderId) {
        if (emittersByOrder.isEmpty()) {
            return;
        }
        List<RiderOffers> activeOffers = riderOffersRepository.findAcceptedByRiderId(riderId);
        for (RiderOffers offer : activeOffers) {
            Long orderId = offer.getOrder().getId();
            if (emittersByOrder.containsKey(orderId)) {
                publishOrderUpdate(orderId);
            }
        }
    }

    private TrackingEvent buildEvent(Orders order) {
        Long riderId = null;
        Double riderLat = null;
        Double riderLng = null;
        Long etaSeconds = null;
        Integer etaMinutes = null;
        String etaSource = "UNAVAILABLE";

        Optional<RiderOffers> assignedOpt = riderOffersRepository.findAssignedByOrderId(order.getId());
        if ("DELIVERED".equals(order.getStatus())) {
            riderId = assignedOpt.map(offer -> offer.getRider().getId()).orElse(null);
            etaSeconds = 0L;
            etaMinutes = 0;
            etaSource = "DELIVERED";
        } else if ("CANCELLED".equals(order.getStatus())) {
            etaSource = "CANCELLED";
        } else if (assignedOpt.isPresent() && "ACCEPTED".equals(assignedOpt.get().getStatus())) {
            riderId = assignedOpt.get().getRider().getId();
            Optional<RiderLocationResponse> locOpt = riderLocationService.getLocation(
                    riderId, assignedOpt.get().getRider().getUser().getEmail());
            if (locOpt.isPresent() && locOpt.get().online()) {
                RiderLocationResponse loc = locOpt.get();
                riderLat = loc.latitude();
                riderLng = loc.longitude();

                String status = order.getStatus();
                if ("PICKED_UP".equals(status)) {
                    etaSeconds = etaCalculator.estimateSeconds(
                            riderLat, riderLng,
                            order.getDeliveryLatitude(), order.getDeliveryLongitude());
                    etaMinutes = (int) Math.ceil(etaSeconds / 60.0);
                    etaSource = "HAVERSINE_RIDER_TO_CUSTOMER";
                } else if ("READY".equals(status)) {
                    long toRestaurant = etaCalculator.estimateSeconds(
                            riderLat, riderLng,
                            order.getRestaurant().getLatitude(), order.getRestaurant().getLongitude());
                    long toCustomer = etaCalculator.estimateSeconds(
                            order.getRestaurant().getLatitude(), order.getRestaurant().getLongitude(),
                            order.getDeliveryLatitude(), order.getDeliveryLongitude());
                    etaSeconds = toRestaurant + toCustomer;
                    etaMinutes = (int) Math.ceil(etaSeconds / 60.0);
                    etaSource = "HAVERSINE_RIDER_TO_RESTAURANT_TO_CUSTOMER";
                }
            } else {
                etaSource = "RIDER_LOCATION_UNAVAILABLE";
            }
        }

        return new TrackingEvent(
                order.getId(),
                order.getStatus(),
                riderId,
                riderLat,
                riderLng,
                etaSeconds,
                etaMinutes,
                etaSource,
                OffsetDateTime.now());
    }

    private void sendIfAuthorized(Long orderId, Subscription subscription, TrackingEvent event) {
        SseEmitter emitter = subscription.emitter();
        Long riderId = subscription.riderId();
        if (riderId != null && ((event.riderId() != null && !riderId.equals(event.riderId()))
                || !orderAccessService.canRiderViewOrder(orderId, riderId))) {
            removeEmitter(orderId, emitter);
            emitter.complete();
            return;
        }
        try {
            emitter.send(SseEmitter.event()
                    .name("tracking")
                    .data(event));
        } catch (IOException | IllegalStateException ex) {
            log.debug("Removing disconnected SSE emitter for orderId={}", orderId);
            removeEmitter(orderId, emitter);
        }
    }

    private void removeEmitter(Long orderId, SseEmitter emitter) {
        emittersByOrder.computeIfPresent(orderId, (id, list) -> {
            list.removeIf(subscription -> subscription.emitter() == emitter);
            return list.isEmpty() ? null : list;
        });
    }
}
