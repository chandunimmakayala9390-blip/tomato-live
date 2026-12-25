package com.tomato.order.service;

import com.tomato.auth.Users;
import com.tomato.auth.security.AuthenticatedUserService;
import com.tomato.common.exception.BusinessException;
import com.tomato.common.exception.ResourceNotFoundException;
import com.tomato.dispatch.RiderOffersRepository;
import com.tomato.order.Orders;
import com.tomato.order.OrdersRepository;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;

@Service
public class OrderAccessService {

    private static final List<String> RIDER_VISIBLE_OFFER_STATUSES = List.of("ACCEPTED", "COMPLETED");

    private final OrdersRepository ordersRepository;
    private final RiderOffersRepository riderOffersRepository;
    private final AuthenticatedUserService authenticatedUserService;

    public OrderAccessService(
            OrdersRepository ordersRepository,
            RiderOffersRepository riderOffersRepository,
            AuthenticatedUserService authenticatedUserService) {
        this.ordersRepository = ordersRepository;
        this.riderOffersRepository = riderOffersRepository;
        this.authenticatedUserService = authenticatedUserService;
    }

    /**
     * Loads an order with customer/restaurant/user details and verifies that
     * the currently authenticated user is allowed to view it.
     */
    public Orders requireViewerAccess(Long orderId) {
        return requireViewer(orderId).order();
    }

    public record Viewer(Orders order, Long riderId) {}

    public Viewer requireViewer(Long orderId) {
        Users user = authenticatedUserService.getCurrentUser();
        Orders order = ordersRepository.findByIdWithDetails(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found: " + orderId));

        String role = user.getRole();
        if ("ADMIN".equals(role)) {
            return new Viewer(order, null);
        }
        if ("CUSTOMER".equals(role) && order.getCustomer().getUser().getId().equals(user.getId())) {
            return new Viewer(order, null);
        }
        if ("RESTAURANT".equals(role) && order.getRestaurant().getUser().getId().equals(user.getId())) {
            return new Viewer(order, null);
        }
        if ("RIDER".equals(role)) {
            return riderOffersRepository.findAssignedByOrderId(orderId)
                    .or(() -> riderOffersRepository.findPendingByOrderId(orderId)
                            .filter(offer -> offer.getExpiresAt().isAfter(OffsetDateTime.now())))
                    .filter(offer -> offer.getRider().getUser().getId().equals(user.getId()))
                    .map(offer -> new Viewer(order, offer.getRider().getId()))
                    .orElseThrow(() -> new BusinessException(HttpStatus.FORBIDDEN, "You do not have access to this order"));
        }

        throw new BusinessException(HttpStatus.FORBIDDEN, "You do not have access to this order");
    }

    public boolean canRiderViewOrder(Long orderId, Long riderId) {
        return riderOffersRepository.existsByOrderIdAndRiderIdAndStatusIn(
                orderId, riderId, RIDER_VISIBLE_OFFER_STATUSES)
                || riderOffersRepository.findPendingByOrderId(orderId)
                        .filter(offer -> offer.getExpiresAt().isAfter(OffsetDateTime.now()))
                        .map(offer -> offer.getRider().getId().equals(riderId))
                        .orElse(false);
    }
}
