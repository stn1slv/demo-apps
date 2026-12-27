package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.apache.camel.CamelContext;
import org.apache.camel.EndpointInject;
import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.AdviceWith;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.test.spring.junit5.CamelSpringBootTest;
import org.apache.camel.test.spring.junit5.MockEndpointsAndSkip;
import org.apache.camel.test.spring.junit5.UseAdviceWith;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.annotation.DirtiesContext;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Runs the real routes. Only the Kafka endpoints are replaced, so no broker is needed. */
@CamelSpringBootTest
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // The Kafka producer resolves the broker host at startup, but nothing is sent to it
        "camel.component.kafka.brokers=localhost:9092"
})
@UseAdviceWith
@MockEndpointsAndSkip("kafka:.*")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class MySimpleCamelRouterTest {

    @Autowired
    private CamelContext context;
    @Autowired
    private ProducerTemplate template;
    @Autowired
    private TestRestTemplate http;
    @Autowired
    private ObjectMapper objectMapper;

    @EndpointInject("mock:kafka:flight_output")
    private MockEndpoint kafkaOutput;

    @BeforeEach
    void startWithoutKafka() throws Exception {
        AdviceWith.adviceWith(context, "bookFlight-kafka", a -> a.replaceFromWith("direct:flight_input"));
        context.start();
    }

    @Test
    void httpRequestReturnsBooking() {
        var response = http.getForEntity("/camel/bookFlight", JsonNode.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertBooking(response.getBody());
    }

    @Test
    void kafkaRequestIsAnsweredWithBookingAndSameTripId() throws Exception {
        kafkaOutput.expectedMessageCount(1);

        // Kafka delivers header values as bytes
        template.sendBodyAndHeader("direct:flight_input", "New async request",
                "tripId", "trip-1".getBytes(StandardCharsets.UTF_8));

        kafkaOutput.assertIsSatisfied();
        Exchange sent = kafkaOutput.getExchanges().get(0);
        assertEquals("trip-1", sent.getIn().getHeader("tripId", String.class));
        String body = sent.getIn().getBody(String.class);
        assertFalse(body.contains("\n"), "The booking must stay on one log line");
        assertBooking(objectMapper.readTree(body));
    }

    private static void assertBooking(JsonNode booking) {
        assertTrue(booking.path("bookingId").isInt());
        assertFalse(booking.path("flight").asText().isEmpty());
        assertFalse(booking.path("startDate").asText().isEmpty());
        assertFalse(booking.path("endDate").asText().isEmpty());
        assertTrue(booking.path("price").asInt() > 0);
    }
}
