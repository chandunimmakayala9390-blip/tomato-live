package com.tomato.payment.controller;

import com.tomato.payment.dto.PaymentResponse;
import com.tomato.payment.dto.WebhookAckResponse;
import com.tomato.payment.service.PaymentService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "Payment status and HMAC-signed webhook processing")
public class PaymentController {

    private final PaymentService paymentService;

    public PaymentController(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @PostMapping("/webhook")
    @SecurityRequirements
    @Operation(summary = "Process a signed payment provider webhook",
            description = "Verifies X-Signature: t=<unix_seconds>,v1=<hex HMAC-SHA256> over exact raw bytes of "
                    + "'<timestamp>.<raw_body>'. Handles payment.succeeded (moves PLACED -> ACCEPTED) and "
                    + "payment.failed idempotently using payment_webhook_events.provider_event_id.")
    public ResponseEntity<WebhookAckResponse> handleWebhook(
            @Parameter(description = "Signature header formatted as t=<unix_seconds>,v1=<hex>", required = true)
            @RequestHeader(value = "X-Signature", required = false) String signatureHeader,
            @RequestBody byte[] rawBody) {
        return ResponseEntity.ok(paymentService.processWebhook(rawBody, signatureHeader));
    }

    @GetMapping("/orders/{orderId}")
    @Operation(summary = "Get payment status for an order (requires viewer access)")
    public ResponseEntity<PaymentResponse> getPayment(@PathVariable Long orderId) {
        return ResponseEntity.ok(paymentService.getPaymentForOrder(orderId));
    }
}
