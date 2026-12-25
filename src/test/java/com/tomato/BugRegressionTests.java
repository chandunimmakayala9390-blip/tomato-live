package com.tomato;

import com.tomato.dispatch.RiderOffers;
import com.tomato.dispatch.RiderOffersRepository;
import com.tomato.location.RiderLocationService;
import com.tomato.order.Orders;
import com.tomato.order.OrdersRepository;
import com.tomato.order.dto.CreateOrderRequest;
import com.tomato.order.service.OrderAccessService;
import com.tomato.rider.Riders;
import com.tomato.tracking.service.TrackingService;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BugRegressionTests {
    private final OrdersRepository orders = mock(OrdersRepository.class);
    private final RiderOffersRepository offers = mock(RiderOffersRepository.class);
    private final RiderLocationService locations = mock(RiderLocationService.class);
    private final OrderAccessService access = mock(OrderAccessService.class);
    private final TrackingService tracking = new TrackingService(access, orders, offers, locations, null, 10000);
    private final Orders order = new Orders();
    private final RiderOffers offer = new RiderOffers();

    BugRegressionTests() {
        order.setId(1L);
        Riders rider = new Riders();
        rider.setId(2L);
        offer.setRider(rider);
        when(orders.findByIdWithDetails(1L)).thenReturn(Optional.of(order));
    }

    @Test
    void deliveredSnapshotNeverReadsLiveLocation() {
        order.setStatus("DELIVERED");
        offer.setStatus("COMPLETED");
        when(offers.findAssignedByOrderId(1L)).thenReturn(Optional.of(offer));
        var snapshot = tracking.getCurrentSnapshot(1L);
        assertNull(snapshot.riderLatitude());
        assertNull(snapshot.riderLongitude());
        assertEquals(0L, snapshot.etaSeconds());
        assertEquals(2L, snapshot.riderId());
        verifyNoInteractions(locations);
    }

    @Test
    void pendingAccessExpiresBeforeScheduledCleanup() {
        var service = new OrderAccessService(orders, offers, null);
        when(offers.findPendingByOrderId(1L)).thenReturn(Optional.of(offer));
        offer.setExpiresAt(OffsetDateTime.now().plusMinutes(1));
        assertTrue(service.canRiderViewOrder(1L, 2L));
        offer.setExpiresAt(OffsetDateTime.now().minusSeconds(1));
        assertFalse(service.canRiderViewOrder(1L, 2L));
    }

    @Test
    void revokedSubscriptionIsRemovedBeforeNextBroadcast() {
        order.setStatus("READY");
        when(access.requireViewer(1L)).thenReturn(new OrderAccessService.Viewer(order, 2L));
        when(access.canRiderViewOrder(1L, 2L)).thenReturn(true, false);
        tracking.subscribe(1L);
        tracking.publishOrderUpdate(1L);
        tracking.publishOrderUpdate(1L);
        verify(access, times(2)).canRiderViewOrder(1L, 2L);
        verify(orders, times(1)).findByIdWithDetails(1L);
    }

    @Test
    void nullOrderItemsFailValidation() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var request = new CreateOrderRequest(1L, "Street", 10.0, 20.0, Collections.singletonList(null));
            assertFalse(factory.getValidator().validate(request).isEmpty());
        }
    }
}
