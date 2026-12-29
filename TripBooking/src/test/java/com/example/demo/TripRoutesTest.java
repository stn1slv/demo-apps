package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.apache.camel.CamelContext;
import org.apache.camel.EndpointInject;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.AdviceWith;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.apache.camel.test.spring.junit6.MockEndpointsAndSkip;
import org.apache.camel.test.spring.junit6.UseAdviceWith;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

/** Runs the real routes against local HTTP stubs of the booking apps. Only the Kafka endpoints are replaced. */
@CamelSpringBootTest
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "camel.component.kafka.brokers=localhost:9092",
        "trip.aggregation.timeout=1500"
})
@UseAdviceWith
@MockEndpointsAndSkip("kafka:.*")
@DirtiesContext
class TripRoutesTest {
    private static final List<String> SUPPLIERS = List.of("car", "flight", "hotel");
    /** Status codes for POST and GET requests. The default is success. */
    private static final Map<String, Integer> STATUS = new ConcurrentHashMap<>();
    private static final Map<String, Integer> CANCEL_STATUS = new ConcurrentHashMap<>();
    private static final Queue<String> CALLS = new ConcurrentLinkedQueue<>();
    private static HttpServer server;
    private static ExecutorService serverThreads;

    @Autowired
    private CamelContext context;
    @Autowired
    private ProducerTemplate template;
    @Autowired
    private TestRestTemplate http;
    @EndpointInject("mock:kafka:hotel_input")
    private MockEndpoint hotelInput;

    @BeforeAll
    static void startSuppliers() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        serverThreads = Executors.newCachedThreadPool();
        server.setExecutor(serverThreads);
        for (String supplier : SUPPLIERS) {
            server.createContext("/" + supplier, call -> {
                CALLS.add(call.getRequestMethod() + " " + call.getRequestURI().getPath());
                boolean cancel = call.getRequestMethod().equals("DELETE");
                int status = cancel ? CANCEL_STATUS.getOrDefault(supplier, 204) : STATUS.getOrDefault(supplier, 201);
                byte[] body = (status < 300 ? "{\"" + supplier + "\": \"x\", \"price\": 100}" : "{\"error\": \"no luck\"}")
                        .getBytes(StandardCharsets.UTF_8);
                call.sendResponseHeaders(status, status == 204 ? -1 : body.length);
                if (status != 204) {
                    call.getResponseBody().write(body);
                }
                call.close();
            });
        }
        server.start();
    }

    @AfterAll
    static void stopSuppliers() {
        server.stop(0);
        serverThreads.shutdownNow();
    }

    @DynamicPropertySource
    static void supplierUrls(DynamicPropertyRegistry registry) {
        for (String supplier : SUPPLIERS) {
            registry.add(supplier + ".service.url",
                    () -> "http://localhost:" + server.getAddress().getPort() + "/" + supplier);
        }
    }

    @BeforeEach
    void startWithoutKafka() throws Exception {
        STATUS.clear();
        CANCEL_STATUS.clear();
        CALLS.clear();
        if (!context.isStarted()) {
            for (String supplier : SUPPLIERS) {
                AdviceWith.adviceWith(context, "bookTrip-kafka-" + supplier,
                        a -> a.replaceFromWith("direct:" + supplier + "_output"));
            }
            context.start();
        }
    }

    @Test
    void offersOfAllSuppliersAreReturned() {
        var response = http.getForEntity("/camel/trips/offers?destination=New York&travellers=2", JsonNode.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("New York", response.getBody().path("request").path("destination").asText());
        for (String supplier : SUPPLIERS) {
            assertEquals(100, response.getBody().path(supplier + "s").path("price").asInt());
        }
    }

    @Test
    void tripIsCreatedReadAndCancelled() {
        var created = create(Map.of("destination", "Rome", "travellers", 2), false);

        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        assertEquals("CONFIRMED", created.getBody().path("status").asText());
        assertEquals(300, created.getBody().path("totalPrice").asInt());
        String id = created.getBody().path("tripId").asText();
        assertEquals("/camel/trips/" + id, created.getHeaders().getFirst("Location"));
        assertEquals("CONFIRMED", status(id));
        assertTrue(http.getForObject("/camel/trips", JsonNode.class).findValuesAsString("tripId").contains(id));

        var cancelled = cancel(id);

        assertEquals(HttpStatus.OK, cancelled.getStatusCode());
        assertEquals("CANCELLED", status(id));
        assertBookingsCancelled(id);
    }

    @Test
    void refusedTripIsCompensated() {
        STATUS.put("hotel", 409);

        var response = create(Map.of(), false);

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("REJECTED", response.getBody().path("status").asText());
        assertEquals("hotel: no luck", response.getBody().path("error").asText());
        assertBookingsCancelled(response.getBody().path("tripId").asText());
    }

    @Test
    void failedTripIsCompensated() {
        STATUS.put("car", 500);

        var response = create(Map.of(), false);

        assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
        assertEquals("FAILED", response.getBody().path("status").asText());
        assertBookingsCancelled(response.getBody().path("tripId").asText());
    }

    @Test
    void successWithoutBookingIsAFailure() {
        STATUS.put("car", 204);

        var response = create(Map.of(), false);

        assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
        assertEquals("FAILED", response.getBody().path("status").asText());
        assertEquals("car: no valid answer", response.getBody().path("error").asText());
        assertBookingsCancelled(response.getBody().path("tripId").asText());
    }

    @Test
    void failedCancellationCanBeRepeated() {
        String id = create(Map.of(), false).getBody().path("tripId").asText();
        CANCEL_STATUS.put("flight", 500);

        assertEquals(HttpStatus.BAD_GATEWAY, cancel(id).getStatusCode());
        assertEquals("CONFIRMED", status(id));

        CANCEL_STATUS.clear();
        assertEquals(HttpStatus.OK, cancel(id).getStatusCode());
        assertEquals("CANCELLED", status(id));
    }

    @Test
    void wrongRequestsAreExplained() {
        var invalid = create(Map.of("startDate", "2020-01-01"), false);
        assertEquals(HttpStatus.BAD_REQUEST, invalid.getStatusCode());
        assertEquals("startDate must not be in the past", invalid.getBody().path("error").asText());
        assertEquals(HttpStatus.BAD_REQUEST, create(Map.of("travellers", "many"), false).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, http.getForEntity("/camel/trips/unknown", JsonNode.class).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, cancel("unknown").getStatusCode());
        assertTrue(CALLS.isEmpty());
    }

    @Test
    void asyncTripIsConfirmedByKafkaReplies() throws Exception {
        Map<String, Object> headers = createAsync();
        String id = id(headers);
        assertEquals("PENDING", status(id));
        assertEquals(HttpStatus.CONFLICT, cancel(id).getStatusCode());

        for (String supplier : SUPPLIERS) {
            reply(supplier, 201, headers);
        }

        awaitStatus(id, "CONFIRMED");
        assertTrue(CALLS.isEmpty(), "Nothing to compensate, but got " + CALLS);
    }

    @Test
    void refusedAsyncTripIsCompensated() throws Exception {
        Map<String, Object> headers = createAsync();

        reply("car", 201, headers);
        reply("flight", 201, headers);
        reply("hotel", 409, headers);

        awaitStatus(id(headers), "REJECTED");
        awaitBookingsCancelled(id(headers));
    }

    @Test
    void repeatedReplyDoesNotReplaceTheMissingOne() throws Exception {
        Map<String, Object> headers = createAsync();

        reply("car", 201, headers);
        reply("car", 201, headers);
        reply("flight", 201, headers);
        reply("hotel", 409, headers);

        awaitStatus(id(headers), "REJECTED");
        awaitBookingsCancelled(id(headers));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"not JSON", "null", "[]", "{\"supplier\": \"hotel\", \"status\": 201, \"body\": null}"})
    void invalidAsyncReplyIsAFailure(String hotelReply) throws Exception {
        Map<String, Object> headers = createAsync();

        reply("car", 201, headers);
        reply("flight", 201, headers);
        template.sendBodyAndHeaders("direct:hotel_output", hotelReply, headers);

        awaitStatus(id(headers), "FAILED");
        assertEquals("hotel: no valid answer",
                http.getForObject("/camel/trips/" + id(headers), JsonNode.class).path("error").asText());
        awaitBookingsCancelled(id(headers));
    }

    @Test
    void lateAsyncReplyIsCompensated() throws Exception {
        Map<String, Object> headers = createAsync();
        reply("car", 201, headers);
        awaitStatus(id(headers), "FAILED");
        awaitBookingsCancelled(id(headers));
        CALLS.clear();

        reply("hotel", 201, headers);

        awaitBookingsCancelled(id(headers));
        assertEquals("FAILED", status(id(headers)));
    }

    private ResponseEntity<JsonNode> create(Map<String, Object> request, boolean async) {
        return http.postForEntity("/camel/trips" + (async ? "?async=true" : ""), request, JsonNode.class);
    }

    /** Returns the headers of the Kafka messages, with bytes as values, like a real broker. */
    private Map<String, Object> createAsync() throws Exception {
        hotelInput.reset();
        hotelInput.expectedMessageCount(1);
        var response = create(Map.of(), true);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        hotelInput.assertIsSatisfied();
        var message = hotelInput.getExchanges().get(0).getIn();
        assertEquals(response.getBody().path("tripId").asText(), message.getHeader("tripId"));
        return Map.of(
                "tripId", bytes(message.getHeader("tripId", String.class)),
                "tripDeadline", bytes(message.getHeader("tripDeadline", String.class)),
                "operation", bytes(message.getHeader("operation", String.class)));
    }

    private void reply(String supplier, int status, Map<String, Object> headers) {
        String body = status == 201 ? "{\"price\": 100}" : "{\"error\": \"no luck\"}";
        template.sendBodyAndHeaders("direct:" + supplier + "_output",
                "{\"supplier\": \"" + supplier + "\", \"status\": " + status + ", \"body\": " + body + "}", headers);
    }

    private ResponseEntity<JsonNode> cancel(String id) {
        return http.exchange("/camel/trips/" + id, HttpMethod.DELETE, HttpEntity.EMPTY, JsonNode.class);
    }

    private String status(String id) {
        return http.getForObject("/camel/trips/" + id, JsonNode.class).path("status").asText();
    }

    private void awaitStatus(String id, String status) {
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(status, status(id)));
    }

    private static void awaitBookingsCancelled(String id) {
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertBookingsCancelled(id));
    }

    private static void assertBookingsCancelled(String id) {
        for (String supplier : SUPPLIERS) {
            assertTrue(CALLS.contains("DELETE /" + supplier + "/bookings/" + id), "No cancellation in " + CALLS);
        }
    }

    private static String id(Map<String, Object> headers) {
        return new String((byte[]) headers.get("tripId"), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
