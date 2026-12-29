package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.apache.camel.CamelContext;
import org.apache.camel.EndpointInject;
import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.AdviceWith;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.model.ChoiceDefinition;
import org.apache.camel.support.DefaultExchange;
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.apache.camel.test.spring.junit6.MockEndpointsAndSkip;
import org.apache.camel.test.spring.junit6.UseAdviceWith;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

/** Runs the real routes against local HTTP stubs. Only the Kafka endpoints are replaced, so no broker is needed. */
@CamelSpringBootTest
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // The Kafka producer resolves the broker host at startup, but nothing is sent to it
        "camel.component.kafka.brokers=localhost:9092",
        "camel.component.http.response-timeout=500",
        "trip.aggregation.timeout=1500"
})
@UseAdviceWith
@MockEndpointsAndSkip("kafka:.*")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class MySimpleCamelRouterTest {

    private record Stub(int status, long delayMillis) { }

    private static final Stub HEALTHY = new Stub(200, 0);
    private static final Map<String, Stub> STUBS = new ConcurrentHashMap<>();
    private static final List<String> SUPPLIERS = List.of("car", "flight", "hotel");
    private static HttpServer suppliers;
    private static ExecutorService supplierThreads;

    @Autowired
    private CamelContext context;
    @Autowired
    private MySimpleCamelRouter router;
    @Autowired
    private ProducerTemplate template;
    @Autowired
    private TestRestTemplate http;
    @Autowired
    private ObjectMapper objectMapper;

    @EndpointInject("mock:kafka:car_input")
    private MockEndpoint carInput;
    @EndpointInject("mock:kafka:flight_input")
    private MockEndpoint flightInput;
    @EndpointInject("mock:kafka:hotel_input")
    private MockEndpoint hotelInput;
    @EndpointInject("mock:trips")
    private MockEndpoint trips;

    /** One server for all tests, although each test has its own Spring context. */
    @BeforeAll
    static void startSuppliers() throws IOException {
        suppliers = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        supplierThreads = Executors.newCachedThreadPool();
        suppliers.setExecutor(supplierThreads);
        for (String name : SUPPLIERS) {
            suppliers.createContext("/" + name, call -> {
                Stub stub = STUBS.getOrDefault(name, HEALTHY);
                try {
                    Thread.sleep(stub.delayMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                byte[] body = booking(name, "http").getBytes(StandardCharsets.UTF_8);
                call.sendResponseHeaders(stub.status(), body.length);
                call.getResponseBody().write(body);
                call.close();
            });
        }
        suppliers.start();
    }

    @AfterAll
    static void stopSuppliers() {
        suppliers.stop(0);
        supplierThreads.shutdownNow();
    }

    @DynamicPropertySource
    static void supplierUrls(DynamicPropertyRegistry registry) {
        for (String name : SUPPLIERS) {
            registry.add(name + ".booking.url",
                    () -> "http://localhost:" + suppliers.getAddress().getPort() + "/" + name);
        }
    }

    @BeforeEach
    void startWithoutKafka() throws Exception {
        STUBS.clear();
        for (String name : SUPPLIERS) {
            AdviceWith.adviceWith(context, "bookTrip-kafka-" + name,
                    a -> a.replaceFromWith("direct:" + name + "_output"));
        }
        AdviceWith.adviceWith(context, "bookTrip-kafka-response",
                a -> a.weaveByType(ChoiceDefinition.class).before().to("mock:trips"));
        context.start();
    }

    @Test
    void httpRequestMergesAllBookings() {
        var response = http.getForEntity("/camel/bookTrip", JsonNode.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertTrip(response.getBody(), "http");
    }

    @Test
    void httpRequestFailsClearlyWhenSupplierFails() {
        STUBS.put("flight", new Stub(500, 0));

        assertBadGateway();
    }

    @Test
    void httpRequestFailsClearlyWhenSupplierIsTooSlow() {
        STUBS.put("hotel", new Stub(200, 3000));

        assertBadGateway();
    }

    @Test
    void asyncRequestSendsSameTripIdToAllSuppliers() throws Exception {
        for (MockEndpoint input : new MockEndpoint[] {carInput, flightInput, hotelInput}) {
            input.expectedMessageCount(1);
        }

        var response = http.getForEntity("/camel/asyncBookTrip", JsonNode.class);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String tripId = response.getBody().path("tripId").asText();
        assertFalse(tripId.isEmpty());
        for (MockEndpoint input : new MockEndpoint[] {carInput, flightInput, hotelInput}) {
            input.assertIsSatisfied();
            assertEquals(tripId, input.getExchanges().get(0).getIn().getHeader("tripId"));
        }
    }

    @Test
    void asyncResponsesOfParallelTripsAreNotMixedOrCountedTwice() throws Exception {
        trips.expectedMessageCount(2);
        Map<String, Object> trip1 = requestAsyncTrip();
        Map<String, Object> trip2 = requestAsyncTrip();

        reply("car", trip1);
        reply("car", trip1);
        reply("car", trip2);
        reply("flight", trip2);
        reply("flight", trip1);
        reply("hotel", trip1);
        reply("hotel", trip2);

        trips.assertIsSatisfied();
        for (Exchange trip : trips.getExchanges()) {
            assertEquals("predicate", trip.getProperty(Exchange.AGGREGATED_COMPLETED_BY));
            assertTrip(objectMapper.readTree(trip.getIn().getBody(String.class)),
                    trip.getProperty(Exchange.AGGREGATED_CORRELATION_KEY, String.class));
        }
    }

    @Test
    void incompleteAsyncTripIsReportedOnceAndLateResponseIsIgnored() throws Exception {
        trips.expectedMessageCount(1);
        Map<String, Object> trip = requestAsyncTrip();
        reply("car", trip);
        reply("hotel", trip);
        trips.assertIsSatisfied();

        reply("flight", trip);

        // Longer than the timeout check of the aggregator, which runs every second
        trips.setAssertPeriod(2000);
        trips.assertIsSatisfied();
        Exchange incomplete = trips.getExchanges().get(0);
        assertEquals("timeout", incomplete.getProperty(Exchange.AGGREGATED_COMPLETED_BY));
        assertEquals(2, objectMapper.readTree(incomplete.getIn().getBody(String.class)).size());
    }

    @Test
    void asyncTripWithoutAnyResponseIsReported() throws Exception {
        trips.expectedMessageCount(1);

        requestAsyncTrip();

        trips.assertIsSatisfied();
        assertEquals("[]", trips.getExchanges().get(0).getIn().getBody(String.class));
    }

    @Test
    void responseDoesNotExtendTheDeadline() {
        Exchange response = new DefaultExchange(context);
        response.getIn().setHeader("tripDeadline",
                String.valueOf(System.currentTimeMillis() + 500).getBytes(StandardCharsets.UTF_8));
        long left = router.millisUntilDeadline(response);
        assertTrue(left > 0 && left <= 500, "Expected the remaining time, but got " + left);

        response.getIn().setHeader("tripDeadline", System.currentTimeMillis() - 500);
        assertEquals(1, router.millisUntilDeadline(response));
    }

    /** Sends a request and returns its Kafka headers. Kafka delivers header values as bytes. */
    private Map<String, Object> requestAsyncTrip() throws Exception {
        int sent = carInput.getReceivedCounter();
        carInput.expectedMessageCount(sent + 1);
        http.getForEntity("/camel/asyncBookTrip", JsonNode.class);
        carInput.assertIsSatisfied();
        var message = carInput.getExchanges().get(sent).getIn();
        return Map.of(
                "tripId", message.getHeader("tripId", String.class).getBytes(StandardCharsets.UTF_8),
                "tripDeadline", message.getHeader("tripDeadline", String.class).getBytes(StandardCharsets.UTF_8));
    }

    private void reply(String supplier, Map<String, Object> headers) {
        String tripId = new String((byte[]) headers.get("tripId"), StandardCharsets.UTF_8);
        template.sendBodyAndHeaders("direct:" + supplier + "_output", booking(supplier, tripId), headers);
    }

    private void assertBadGateway() {
        var response = http.getForEntity("/camel/bookTrip", JsonNode.class);

        assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
        assertTrue(response.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON));
        assertFalse(response.getBody().path("error").asText().isEmpty());
    }

    private static void assertTrip(JsonNode trip, String owner) {
        assertEquals(3, trip.size());
        for (String name : SUPPLIERS) {
            assertEquals(owner, trip.findPath(name).asText());
        }
    }

    private static String booking(String supplier, String owner) {
        return "{\"" + supplier + "\": \"" + owner + "\"}";
    }
}
