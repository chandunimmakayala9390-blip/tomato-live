package com.tomato.order.service;

import com.tomato.auth.Users;
import com.tomato.auth.security.AuthenticatedUserService;
import com.tomato.common.exception.BusinessException;
import com.tomato.common.exception.ResourceNotFoundException;
import com.tomato.customer.Customers;
import com.tomato.customer.CustomersRepository;
import com.tomato.dispatch.RiderOffers;
import com.tomato.dispatch.RiderOffersRepository;
import com.tomato.dispatch.messaging.DispatchProducer;
import com.tomato.order.OrderItems;
import com.tomato.order.OrderItemsRepository;
import com.tomato.order.OrderStatus;
import com.tomato.order.Orders;
import com.tomato.order.OrdersRepository;
import com.tomato.order.dto.CreateOrderRequest;
import com.tomato.order.dto.OrderItemRequest;
import com.tomato.order.dto.OrderItemResponse;
import com.tomato.order.dto.OrderResponse;
import com.tomato.order.dto.UpdateOrderStatusRequest;
import com.tomato.payment.Payments;
import com.tomato.payment.PaymentsRepository;
import com.tomato.restaurant.Restaurants;
import com.tomato.restaurant.RestaurantsRepository;
import com.tomato.tracking.service.TrackingService;

import jakarta.persistence.EntityManager;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

@Service
public class OrderService {

    private final OrdersRepository ordersRepository;
    private final OrderItemsRepository orderItemsRepository;
    private final CustomersRepository customersRepository;
    private final RestaurantsRepository restaurantsRepository;
    private final PaymentsRepository paymentsRepository;
    private final RiderOffersRepository riderOffersRepository;
    private final OrderAccessService orderAccessService;
    private final AuthenticatedUserService authenticatedUserService;
    private final DispatchProducer dispatchProducer;
    private final TrackingService trackingService;
    private final EntityManager entityManager;
    private final TransactionTemplate transactionTemplate;

    public OrderService(
            OrdersRepository ordersRepository,
            OrderItemsRepository orderItemsRepository,
            CustomersRepository customersRepository,
            RestaurantsRepository restaurantsRepository,
            PaymentsRepository paymentsRepository,
            RiderOffersRepository riderOffersRepository,
            OrderAccessService orderAccessService,
            AuthenticatedUserService authenticatedUserService,
            DispatchProducer dispatchProducer,
            TrackingService trackingService,
            EntityManager entityManager,
            PlatformTransactionManager transactionManager) {
        this.ordersRepository = ordersRepository;
        this.orderItemsRepository = orderItemsRepository;
        this.customersRepository = customersRepository;
        this.restaurantsRepository = restaurantsRepository;
        this.paymentsRepository = paymentsRepository;
        this.riderOffersRepository = riderOffersRepository;
        this.orderAccessService = orderAccessService;
        this.authenticatedUserService = authenticatedUserService;
        this.dispatchProducer = dispatchProducer;
        this.trackingService = trackingService;
        this.entityManager = entityManager;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public CreateOrderResult createOrder(CreateOrderRequest request, String rawIdempotencyKey) {
        if (rawIdempotencyKey == null || rawIdempotencyKey.isBlank()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Idempotency-Key header is required");
        }
        String idempotencyKey = rawIdempotencyKey.trim();
        if (idempotencyKey.length() > 255) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Idempotency-Key cannot exceed 255 characters");
        }

        Users user = authenticatedUserService.getCurrentUser();
        if (!"CUSTOMER".equals(user.getRole())) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "Only customers can place orders");
        }

        Customers customer = customersRepository.findByUserId(user.getId())
                .orElseThrow(() -> new BusinessException(HttpStatus.BAD_REQUEST, "Customer profile not found"));

        String requestHash = computeRequestHash(request);
        BigDecimal total = calculateTotal(request.items());

        // Fast idempotency check before insert.
        Optional<Orders> existing = ordersRepository.findByCustomerIdAndIdempotencyKey(customer.getId(), idempotencyKey);
        if (existing.isPresent()) {
            return resolveExistingIdempotentOrder(existing.get(), requestHash);
        }

        try {
            OrderResponse created = transactionTemplate.execute(
                    status -> insertNewOrder(customer, request, idempotencyKey, requestHash, total));
            return new CreateOrderResult(created, false);
        } catch (DataIntegrityViolationException ex) {
            // Concurrent request inserted the same (customer_id, idempotency_key) first.
            // Query in a fresh transaction so PostgreSQL's aborted TX does not interfere.
            OrderResponse replayed = transactionTemplate.execute(status -> {
                Orders concurrent = ordersRepository
                        .findByCustomerIdAndIdempotencyKey(customer.getId(), idempotencyKey)
                        .orElseThrow(() -> ex);
                if (!concurrent.getRequestHash().equals(requestHash)) {
                    throw new BusinessException(HttpStatus.CONFLICT,
                            "Idempotency-Key has already been used with a different request payload");
                }
                return toResponse(concurrent);
            });
            return new CreateOrderResult(replayed, true);
        }
    }

    private CreateOrderResult resolveExistingIdempotentOrder(Orders existing, String requestHash) {
        if (!existing.getRequestHash().equals(requestHash)) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    "Idempotency-Key has already been used with a different request payload");
        }
        OrderResponse response = transactionTemplate.execute(status -> {
            Orders reloaded = ordersRepository.findByIdWithDetails(existing.getId()).orElse(existing);
            return toResponse(reloaded);
        });
        return new CreateOrderResult(response, true);
    }

    private OrderResponse insertNewOrder(
            Customers customer,
            CreateOrderRequest request,
            String idempotencyKey,
            String requestHash,
            BigDecimal total) {

        Restaurants restaurant = restaurantsRepository.findById(request.restaurantId())
                .orElseThrow(() -> new ResourceNotFoundException("Restaurant not found: " + request.restaurantId()));

        Orders order = new Orders();
        order.setCustomer(customer);
        order.setRestaurant(restaurant);
        order.setStatus(OrderStatus.PLACED.name());
        order.setTotal(total);
        order.setDeliveryAddress(request.deliveryAddress().trim());
        order.setDeliveryLatitude(request.deliveryLatitude());
        order.setDeliveryLongitude(request.deliveryLongitude());
        order.setIdempotencyKey(idempotencyKey);
        order.setRequestHash(requestHash);

        Orders savedOrder = ordersRepository.saveAndFlush(order);
        entityManager.refresh(savedOrder);

        List<OrderItems> savedItems = new ArrayList<>(request.items().size());
        for (OrderItemRequest itemReq : request.items()) {
            OrderItems item = new OrderItems();
            item.setOrder(savedOrder);
            item.setItemName(itemReq.itemName().trim());
            item.setQuantity(itemReq.quantity());
            item.setUnitPrice(itemReq.unitPrice().setScale(2, RoundingMode.HALF_UP));
            savedItems.add(item);
        }
        orderItemsRepository.saveAll(savedItems);

        Payments payment = new Payments();
        payment.setOrder(savedOrder);
        payment.setAmount(total);
        payment.setStatus("PENDING");
        paymentsRepository.save(payment);

        Orders fullOrder = ordersRepository.findByIdWithDetails(savedOrder.getId()).orElse(savedOrder);
        return toResponse(fullOrder, savedItems, payment.getStatus(), null);
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(Long orderId) {
        Orders order = orderAccessService.requireViewerAccess(orderId);
        return toResponse(order);
    }

    @Transactional
    public OrderResponse updateOrderStatus(Long orderId, UpdateOrderStatusRequest request) {
        OrderStatus targetStatus;
        try {
            targetStatus = OrderStatus.fromString(request.status());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Invalid order status: " + request.status());
        }

        Users user = authenticatedUserService.getCurrentUser();
        Orders order = ordersRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found: " + orderId));

        OrderStatus currentStatus = OrderStatus.fromString(order.getStatus());
        // Always authorize resource ownership BEFORE revealing whether a state transition is valid.
        authorizeStatusTransition(user, order, currentStatus, targetStatus);

        if (!currentStatus.canTransitionTo(targetStatus)) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    "Illegal status transition from " + currentStatus + " to " + targetStatus);
        }

        if (targetStatus == OrderStatus.ACCEPTED) {
            Payments payment = paymentsRepository.findById(orderId).orElse(null);
            if (payment == null || !"SUCCEEDED".equals(payment.getStatus())) {
                throw new BusinessException(HttpStatus.CONFLICT,
                        "Order cannot be accepted before payment succeeds");
            }
        }

        order.setStatus(targetStatus.name());
        ordersRepository.saveAndFlush(order);

        if (targetStatus == OrderStatus.READY) {
            // Publish dispatch job ONLY after the READY status commits to PostgreSQL.
            runAfterCommit(() -> dispatchProducer.enqueueDispatch(orderId, 0));
        } else if (targetStatus == OrderStatus.DELIVERED) {
            riderOffersRepository.findAssignedByOrderId(orderId).ifPresent(offer -> {
                if ("ACCEPTED".equals(offer.getStatus())) {
                    offer.setStatus("COMPLETED");
                    riderOffersRepository.save(offer);
                }
            });
        } else if (targetStatus == OrderStatus.CANCELLED) {
            List<RiderOffers> openOffers = riderOffersRepository.findOpenOffersByOrderId(orderId);
            for (RiderOffers offer : openOffers) {
                offer.setStatus("CANCELLED");
            }
            riderOffersRepository.saveAll(openOffers);
        }

        runAfterCommit(() -> trackingService.publishOrderUpdate(orderId));
        return toResponse(order);
    }

    private void authorizeStatusTransition(
            Users user,
            Orders order,
            OrderStatus current,
            OrderStatus target) {

        String role = user.getRole();
        if ("ADMIN".equals(role)) {
            return;
        }

        boolean isCustomerOwner = "CUSTOMER".equals(role)
                && order.getCustomer().getUser().getId().equals(user.getId());
        boolean isRestaurantOwner = "RESTAURANT".equals(role)
                && order.getRestaurant().getUser().getId().equals(user.getId());
        boolean isAssignedRider = "RIDER".equals(role)
                && riderOffersRepository.findAssignedByOrderId(order.getId())
                        .map(ro -> ro.getRider().getUser().getId().equals(user.getId()))
                        .orElse(false);

        switch (target) {
            case ACCEPTED, READY -> {
                if (!isRestaurantOwner) {
                    throw new BusinessException(HttpStatus.FORBIDDEN,
                            "Only the restaurant owning this order can mark it " + target);
                }
            }
            case PICKED_UP, DELIVERED -> {
                if (!isAssignedRider) {
                    throw new BusinessException(HttpStatus.FORBIDDEN,
                            "Only the assigned rider can mark this order " + target);
                }
            }
            case CANCELLED -> {
                if (isCustomerOwner && (current == OrderStatus.PLACED || current == OrderStatus.ACCEPTED)) {
                    return;
                }
                if (isRestaurantOwner && (current == OrderStatus.PLACED
                        || current == OrderStatus.ACCEPTED
                        || current == OrderStatus.READY)) {
                    return;
                }
                throw new BusinessException(HttpStatus.FORBIDDEN,
                        "You are not allowed to cancel this order in status " + current);
            }
            case PLACED -> throw new BusinessException(HttpStatus.CONFLICT, "Cannot transition back to PLACED");
        }
    }

    private BigDecimal calculateTotal(List<OrderItemRequest> items) {
        BigDecimal total = BigDecimal.ZERO;
        for (OrderItemRequest item : items) {
            BigDecimal lineTotal = item.unitPrice()
                    .setScale(2, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(item.quantity()));
            total = total.add(lineTotal);
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    private String computeRequestHash(CreateOrderRequest request) {
        StringBuilder sb = new StringBuilder();
        sb.append(request.restaurantId()).append('|')
                .append(request.deliveryAddress().trim()).append('|')
                .append(request.deliveryLatitude()).append('|')
                .append(request.deliveryLongitude()).append('|');
        for (OrderItemRequest item : request.items()) {
            sb.append(item.itemName().trim()).append(':')
                    .append(item.quantity()).append(':')
                    .append(item.unitPrice().setScale(2, RoundingMode.HALF_UP).toPlainString())
                    .append(';');
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm not available", ex);
        }
    }

    private OrderResponse toResponse(Orders order) {
        List<OrderItems> items = orderItemsRepository.findByOrderId(order.getId());
        String paymentStatus = paymentsRepository.findById(order.getId())
                .map(payment -> payment.getStatus())
                .orElse(null);
        Long assignedRiderId = riderOffersRepository.findAssignedByOrderId(order.getId())
                .map(ro -> ro.getRider().getId())
                .orElse(null);
        return toResponse(order, items, paymentStatus, assignedRiderId);
    }

    private OrderResponse toResponse(
            Orders order,
            List<OrderItems> items,
            String paymentStatus,
            Long assignedRiderId) {

        List<OrderItemResponse> itemResponses = items.stream()
                .map(i -> new OrderItemResponse(i.getId(), i.getItemName(), i.getQuantity(), i.getUnitPrice()))
                .toList();

        return new OrderResponse(
                order.getId(),
                order.getStatus(),
                order.getTotal(),
                order.getCustomer().getId(),
                order.getRestaurant().getId(),
                order.getDeliveryAddress(),
                order.getDeliveryLatitude(),
                order.getDeliveryLongitude(),
                assignedRiderId,
                paymentStatus,
                order.getCreatedAt(),
                itemResponses);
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

    public record CreateOrderResult(OrderResponse response, boolean replayed) {
    }
}
