package com.tomato.payment.service;

import com.tomato.common.exception.BusinessException;
import com.tomato.common.exception.ResourceNotFoundException;
import com.tomato.order.OrderStatus;
import com.tomato.order.Orders;
import com.tomato.order.OrdersRepository;
import com.tomato.order.service.OrderAccessService;
import com.tomato.payment.PaymentWebhookEvents;
import com.tomato.payment.PaymentWebhookEventsRepository;
import com.tomato.payment.Payments;
import com.tomato.payment.PaymentsRepository;
import com.tomato.payment.dto.PaymentResponse;
import com.tomato.payment.dto.WebhookAckResponse;
import com.tomato.tracking.service.TrackingService;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

@Service
public class PaymentService {

    private static final String HMAC_ALGO = "HmacSHA256";

    private final PaymentsRepository paymentsRepository;
    private final PaymentWebhookEventsRepository webhookEventsRepository;
    private final OrdersRepository ordersRepository;
    private final OrderAccessService orderAccessService;
    private final TrackingService trackingService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final String webhookSecret;
    private final long toleranceSeconds;

    public PaymentService(
            PaymentsRepository paymentsRepository,
            PaymentWebhookEventsRepository webhookEventsRepository,
            OrdersRepository ordersRepository,
            OrderAccessService orderAccessService,
            TrackingService trackingService,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager,
            @Value("${app.payment.webhook-secret:}") String webhookSecret,
            @Value("${app.payment.webhook-tolerance-seconds:300}") long toleranceSeconds) {
        this.paymentsRepository = paymentsRepository;
        this.webhookEventsRepository = webhookEventsRepository;
        this.ordersRepository = ordersRepository;
        this.orderAccessService = orderAccessService;
        this.trackingService = trackingService;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.webhookSecret = webhookSecret;
        this.toleranceSeconds = toleranceSeconds;
    }

    @Transactional(readOnly = true)
    public PaymentResponse getPaymentForOrder(Long orderId) {
        orderAccessService.requireViewerAccess(orderId);
        Payments payment = paymentsRepository.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found for order: " + orderId));
        return new PaymentResponse(payment.getOrderId(), payment.getAmount(), payment.getStatus());
    }

    public WebhookAckResponse processWebhook(byte[] rawBody, String signatureHeader) {
        if (webhookSecret == null || webhookSecret.isBlank()) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "Payment webhook secret is not configured");
        }
        verifySignature(rawBody, signatureHeader);

        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (Exception ex) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Malformed webhook JSON payload");
        }

        String eventId = textOrNull(root, "id");
        String eventType = textOrNull(root, "type");
        JsonNode dataNode = root.get("data");
        if (eventId == null || eventType == null || dataNode == null || dataNode.isNull()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Webhook payload missing id, type, or data");
        }
        if (eventId.length() > 255 || eventType.length() > 50) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Webhook id or type exceeds maximum length");
        }
        if (!dataNode.hasNonNull("order_id") || !dataNode.hasNonNull("amount")) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Webhook data missing order_id or amount");
        }

        if (!dataNode.get("order_id").isIntegralNumber() || !dataNode.get("order_id").canConvertToLong()
                || !dataNode.get("amount").isNumber()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Invalid payment order_id or amount");
        }
        Long orderId = dataNode.get("order_id").asLong();
        BigDecimal webhookAmount = dataNode.get("amount").decimalValue().setScale(2, RoundingMode.HALF_UP);

        WebhookAckResponse ack = transactionTemplate.execute(
                status -> applyWebhookInTransaction(eventId, eventType, orderId, webhookAmount));

        if (ack != null && !ack.duplicate()) {
            trackingService.publishOrderUpdate(orderId);
        }
        return ack;
    }

    private WebhookAckResponse applyWebhookInTransaction(
            String eventId,
            String eventType,
            Long orderId,
            BigDecimal webhookAmount) {

        Orders order = ordersRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found: " + orderId));

        BigDecimal expectedAmount = order.getTotal().setScale(2, RoundingMode.HALF_UP);
        if (expectedAmount.compareTo(webhookAmount) != 0) {
            throw new BusinessException(HttpStatus.BAD_REQUEST,
                    "Payment amount mismatch for order " + orderId);
        }

        Payments payment = paymentsRepository.findById(orderId).orElseGet(() -> {
            Payments p = new Payments();
            p.setOrder(order);
            p.setAmount(expectedAmount);
            p.setStatus("PENDING");
            return p;
        });

        if (webhookEventsRepository.insertIfAbsent(eventId, orderId, eventType) == 0) {
            PaymentWebhookEvents existing = webhookEventsRepository.findById(eventId).orElseThrow();
            if (!existing.getOrder().getId().equals(orderId) || !existing.getEventType().equals(eventType)) {
                throw new BusinessException(HttpStatus.CONFLICT, "Payment event ID already used for another event");
            }
            return new WebhookAckResponse(true, true, eventId, orderId, order.getStatus(), payment.getStatus());
        }

        if ("payment.succeeded".equals(eventType)) {
            payment.setStatus("SUCCEEDED");
            paymentsRepository.saveAndFlush(payment);

            // Auto-move PLACED -> ACCEPTED when payment succeeds.
            if (OrderStatus.PLACED.name().equals(order.getStatus())) {
                order.setStatus(OrderStatus.ACCEPTED.name());
                ordersRepository.saveAndFlush(order);
            }
        } else if ("payment.failed".equals(eventType)) {
            if (!"SUCCEEDED".equals(payment.getStatus())) {
                payment.setStatus("FAILED");
                paymentsRepository.saveAndFlush(payment);
            }
        } else {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Unsupported payment event type: " + eventType);
        }

        return new WebhookAckResponse(
                true,
                false,
                eventId,
                order.getId(),
                order.getStatus(),
                payment.getStatus());
    }

    private void verifySignature(byte[] rawBody, String signatureHeader) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "Missing X-Signature header");
        }

        String timestampStr = null;
        String providedSigHex = null;
        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                timestampStr = trimmed.substring(2).trim();
            } else if (trimmed.startsWith("v1=")) {
                providedSigHex = trimmed.substring(3).trim();
            }
        }

        if (timestampStr == null || providedSigHex == null) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "Invalid X-Signature header format");
        }

        long timestampSeconds;
        try {
            timestampSeconds = Long.parseLong(timestampStr);
        } catch (NumberFormatException ex) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "Invalid webhook timestamp");
        }

        long nowSeconds = Instant.now().getEpochSecond();
        if (Math.abs(nowSeconds - timestampSeconds) > toleranceSeconds) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "Webhook timestamp is outside allowed tolerance");
        }

        byte[] expectedBytes = computeHmacSha256(webhookSecret, timestampStr, rawBody);
        byte[] providedBytes;
        try {
            providedBytes = HexFormat.of().parseHex(providedSigHex.toLowerCase());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "Invalid webhook signature encoding");
        }

        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "Invalid webhook signature");
        }
    }

    public static byte[] computeHmacSha256(String secret, String timestampStr, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGO);
            SecretKeySpec keySpec = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGO);
            mac.init(keySpec);
            mac.update((timestampStr + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return mac.doFinal();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 signature", ex);
        }
    }

    private String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isString()) {
            return null;
        }
        String text = value.asString().trim();
        return text.isEmpty() ? null : text;
    }
}
