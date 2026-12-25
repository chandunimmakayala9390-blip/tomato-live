package com.tomato.dispatch.service;

import com.tomato.auth.Users;
import com.tomato.auth.security.AuthenticatedUserService;
import com.tomato.common.exception.BusinessException;
import com.tomato.common.exception.ResourceNotFoundException;
import com.tomato.dispatch.RiderOffers;
import com.tomato.dispatch.RiderOffersRepository;
import com.tomato.dispatch.dto.OfferActionResponse;
import com.tomato.dispatch.dto.RiderOfferItem;
import com.tomato.dispatch.dto.RiderOffersListResponse;
import com.tomato.dispatch.messaging.DispatchProducer;
import com.tomato.location.RiderLocationService;
import com.tomato.location.dto.NearbyRider;
import com.tomato.order.Orders;
import com.tomato.order.OrdersRepository;
import com.tomato.rider.Riders;
import com.tomato.rider.RidersRepository;
import com.tomato.tracking.service.TrackingService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final OrdersRepository ordersRepository;
    private final RidersRepository ridersRepository;
    private final RiderOffersRepository riderOffersRepository;
    private final RiderLocationService riderLocationService;
    private final DispatchProducer dispatchProducer;
    private final TrackingService trackingService;
    private final AuthenticatedUserService authenticatedUserService;
    private final TransactionTemplate transactionTemplate;

    private final double searchRadiusKm;
    private final long offerTtlSeconds;
    private final int maxRetries;

    public DispatchService(
            OrdersRepository ordersRepository,
            RidersRepository ridersRepository,
            RiderOffersRepository riderOffersRepository,
            RiderLocationService riderLocationService,
            DispatchProducer dispatchProducer,
            TrackingService trackingService,
            AuthenticatedUserService authenticatedUserService,
            PlatformTransactionManager transactionManager,
            @Value("${app.dispatch.radius-km:5.0}") double searchRadiusKm,
            @Value("${app.dispatch.offer-ttl-seconds:30}") long offerTtlSeconds,
            @Value("${app.dispatch.max-retries:6}") int maxRetries) {
        this.ordersRepository = ordersRepository;
        this.ridersRepository = ridersRepository;
        this.riderOffersRepository = riderOffersRepository;
        this.riderLocationService = riderLocationService;
        this.dispatchProducer = dispatchProducer;
        this.trackingService = trackingService;
        this.authenticatedUserService = authenticatedUserService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.searchRadiusKm = searchRadiusKm;
        this.offerTtlSeconds = offerTtlSeconds;
        this.maxRetries = maxRetries;
    }

    /**
     * Asynchronous dispatch worker entrypoint (invoked by RabbitMQ consumer).
     * Idempotent and concurrency-safe: uses row locking + partial unique DB indexes.
     */
    public void dispatchOrder(Long orderId, int attempt) {
        try {
            DispatchResult result = transactionTemplate.execute(status -> doDispatchInTransaction(orderId, attempt));
            if (result != null && result.retryNextAttempt != null) {
                dispatchProducer.scheduleRetry(orderId, result.retryNextAttempt);
            }
        } catch (DataIntegrityViolationException ex) {
            // Partial unique index uq_one_pending_offer_per_order or uq_one_assignment_per_order prevented duplicate.
            log.debug("Concurrent dispatch safely ignored by DB constraint for orderId={}", orderId);
        }
    }

    private DispatchResult doDispatchInTransaction(Long orderId, int attempt) {
        Orders order = ordersRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null) {
            return DispatchResult.done();
        }
        if (!"READY".equals(order.getStatus())) {
            return DispatchResult.done();
        }
        if (riderOffersRepository.findAssignedByOrderId(orderId).isPresent()) {
            return DispatchResult.done();
        }

        OffsetDateTime now = OffsetDateTime.now();
        Optional<RiderOffers> pendingOpt = riderOffersRepository.findPendingByOrderId(orderId);
        if (pendingOpt.isPresent()) {
            RiderOffers existing = pendingOpt.get();
            if (existing.getExpiresAt().isAfter(now)) {
                // Already has a live PENDING offer (duplicate message safety).
                return DispatchResult.done();
            }
            existing.setStatus("EXPIRED");
            riderOffersRepository.saveAndFlush(existing);
        }

        double restaurantLat = order.getRestaurant().getLatitude();
        double restaurantLng = order.getRestaurant().getLongitude();

        List<NearbyRider> nearbyOnline = riderLocationService.findNearbyOnlineRiders(
                restaurantLat, restaurantLng, searchRadiusKm, order.getRestaurant().getUser().getEmail());

        Set<Long> excludedRiderIds = new HashSet<>(riderOffersRepository.findExcludedRiderIdsForOrder(orderId));

        for (NearbyRider candidate : nearbyOnline) {
            if (excludedRiderIds.contains(candidate.riderId())) {
                continue;
            }
            Riders rider = ridersRepository.findById(candidate.riderId()).orElse(null);
            if (rider == null) {
                continue;
            }
            long activeCount = riderOffersRepository.countActiveDeliveriesByRiderId(rider.getId());
            if (activeCount >= rider.getCapacity()) {
                continue;
            }

            RiderOffers offer = new RiderOffers();
            offer.setOrder(order);
            offer.setRider(rider);
            offer.setStatus("PENDING");
            offer.setExpiresAt(now.plusSeconds(offerTtlSeconds));
            riderOffersRepository.saveAndFlush(offer);

            log.info("Created offerId={} for orderId={} -> riderId={} (dist={} km, ttl={}s)",
                    offer.getOfferId(), orderId, rider.getId(),
                    String.format("%.2f", candidate.distanceKm()), offerTtlSeconds);
            return DispatchResult.done();
        }

        if (attempt < maxRetries) {
            log.debug("No eligible rider found for orderId={}, scheduling retry attempt={}",
                    orderId, attempt + 1);
            return DispatchResult.retry(attempt + 1);
        }

        log.warn("Exhausted dispatch retries ({}) for orderId={} with no available rider", maxRetries, orderId);
        return DispatchResult.done();
    }

    /**
     * Lists active (unexpired) PENDING offers for the authenticated rider.
     */
    @Transactional(readOnly = true)
    public RiderOffersListResponse getPendingOffersForRider(Long pathRiderId) {
        Riders rider = requireOwnedRider(pathRiderId);
        List<RiderOffers> pending = riderOffersRepository.findActivePendingByRiderId(
                rider.getId(), OffsetDateTime.now());
        List<RiderOfferItem> items = pending.stream()
                .map(ro -> new RiderOfferItem(ro.getOfferId(), ro.getOrder().getId()))
                .toList();
        return new RiderOffersListResponse(items);
    }

    /**
     * Concurrency-safe offer acceptance.
     * Deterministic lock order: Riders -> Orders -> RiderOffers.
     * Backed by PostgreSQL partial unique index uq_one_assignment_per_order.
     */
    public OfferActionResponse acceptOffer(Long pathRiderId, Long offerId) {
        Riders authenticatedRider = requireOwnedRider(pathRiderId);

        OfferAcceptOutcome outcome = transactionTemplate.execute(
                status -> doAcceptInTransaction(authenticatedRider.getId(), offerId));

        if (outcome == null) {
            throw new BusinessException(HttpStatus.CONFLICT, "Unable to accept offer");
        }
        if (outcome.expiredRedispatchOrderId != null) {
            dispatchProducer.enqueueDispatch(outcome.expiredRedispatchOrderId, 0);
            throw new BusinessException(HttpStatus.CONFLICT, "Offer has expired");
        }
        if (outcome.errorStatus != null) {
            throw new BusinessException(outcome.errorStatus, outcome.errorMessage);
        }

        trackingService.publishOrderUpdate(outcome.response.orderId());
        return outcome.response;
    }

    private OfferAcceptOutcome doAcceptInTransaction(Long riderId, Long offerId) {
        RiderOffersRepository.OfferIds lookup = riderOffersRepository.findOfferIds(offerId)
                .orElseThrow(() -> new ResourceNotFoundException("Offer not found: " + offerId));

        if (!lookup.getRiderId().equals(riderId)) {
            return OfferAcceptOutcome.error(HttpStatus.FORBIDDEN, "This offer does not belong to you");
        }

        Long orderId = lookup.getOrderId();

        // Deterministic lock ordering to avoid deadlocks under heavy concurrency.
        Riders lockedRider = ridersRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> new ResourceNotFoundException("Rider not found: " + riderId));
        Orders lockedOrder = ordersRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found: " + orderId));
        RiderOffers lockedOffer = riderOffersRepository.findByOfferIdForUpdate(offerId)
                .orElseThrow(() -> new ResourceNotFoundException("Offer not found: " + offerId));

        if (!"PENDING".equals(lockedOffer.getStatus())) {
            return OfferAcceptOutcome.error(HttpStatus.CONFLICT,
                    "Offer is no longer pending (current status: " + lockedOffer.getStatus() + ")");
        }

        OffsetDateTime now = OffsetDateTime.now();
        if (!lockedOffer.getExpiresAt().isAfter(now)) {
            lockedOffer.setStatus("EXPIRED");
            riderOffersRepository.saveAndFlush(lockedOffer);
            return OfferAcceptOutcome.expired(orderId);
        }

        if (!"READY".equals(lockedOrder.getStatus())) {
            lockedOffer.setStatus("CANCELLED");
            riderOffersRepository.saveAndFlush(lockedOffer);
            return OfferAcceptOutcome.error(HttpStatus.CONFLICT,
                    "Order is not ready for pickup (current status: " + lockedOrder.getStatus() + ")");
        }

        if (riderOffersRepository.findAssignedByOrderId(orderId).isPresent()) {
            return OfferAcceptOutcome.error(HttpStatus.CONFLICT, "Order is already assigned to another rider");
        }

        long activeDeliveries = riderOffersRepository.countActiveDeliveriesByRiderId(lockedRider.getId());
        if (activeDeliveries >= lockedRider.getCapacity()) {
            return OfferAcceptOutcome.error(HttpStatus.CONFLICT,
                    "Rider has reached maximum delivery capacity (" + lockedRider.getCapacity() + ")");
        }

        lockedOffer.setStatus("ACCEPTED");
        try {
            riderOffersRepository.saveAndFlush(lockedOffer);
        } catch (DataIntegrityViolationException ex) {
            return OfferAcceptOutcome.error(HttpStatus.CONFLICT, "Order was already accepted by another rider");
        }

        OfferActionResponse response = new OfferActionResponse(
                lockedOffer.getOfferId(),
                lockedOrder.getId(),
                lockedRider.getId(),
                "ACCEPTED");
        return OfferAcceptOutcome.success(response);
    }

    /**
     * Allows a rider to explicitly reject a PENDING offer and triggers re-dispatch.
     */
    @Transactional
    public OfferActionResponse rejectOffer(Long pathRiderId, Long offerId) {
        Riders authenticatedRider = requireOwnedRider(pathRiderId);

        RiderOffers offer = riderOffersRepository.findByOfferIdForUpdate(offerId)
                .orElseThrow(() -> new ResourceNotFoundException("Offer not found: " + offerId));

        if (!offer.getRider().getId().equals(authenticatedRider.getId())) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "This offer does not belong to you");
        }
        if (!"PENDING".equals(offer.getStatus()) || !offer.getExpiresAt().isAfter(OffsetDateTime.now())) {
            throw new BusinessException(HttpStatus.CONFLICT, "Only PENDING offers can be rejected");
        }

        offer.setStatus("REJECTED");
        riderOffersRepository.save(offer);

        Long orderId = offer.getOrder().getId();
        runAfterCommit(() -> dispatchProducer.enqueueDispatch(orderId, 0));

        return new OfferActionResponse(offer.getOfferId(), orderId, authenticatedRider.getId(), "REJECTED");
    }

    /**
     * Periodically expires stale PENDING offers and re-enqueues dispatch via RabbitMQ.
     */
    @Scheduled(fixedDelayString = "${app.dispatch.expiry-scan-ms:3000}")
    public void expireStaleOffers() {
        List<RiderOffers> expired;
        try {
            expired = riderOffersRepository.findExpiredPendingOffers(OffsetDateTime.now());
        } catch (Exception ex) {
            log.debug("Skipping expired offer scan: {}", ex.getMessage());
            return;
        }
        for (RiderOffers candidate : expired) {
            try {
                Long redispatchOrderId = transactionTemplate.execute(status -> {
                    Orders order = ordersRepository.findByIdForUpdate(candidate.getOrder().getId()).orElse(null);
                    RiderOffers offer = riderOffersRepository.findByOfferIdForUpdate(candidate.getOfferId()).orElse(null);
                    if (order == null || offer == null || !"PENDING".equals(offer.getStatus())) {
                        return null;
                    }
                    if (offer.getExpiresAt().isAfter(OffsetDateTime.now())) {
                        return null;
                    }
                    offer.setStatus("EXPIRED");
                    riderOffersRepository.saveAndFlush(offer);
                    return "READY".equals(order.getStatus()) ? order.getId() : null;
                });
                if (redispatchOrderId != null) {
                    dispatchProducer.enqueueDispatch(redispatchOrderId, 0);
                }
            } catch (Exception ex) {
                log.warn("Failed expiring offerId={}: {}", candidate.getOfferId(), ex.getMessage());
            }
        }
    }

    public Riders requireOwnedRider(Long pathRiderId) {
        Users user = authenticatedUserService.getCurrentUser();
        Riders rider = ridersRepository.findByUserId(user.getId())
                .orElseThrow(() -> new BusinessException(HttpStatus.FORBIDDEN, "Rider profile not found"));
        if (!rider.getId().equals(pathRiderId)) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "You cannot access another rider's resources");
        }
        return rider;
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private record DispatchResult(Integer retryNextAttempt) {
        static DispatchResult done() {
            return new DispatchResult(null);
        }

        static DispatchResult retry(int nextAttempt) {
            return new DispatchResult(nextAttempt);
        }
    }

    private record OfferAcceptOutcome(
            OfferActionResponse response,
            Long expiredRedispatchOrderId,
            HttpStatus errorStatus,
            String errorMessage) {

        static OfferAcceptOutcome success(OfferActionResponse response) {
            return new OfferAcceptOutcome(response, null, null, null);
        }

        static OfferAcceptOutcome expired(Long orderId) {
            return new OfferAcceptOutcome(null, orderId, null, null);
        }

        static OfferAcceptOutcome error(HttpStatus status, String message) {
            return new OfferAcceptOutcome(null, null, status, message);
        }
    }
}
