package com.tomato;

import com.tomato.dispatch.RiderOffers;
import com.tomato.dispatch.RiderOffersRepository;
import com.tomato.dispatch.service.DispatchService;
import com.tomato.location.RiderLocationService;
import com.tomato.location.dto.NearbyRider;
import com.tomato.order.Orders;
import com.tomato.order.OrdersRepository;
import com.tomato.payment.service.PaymentService;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "app.eval.enabled=true",
        "app.payment.webhook-secret=test_webhook_secret_123",
        "app.ai.gemini.api-key="
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TomatoLiveIntegrationTests {

    private static final String TEST_WEBHOOK_SECRET = "test_webhook_secret_123";

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RiderLocationService riderLocationService;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private OrdersRepository ordersRepository;

    @Autowired
    private RiderOffersRepository riderOffersRepository;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<Long> createdRiderIds = new ArrayList<>();
    private final List<Long> createdUserIds = new ArrayList<>();
    private final List<Long> createdOrderIds = new ArrayList<>();
    private final List<String> createdEventIds = new ArrayList<>();
    private final List<Long> createdCustomerIds = new ArrayList<>();
    private final List<Long> createdRestaurantIds = new ArrayList<>();

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    @AfterAll
    void cleanup() {
        for (Long riderId : createdRiderIds) {
            try {
                String email = jdbcTemplate.queryForObject(
                        "SELECT u.email FROM users u JOIN riders r ON r.user_id = u.id WHERE r.id = ?",
                        String.class, riderId);
                riderLocationService.removeRider(riderId, email);
            } catch (Exception ignored) {
            }
        }
        // Delete in FK-safe order for all test records created during this run.
        if (!createdEventIds.isEmpty()) {
            for (String eventId : createdEventIds) {
                jdbcTemplate.update("DELETE FROM payment_webhook_events WHERE provider_event_id = ?", eventId);
            }
        }
        for (Long orderId : createdOrderIds) {
            jdbcTemplate.update("DELETE FROM payment_webhook_events WHERE order_id = ?", orderId);
            jdbcTemplate.update("DELETE FROM payments WHERE order_id = ?", orderId);
            jdbcTemplate.update("DELETE FROM rider_offers WHERE order_id = ?", orderId);
            jdbcTemplate.update("DELETE FROM order_items WHERE order_id = ?", orderId);
            jdbcTemplate.update("DELETE FROM orders WHERE id = ?", orderId);
        }
        for (Long customerId : createdCustomerIds) {
            jdbcTemplate.update("DELETE FROM payment_webhook_events WHERE order_id IN (SELECT id FROM orders WHERE customer_id = ?)", customerId);
            jdbcTemplate.update("DELETE FROM payments WHERE order_id IN (SELECT id FROM orders WHERE customer_id = ?)", customerId);
            jdbcTemplate.update("DELETE FROM rider_offers WHERE order_id IN (SELECT id FROM orders WHERE customer_id = ?)", customerId);
            jdbcTemplate.update("DELETE FROM order_items WHERE order_id IN (SELECT id FROM orders WHERE customer_id = ?)", customerId);
            jdbcTemplate.update("DELETE FROM orders WHERE customer_id = ?", customerId);
            jdbcTemplate.update("DELETE FROM customers WHERE id = ?", customerId);
        }
        for (Long restaurantId : createdRestaurantIds) {
            jdbcTemplate.update("DELETE FROM restaurants WHERE id = ?", restaurantId);
        }
        for (Long riderId : createdRiderIds) {
            jdbcTemplate.update("DELETE FROM rider_offers WHERE rider_id = ?", riderId);
            jdbcTemplate.update("DELETE FROM riders WHERE id = ?", riderId);
        }
        for (Long userId : createdUserIds) {
            jdbcTemplate.update("DELETE FROM customers WHERE user_id = ?", userId);
            jdbcTemplate.update("DELETE FROM restaurants WHERE user_id = ?", userId);
            jdbcTemplate.update("DELETE FROM riders WHERE user_id = ?", userId);
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
        }
    }

    @Test
    void openApiAndDocsAreAccessible() throws Exception {
        HttpResponse<String> docsJson = get("/v3/api-docs", null);
        assertEquals(200, docsJson.statusCode());
        assertTrue(docsJson.body().contains("/api/orders"));

        HttpResponse<String> swagger = get("/docs", null);
        assertTrue(swagger.statusCode() == 200 || swagger.statusCode() == 302);
    }

    @Test
    void authRegisterCreatesUserAndCustomerAndRejectsDuplicates() throws Exception {
        String email = "it-cust-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        String body = """
                {"name":"IT Customer","email":"%s","password":"Password123!"}
                """.formatted(email);

        HttpResponse<String> reg1 = post("/api/auth/register", body, null, null);
        assertEquals(201, reg1.statusCode(), reg1.body());
        JsonNode json = objectMapper.readTree(reg1.body());
        long userId = json.get("userId").asLong();
        createdUserIds.add(userId);
        assertEquals("CUSTOMER", json.get("role").asString());
        assertNotNull(json.get("accessToken").asString());

        Integer custCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM customers WHERE user_id = ?", Integer.class, userId);
        assertEquals(1, custCount);

        HttpResponse<String> regDup = post("/api/auth/register", body, null, null);
        assertEquals(409, regDup.statusCode());

        String loginBody = """
                {"email":"%s","password":"Password123!"}
                """.formatted(email);
        HttpResponse<String> loginOk = post("/api/auth/login", loginBody, null, null);
        assertEquals(200, loginOk.statusCode());

        String badLoginBody = """
                {"email":"%s","password":"WrongPassword"}
                """.formatted(email);
        HttpResponse<String> loginFail = post("/api/auth/login", badLoginBody, null, null);
        assertEquals(401, loginFail.statusCode());
    }

    @Test
    void fullEndToEndOrderWebhookDispatchTrackingAndAuthz() throws Exception {
        JsonNode actors = createEvalActors(2, 2, 2, 16.5062, 80.6480, 1);
        long r1Id = actors.get("riders").get(0).get("id").asLong();
        String r1Tok = actors.get("riders").get(0).get("token").asString();
        long r2Id = actors.get("riders").get(1).get("id").asLong();
        String r2Tok = actors.get("riders").get(1).get("token").asString();

        long rest1Id = actors.get("restaurants").get(0).get("id").asLong();
        String rest1Tok = actors.get("restaurants").get(0).get("token").asString();
        String rest2Tok = actors.get("restaurants").get(1).get("token").asString();

        String cust1Tok = actors.get("customers").get(0).get("token").asString();
        String cust2Tok = actors.get("customers").get(1).get("token").asString();

        // Update rider locations cleanly.
        assertEquals(200, post("/api/riders/" + r1Id + "/location",
                "{\"latitude\":16.5062,\"longitude\":80.6480}", r1Tok, null).statusCode());
        // Cross-rider location update forbidden!
        assertEquals(403, post("/api/riders/" + r1Id + "/location",
                "{\"latitude\":16.5062,\"longitude\":80.6480}", r2Tok, null).statusCode());

        // Create order with idempotency key.
        String idemKey = "it-idem-" + UUID.randomUUID();
        String orderBody = """
                {
                  "restaurantId": %d,
                  "deliveryAddress": "123 Main St",
                  "deliveryLatitude": 16.5120,
                  "deliveryLongitude": 80.6520,
                  "items": [{"itemName": "Veg Burger", "quantity": 2, "unitPrice": 120.00}]
                }
                """.formatted(rest1Id);

        HttpResponse<String> create1 = post("/api/orders", orderBody, cust1Tok, idemKey);
        assertEquals(201, create1.statusCode(), create1.body());
        JsonNode orderJson = objectMapper.readTree(create1.body());
        long orderId = orderJson.get("id").asLong();
        createdOrderIds.add(orderId);
        assertEquals("PLACED", orderJson.get("status").asString());
        assertEquals(240.00, orderJson.get("total").asDouble(), 0.001);

        // Idempotent replay with same key & payload returns same order.
        HttpResponse<String> replay = post("/api/orders", orderBody, cust1Tok, idemKey);
        assertEquals(200, replay.statusCode());
        assertEquals(orderId, objectMapper.readTree(replay.body()).get("id").asLong());

        // Reusing key with different payload returns 409 Conflict.
        String differentBody = orderBody.replace("Veg Burger", "Cheese Pizza");
        assertEquals(409, post("/api/orders", differentBody, cust1Tok, idemKey).statusCode());

        // Cross-customer GET and SSE tracking forbidden!
        assertEquals(403, get("/api/orders/" + orderId, cust2Tok).statusCode());
        assertEquals(403, get("/api/orders/" + orderId + "/track", cust2Tok).statusCode());
        // Cross-restaurant status update forbidden!
        assertEquals(403, post("/api/orders/" + orderId + "/status",
                "{\"status\":\"READY\"}", rest2Tok, null).statusCode());
        // Restaurant cannot accept before payment succeeds!
        assertEquals(409, post("/api/orders/" + orderId + "/status",
                "{\"status\":\"ACCEPTED\"}", rest1Tok, null).statusCode());

        // Payment webhook: bad signature rejected (401).
        String evtId = "evt_it_" + UUID.randomUUID();
        createdEventIds.add(evtId);
        String whPayload = """
                {"id":"%s","type":"payment.succeeded","data":{"order_id":%d,"amount":240.00}}
                """.formatted(evtId, orderId);
        byte[] whBytes = whPayload.getBytes(StandardCharsets.UTF_8);
        assertEquals(401, postWebhook(whBytes, "t=" + Instant.now().getEpochSecond() + ",v1=deadbeef").statusCode());

        // Payment webhook: stale timestamp rejected (401).
        String staleTs = String.valueOf(Instant.now().getEpochSecond() - 9999);
        assertEquals(401, postWebhook(whBytes, sign(staleTs, whBytes)).statusCode());

        // Payment webhook: amount mismatch rejected (400).
        String badAmtPayload = """
                {"id":"evt_bad_%s","type":"payment.succeeded","data":{"order_id":%d,"amount":10.00}}
                """.formatted(UUID.randomUUID(), orderId);
        byte[] badAmtBytes = badAmtPayload.getBytes(StandardCharsets.UTF_8);
        String nowTs = String.valueOf(Instant.now().getEpochSecond());
        assertEquals(400, postWebhook(badAmtBytes, sign(nowTs, badAmtBytes)).statusCode());

        // Payment webhook: valid event succeeds & auto-transitions PLACED -> ACCEPTED!
        HttpResponse<String> whOk = postWebhook(whBytes, sign(nowTs, whBytes));
        assertEquals(200, whOk.statusCode(), whOk.body());
        JsonNode whAck = objectMapper.readTree(whOk.body());
        assertEquals("ACCEPTED", whAck.get("orderStatus").asString());
        assertEquals("SUCCEEDED", whAck.get("paymentStatus").asString());
        assertFalse(whAck.get("duplicate").asBoolean());

        // Duplicate webhook ignored idempotently!
        HttpResponse<String> whDup = postWebhook(whBytes, sign(nowTs, whBytes));
        assertEquals(200, whDup.statusCode());
        assertTrue(objectMapper.readTree(whDup.body()).get("duplicate").asBoolean());

        byte[] conflictingEvent = whPayload.replace("payment.succeeded", "payment.failed")
                .getBytes(StandardCharsets.UTF_8);
        assertEquals(409, postWebhook(conflictingEvent, sign(nowTs, conflictingEvent)).statusCode());
        assertEquals("payment.succeeded", jdbcTemplate.queryForObject(
                "SELECT event_type FROM payment_webhook_events WHERE provider_event_id = ?", String.class, evtId));

        // Mark rider2 offline (>60s old) so rider1 is guaranteed to be chosen by async RabbitMQ dispatch.
        riderLocationService.setLastSeenEpochMs(r2Id, System.currentTimeMillis() - 120_000L);
        List<NearbyRider> nearby = riderLocationService.findNearbyOnlineRiders(16.5062, 80.6480, 5.0);
        assertTrue(nearby.stream().noneMatch(r -> r.riderId().equals(r2Id)),
                "Offline rider (>60s) must not appear in nearby online riders");

        // Mark order READY -> triggers RabbitMQ async dispatch!
        HttpResponse<String> readyResp = post("/api/orders/" + orderId + "/status",
                "{\"status\":\"READY\"}", rest1Tok, null);
        assertEquals(200, readyResp.statusCode(), readyResp.body());
        assertEquals("READY", objectMapper.readTree(readyResp.body()).get("status").asString());

        // Poll rider1's offers for up to 10s until RabbitMQ worker creates the offer.
        Long offerId = waitForOffer(r1Id, r1Tok, orderId);
        assertNotNull(offerId, "Expected RabbitMQ dispatch worker to create offer for rider1");

        // Rider2 cannot accept Rider1's offer!
        assertEquals(403, post("/api/riders/" + r2Id + "/offers/" + offerId + "/accept", null, r2Tok, null).statusCode());

        // Concurrent duplicate accepts of the SAME offer -> strictly 1 succeeds!
        AtomicInteger acceptOk = new AtomicInteger();
        AtomicInteger acceptConflict = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    int code = post("/api/riders/" + r1Id + "/offers/" + offerId + "/accept", null, r1Tok, null).statusCode();
                    if (code == 200) acceptOk.incrementAndGet();
                    else if (code == 409) acceptConflict.incrementAndGet();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }));
        }
        start.countDown();
        for (Future<?> f : futures) f.get();
        pool.shutdown();
        assertEquals(1, acceptOk.get(), "Exactly one concurrent accept must succeed");
        assertEquals(3, acceptConflict.get(), "Remaining concurrent accepts must return 409");

        // Rider1 moves order PICKED_UP -> DELIVERED.
        assertEquals(200, post("/api/orders/" + orderId + "/status",
                "{\"status\":\"PICKED_UP\"}", r1Tok, null).statusCode());
        assertEquals(200, post("/api/orders/" + orderId + "/status",
                "{\"status\":\"DELIVERED\"}", r1Tok, null).statusCode());

        // Illegal transition DELIVERED -> ACCEPTED rejected.
        assertEquals(409, post("/api/orders/" + orderId + "/status",
                "{\"status\":\"ACCEPTED\"}", rest1Tok, null).statusCode());

        // AI support returns 503 when GEMINI_API_KEY is not configured (never fakes answer).
        HttpResponse<String> aiResp = post("/api/support/ask",
                "{\"orderId\":" + orderId + ",\"question\":\"Where is my order?\"}", cust1Tok, null);
        assertEquals(503, aiResp.statusCode());
    }

    @Test
    void parallelDispatchAndCapacityLimitNeverDoubleAssign() throws Exception {
        JsonNode actors = createEvalActors(2, 1, 1, 16.5200, 80.6600, 1);
        long r1Id = actors.get("riders").get(0).get("id").asLong();
        String r1Tok = actors.get("riders").get(0).get("token").asString();
        String r1Email = jdbcTemplate.queryForObject(
                "SELECT u.email FROM users u JOIN riders r ON r.user_id = u.id WHERE r.id = ?",
                String.class, r1Id);

        long restId = actors.get("restaurants").get(0).get("id").asLong();
        String custTok = actors.get("customers").get(0).get("token").asString();

        // Keep only r1 online at exact restaurant coords.
        riderLocationService.updateLocation(r1Id, 16.5200, 80.6600);
        riderLocationService.removeRider(actors.get("riders").get(1).get("id").asLong());

        // Create two READY orders.
        long order1 = createPaidReadyOrder(restId, custTok);
        long order2 = createPaidReadyOrder(restId, custTok);

        // Fire 6 parallel dispatch worker calls on order1 simultaneously.
        ExecutorService dispatchPool = Executors.newFixedThreadPool(6);
        CountDownLatch dispatchStart = new CountDownLatch(1);
        List<Future<?>> dispatchFutures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            dispatchFutures.add(dispatchPool.submit(() -> {
                try {
                    dispatchStart.await();
                    dispatchService.dispatchOrder(order1, 0);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }));
        }
        dispatchStart.countDown();
        for (Future<?> f : dispatchFutures) f.get();
        dispatchPool.shutdown();

        Integer pendingCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_offers WHERE order_id = ? AND status = 'PENDING'",
                Integer.class, order1);
        assertEquals(1, pendingCount, "Parallel dispatch must create strictly 1 PENDING offer");

        // Create a second offer for the same rider (capacity = 1) on order2 manually to test accept race.
        Orders o2 = ordersRepository.findById(order2).orElseThrow();
        RiderOffers offer1 = riderOffersRepository.findPendingByOrderId(order1).orElseThrow();
        long offer2Id = Objects.requireNonNull(jdbcTemplate.queryForObject(
                "INSERT INTO rider_offers (order_id, rider_id, status, expires_at) VALUES (?, ?, 'PENDING', ?) RETURNING offer_id",
                Long.class, o2.getId(), r1Id, OffsetDateTime.now().plusSeconds(30)),
                "Expected the inserted rider offer to return an ID");

        // Race rider1 accepting BOTH offers simultaneously with capacity=1 -> strictly 1 succeeds!
        ExecutorService acceptPool = Executors.newFixedThreadPool(2);
        CountDownLatch acceptStart = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger rejects = new AtomicInteger();
        for (long oid : List.of(offer1.getOfferId(), offer2Id)) {
            acceptPool.submit(() -> {
                try {
                    acceptStart.await();
                    int code = post("/api/riders/" + r1Id + "/offers/" + oid + "/accept", null, r1Tok, null).statusCode();
                    if (code == 200) wins.incrementAndGet();
                    else if (code == 409) rejects.incrementAndGet();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
        acceptStart.countDown();
        acceptPool.shutdown();
        while (!acceptPool.isTerminated()) {
            Thread.sleep(50);
        }

        assertEquals(1, wins.get(), "Rider with capacity=1 must accept at most 1 order");
        assertEquals(1, rejects.get(), "Second concurrent accept must be rejected with 409");
        assertNotNull(r1Email);
    }

    private long createPaidReadyOrder(long restId, String custTok) throws Exception {
        String body = """
                {
                  "restaurantId": %d,
                  "deliveryAddress": "Race Test Rd",
                  "deliveryLatitude": 16.5250,
                  "deliveryLongitude": 80.6650,
                  "items": [{"itemName": "Dosa", "quantity": 1, "unitPrice": 80.00}]
                }
                """.formatted(restId);
        HttpResponse<String> resp = post("/api/orders", body, custTok, "race-" + UUID.randomUUID());
        assertEquals(201, resp.statusCode(), resp.body());
        long orderId = objectMapper.readTree(resp.body()).get("id").asLong();
        createdOrderIds.add(orderId);

        String evtId = "evt_race_" + UUID.randomUUID();
        createdEventIds.add(evtId);
        byte[] whBytes = """
                {"id":"%s","type":"payment.succeeded","data":{"order_id":%d,"amount":80.00}}
                """.formatted(evtId, orderId).getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(Instant.now().getEpochSecond());
        assertEquals(200, postWebhook(whBytes, sign(ts, whBytes)).statusCode());

        // Set READY via SQL here so parallelDispatch test controls dispatch directly without race with listener.
        jdbcTemplate.update("UPDATE orders SET status = 'READY' WHERE id = ?", orderId);
        return orderId;
    }

    private JsonNode createEvalActors(int riders, int restaurants, int customers,
                                      double lat, double lng, int capacity) throws Exception {
        return createEvalActors(riders, restaurants, customers, lat, lng, capacity, false);
    }

    @Test
    void overlappingSimulatorRunsOnlyDispatchToTheirOwnRiders() throws Exception {
        JsonNode first = createEvalActors(1, 1, 1, 16.5, 80.65, 2, true);
        JsonNode second = createEvalActors(1, 1, 1, 16.5, 80.65, 2, true);
        for (JsonNode run : List.of(first, second)) {
            JsonNode rider = run.get("riders").get(0);
            long riderId = rider.get("id").asLong();
            String token = rider.get("token").asString();
            assertEquals(200, post("/api/riders/" + riderId + "/location",
                    "{\"latitude\":16.5,\"longitude\":80.65}", token, null).statusCode());
            assertTrue(riderLocationService.findNearbyOnlineRiders(16.5, 80.65, 5).stream()
                    .noneMatch(candidate -> candidate.riderId() == riderId));
            long orderId = createPaidReadyOrder(run.get("restaurants").get(0).get("id").asLong(),
                    run.get("customers").get(0).get("token").asString());
            dispatchService.dispatchOrder(orderId, 0);
            assertNotNull(waitForOffer(riderId, token, orderId));
        }
    }

    private JsonNode createEvalActors(int riders, int restaurants, int customers,
                                      double lat, double lng, int capacity, boolean isolate) throws Exception {
        String body = """
                {
                  "riders": %d,
                  "restaurants": %d,
                  "customers": %d,
                  "near": {"lat": %s, "lng": %s},
                  "rider_capacity": %d
                }
                """.formatted(riders, restaurants, customers, lat, lng, capacity);
        HttpResponse<String> resp = isolate
                ? http.send(HttpRequest.newBuilder(URI.create(url("/api/eval/actors")))
                        .header("Content-Type", "application/json")
                        .header("X-Isolate-Simulation", "true")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
                : post("/api/eval/actors", body, null, null);
        assertEquals(200, resp.statusCode(), resp.body());
        JsonNode json = objectMapper.readTree(resp.body());
        assertEquals(riders, json.get("riders").size());
        assertEquals(restaurants, json.get("restaurants").size());
        assertEquals(customers, json.get("customers").size());
        json.get("riders").forEach(n -> {
            long id = n.get("id").asLong();
            createdRiderIds.add(id);
            Long uid = jdbcTemplate.queryForObject("SELECT user_id FROM riders WHERE id = ?", Long.class, id);
            if (uid != null) createdUserIds.add(uid);
        });
        json.get("restaurants").forEach(n -> {
            long id = n.get("id").asLong();
            createdRestaurantIds.add(id);
            Long uid = jdbcTemplate.queryForObject("SELECT user_id FROM restaurants WHERE id = ?", Long.class, id);
            if (uid != null) createdUserIds.add(uid);
        });
        json.get("customers").forEach(n -> {
            long id = n.get("id").asLong();
            createdCustomerIds.add(id);
            Long uid = jdbcTemplate.queryForObject("SELECT user_id FROM customers WHERE id = ?", Long.class, id);
            if (uid != null) createdUserIds.add(uid);
        });
        return json;
    }

    private Long waitForOffer(long riderId, String riderToken, long orderId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> resp = get("/api/riders/" + riderId + "/offers", riderToken);
            if (resp.statusCode() == 200) {
                JsonNode offers = objectMapper.readTree(resp.body()).path("offers");
                for (JsonNode offer : offers) {
                    if (offer.get("order_id").asLong() == orderId) {
                        return offer.get("offer_id").asLong();
                    }
                }
            }
            Thread.sleep(250);
        }
        return null;
    }

    private HttpResponse<String> get(String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url(path))).GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String jsonBody, String bearerToken, String idempotencyKey)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url(path)));
        if (jsonBody != null) {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        } else {
            builder.POST(HttpRequest.BodyPublishers.noBody());
        }
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postWebhook(byte[] rawBody, String signatureHeader) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url("/api/payments/webhook")))
                .header("Content-Type", "application/json")
                .header("X-Signature", signatureHeader)
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBody))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String sign(String timestampStr, byte[] rawBody) {
        byte[] digest = PaymentService.computeHmacSha256(TEST_WEBHOOK_SECRET, timestampStr, rawBody);
        return "t=" + timestampStr + ",v1=" + HexFormat.of().formatHex(digest);
    }
}
