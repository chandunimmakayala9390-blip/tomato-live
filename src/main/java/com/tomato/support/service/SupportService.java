package com.tomato.support.service;

import com.tomato.auth.Users;
import com.tomato.auth.security.AuthenticatedUserService;
import com.tomato.common.exception.BusinessException;
import com.tomato.common.exception.ResourceNotFoundException;
import com.tomato.customer.Customers;
import com.tomato.customer.CustomersRepository;
import com.tomato.order.Orders;
import com.tomato.order.OrdersRepository;
import com.tomato.payment.PaymentsRepository;
import com.tomato.support.dto.SupportAskRequest;
import com.tomato.support.dto.SupportAskResponse;
import com.tomato.tracking.dto.TrackingEvent;
import com.tomato.tracking.service.TrackingService;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.ResourceAccessException;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Grounded AI support backed by Google Gemini API function/tool calling.
 * Every tool is strictly scoped to the authenticated customer's own orders.
 */
@Service
public class SupportService {

    private static final int MAX_TOOL_TURNS = 4;

    private final AuthenticatedUserService authenticatedUserService;
    private final CustomersRepository customersRepository;
    private final OrdersRepository ordersRepository;
    private final PaymentsRepository paymentsRepository;
    private final TrackingService trackingService;
    private final DelayClassifier delayClassifier;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final String geminiApiKey;
    private final String geminiModel;

    public SupportService(
            AuthenticatedUserService authenticatedUserService,
            CustomersRepository customersRepository,
            OrdersRepository ordersRepository,
            PaymentsRepository paymentsRepository,
            TrackingService trackingService,
            DelayClassifier delayClassifier,
            ObjectMapper objectMapper,
            @Value("${app.ai.gemini.api-key:}") String geminiApiKey,
            @Value("${app.ai.gemini.model:gemini-3.5-flash-lite}") String geminiModel,
            @Value("${app.ai.gemini.base-url:https://generativelanguage.googleapis.com}") String baseUrl) {
        this.authenticatedUserService = authenticatedUserService;
        this.customersRepository = customersRepository;
        this.ordersRepository = ordersRepository;
        this.paymentsRepository = paymentsRepository;
        this.trackingService = trackingService;
        this.delayClassifier = delayClassifier;
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder().baseUrl(baseUrl).build();
        this.geminiApiKey = geminiApiKey;
        this.geminiModel = geminiModel;
    }

    @Transactional(readOnly = true)
    public SupportAskResponse ask(SupportAskRequest request) {
        if (geminiApiKey == null || geminiApiKey.isBlank()) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                    "AI support provider is not configured (set GEMINI_API_KEY environment variable)");
        }

        Users user = authenticatedUserService.getCurrentUser();
        Long customerId = null;
        if ("CUSTOMER".equals(user.getRole())) {
            Customers customer = customersRepository.findByUserId(user.getId())
                    .orElseThrow(() -> new ResourceNotFoundException("Customer profile not found"));
            customerId = customer.getId();
        }

        Long targetOrderId = request.orderId();
        if (targetOrderId == null && customerId != null) {
            List<Orders> recent = ordersRepository.findByCustomerIdOrderByCreatedAtDesc(customerId);
            if (!recent.isEmpty()) {
                targetOrderId = recent.get(0).getId();
            }
        }

        if (targetOrderId != null) {
            requireAuthorizedOrder(targetOrderId, user, customerId);
        }

        List<Map<String, Object>> contents = new ArrayList<>();
        String userPrompt = targetOrderId != null
                ? "Order ID: " + targetOrderId + ". Customer question: " + request.question()
                : "Customer question: " + request.question();
        contents.add(Map.of("role", "user", "parts", List.of(Map.of("text", userPrompt))));

        List<String> toolsCalled = new ArrayList<>();
        Map<String, Object> facts = new LinkedHashMap<>();
        String delayReason = "UNKNOWN";

        Map<String, Object> systemInstruction = Map.of(
                "parts", List.of(Map.of("text",
                        "You are Tomato Live's order support assistant. "
                                + "Always use the provided tools to inspect the real order status, "
                                + "rider location/ETA, and delay reason before answering. "
                                + "Never invent order statuses, rider coordinates, ETAs, or delay causes. "
                                + "If a location or ETA is unavailable, state that clearly. "
                                + "Keep replies concise and helpful.")));

        List<Map<String, Object>> tools = List.of(Map.of("functionDeclarations", buildToolDeclarations()));

        for (int turn = 0; turn < MAX_TOOL_TURNS; turn++) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("systemInstruction", systemInstruction);
            payload.put("contents", contents);
            payload.put("tools", tools);

            String rawResponse = callGemini(payload);
            JsonNode root = parseJson(rawResponse);
            JsonNode candidateContent = root.path("candidates").path(0).path("content");
            JsonNode parts = candidateContent.path("parts");

            List<JsonNode> functionCalls = new ArrayList<>();
            StringBuilder textAnswer = new StringBuilder();
            for (JsonNode part : parts) {
                if (part.has("functionCall")) {
                    functionCalls.add(part.get("functionCall"));
                } else if (part.has("text")) {
                    textAnswer.append(part.get("text").asString());
                }
            }

            if (functionCalls.isEmpty()) {
                return new SupportAskResponse(
                        textAnswer.toString().trim(),
                        targetOrderId,
                        delayReason,
                        toolsCalled,
                        facts);
            }

            // Echo the model's functionCall turn back into conversation history.
            contents.add(objectMapper.convertValue(candidateContent, new TypeReference<Map<String, Object>>() {}));

            List<Map<String, Object>> functionResponses = new ArrayList<>();
            for (JsonNode fc : functionCalls) {
                String fnName = fc.path("name").asString();
                JsonNode args = fc.path("args");
                Long callOrderId = targetOrderId;
                if (args.hasNonNull("order_id")) {
                    callOrderId = args.get("order_id").asLong();
                }

                toolsCalled.add(fnName);
                Map<String, Object> result = executeTool(fnName, callOrderId, user, customerId);
                facts.put(fnName, result);
                if ("classify_delay_reason".equals(fnName) && result.containsKey("delay_reason")) {
                    delayReason = String.valueOf(result.get("delay_reason"));
                }
                if (targetOrderId == null && callOrderId != null) {
                    targetOrderId = callOrderId;
                }

                Map<String, Object> response = new LinkedHashMap<>();
                response.put("name", fnName);
                response.put("response", result);
                if (fc.hasNonNull("id")) {
                    response.put("id", fc.get("id").asString());
                }
                functionResponses.add(Map.of("functionResponse", response));
            }
            contents.add(Map.of("role", "user", "parts", functionResponses));
        }

        throw new BusinessException(HttpStatus.BAD_GATEWAY, "AI support exceeded maximum tool-calling turns");
    }

    private Map<String, Object> executeTool(String fnName, Long orderId, Users user, Long customerId) {
        if (orderId == null) {
            return Map.of("error", "No order_id found for this customer");
        }
        Orders order;
        try {
            order = requireAuthorizedOrder(orderId, user, customerId);
        } catch (BusinessException | ResourceNotFoundException ex) {
            return Map.of("error", ex.getMessage());
        }

        return switch (fnName) {
            case "get_order_status" -> {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("order_id", order.getId());
                data.put("status", order.getStatus());
                data.put("total", order.getTotal().toPlainString());
                data.put("delivery_address", order.getDeliveryAddress());
                data.put("created_at", order.getCreatedAt() != null ? order.getCreatedAt().toString() : null);
                data.put("payment_status", paymentsRepository.findById(order.getId())
                        .map(payment -> payment.getStatus()).orElse("MISSING"));
                yield data;
            }
            case "get_rider_location_and_eta" -> {
                TrackingEvent snapshot = trackingService.getCurrentSnapshot(order.getId());
                Map<String, Object> data = new LinkedHashMap<>();
                if (snapshot == null) {
                    data.put("error", "Tracking snapshot unavailable");
                } else {
                    data.put("order_id", snapshot.orderId());
                    data.put("status", snapshot.status());
                    data.put("rider_id", snapshot.riderId());
                    data.put("rider_latitude", snapshot.riderLatitude());
                    data.put("rider_longitude", snapshot.riderLongitude());
                    data.put("eta_seconds", snapshot.etaSeconds());
                    data.put("eta_minutes", snapshot.etaMinutes());
                    data.put("eta_source", snapshot.etaSource());
                }
                yield data;
            }
            case "classify_delay_reason" -> {
                DelayClassifier.DelayClassification classification = delayClassifier.classify(order);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("order_id", order.getId());
                data.put("delay_reason", classification.reason());
                data.put("evidence", classification.evidence());
                yield data;
            }
            default -> Map.of("error", "Unknown tool: " + fnName);
        };
    }

    private Orders requireAuthorizedOrder(Long orderId, Users user, Long customerId) {
        Orders order = ordersRepository.findByIdWithDetails(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found: " + orderId));
        if ("ADMIN".equals(user.getRole())) {
            return order;
        }
        if (customerId == null || !order.getCustomer().getId().equals(customerId)) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "You do not have access to this order");
        }
        return order;
    }

    private String callGemini(Map<String, Object> payload) {
        try {
            return restClient.post()
                    .uri("/v1beta/models/{model}:generateContent", geminiModel)
                    .header("x-goog-api-key", geminiApiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException ex) {
            int code = ex.getStatusCode().value();
            // Never return the provider body, which may contain credentials or order data.
            String hint = switch (code) {
                case 400 -> ex.getResponseBodyAsString().contains("API_KEY_INVALID")
                        ? "Invalid API key" : "Invalid request or model parameters";
                case 401, 403 -> "Check API key permissions and project access";
                case 404 -> "Check model name and endpoint";
                case 429 -> "Rate limit or quota exceeded";
                default -> "Provider request failed";
            };
            throw new BusinessException(HttpStatus.BAD_GATEWAY, "Gemini HTTP " + code + ": " + hint);
        } catch (ResourceAccessException ex) {
            throw new BusinessException(HttpStatus.BAD_GATEWAY,
                    "Gemini connection failed: " + ex.getMostSpecificCause().getClass().getSimpleName());
        } catch (Exception ex) {
            throw new BusinessException(HttpStatus.BAD_GATEWAY,
                    "Gemini client error: " + ex.getClass().getSimpleName());
        }
    }

    private JsonNode parseJson(String raw) {
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ex) {
            throw new BusinessException(HttpStatus.BAD_GATEWAY, "Invalid response from Gemini AI provider");
        }
    }

    private List<Map<String, Object>> buildToolDeclarations() {
        Map<String, Object> orderIdParam = Map.of(
                "type", "OBJECT",
                "properties", Map.of(
                        "order_id", Map.of("type", "INTEGER", "description", "The customer's order ID")),
                "required", List.of("order_id"));

        return List.of(
                Map.of(
                        "name", "get_order_status",
                        "description", "Fetches the real database status, total, payment status, and created timestamp for an order.",
                        "parameters", orderIdParam),
                Map.of(
                        "name", "get_rider_location_and_eta",
                        "description", "Fetches the assigned rider ID, live Redis coordinates if online, and computed ETA for an order.",
                        "parameters", orderIdParam),
                Map.of(
                        "name", "classify_delay_reason",
                        "description", "Classifies why an order may be delayed based on real PostgreSQL and Redis state.",
                        "parameters", orderIdParam));
    }
}
