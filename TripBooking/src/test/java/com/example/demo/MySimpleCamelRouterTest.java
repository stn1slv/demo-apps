package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import org.apache.camel.CamelContext;
import org.apache.camel.EndpointInject;
import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.AdviceWith;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.model.ChoiceDefinition;
import org.apache.camel.test.spring.junit5.CamelSpringBootTest;
import org.apache.camel.test.spring.junit5.MockEndpointsAndSkip;
import org.apache.camel.test.spring.junit5.UseAdviceWith;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

/** Runs the real routes against local HTTP stubs. Only the Kafka endpoints are replaced, so no broker is needed. */
@CamelSpringBootTest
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
    private static HttpServer suppliers;

    @Autowired
    private CamelContext context;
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

    @DynamicPropertySource
    static void startSuppliers(DynamicPropertyRegistry registry) throws IOException {
        suppliers = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        suppliers.setExecutor(Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        }));
        suppliers.start();
        for (String name : new String[] {"car", "flight", "hotel"}) {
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
            registry.add(name + ".booking.url",
                    () -> "http://localhost:" + suppliers.getAddress().getPort() + "/" + name);
        }
    }

    @AfterAll
    static void stopSuppliers() {
        suppliers.stop(0);
    }

    @BeforeEach
    void startWithoutKafka() throws Exception {
        STUBS.clear();
        for (String name : new String[] {"car", "flight", "hotel"}) {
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
    void asyncResponsesOfParallelTripsAreNotMixed() throws Exception {
        trips.expectedMessageCount(2);

        reply("car", "trip-1");
        reply("car", "trip-2");
        reply("flight", "trip-2");
        reply("flight", "trip-1");
        reply("hotel", "trip-1");
        reply("hotel", "trip-2");

        trips.assertIsSatisfied();
        for (Exchange trip : trips.getExchanges()) {
            assertTrip(objectMapper.readTree(trip.getIn().getBody(String.class)),
                    trip.getProperty(Exchange.AGGREGATED_CORRELATION_KEY, String.class));
        }
    }

    @Test
    void incompleteAsyncTripIsClosedByTimeout() throws Exception {
        trips.expectedMessageCount(1);

        reply("car", "trip-1");
        reply("hotel", "trip-1");

        trips.assertIsSatisfied();
        Exchange trip = trips.getExchanges().get(0);
        assertEquals("timeout", trip.getProperty(Exchange.AGGREGATED_COMPLETED_BY));
        assertEquals(2, trip.getProperty(Exchange.AGGREGATED_SIZE, Integer.class));
    }

    /** Kafka delivers header values as bytes. */
    private void reply(String supplier, String tripId) {
        template.sendBodyAndHeader("direct:" + supplier + "_output", booking(supplier, tripId),
                "tripId", tripId.getBytes(StandardCharsets.UTF_8));
    }

    private void assertBadGateway() {
        var response = http.getForEntity("/camel/bookTrip", JsonNode.class);

        assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
        assertFalse(response.getBody().path("error").asText().isEmpty());
    }

    private static void assertTrip(JsonNode trip, String owner) {
        assertEquals(3, trip.size());
        for (String name : new String[] {"car", "flight", "hotel"}) {
            assertEquals(owner, trip.findPath(name).asText());
        }
    }

    private static String booking(String supplier, String owner) {
        return "{\"" + supplier + "\": \"" + owner + "\"}";
    }
}
