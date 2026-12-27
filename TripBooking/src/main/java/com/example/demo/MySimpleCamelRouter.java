package com.example.demo;

import java.util.Map;

import org.apache.camel.Exchange;
import org.apache.camel.ExchangePattern;
import org.apache.camel.LoggingLevel;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.model.dataformat.JsonLibrary;
import org.apache.camel.model.rest.RestBindingMode;
import org.apache.camel.processor.aggregate.ClosedCorrelationKeyException;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;

@Component
public class MySimpleCamelRouter extends RouteBuilder {
    /** Links the three Kafka responses to the request that caused them. The booking apps pass it through. */
    static final String TRIP_ID = "tripId";
    /** When the trip must be complete, in epoch milliseconds. The booking apps pass it through as well. */
    static final String TRIP_DEADLINE = "tripDeadline";

    private final ObjectMapper objectMapper;
    private long aggregationTimeout;

    public MySimpleCamelRouter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void configure() throws Exception {
        aggregationTimeout = Long.parseLong(
                getCamelContext().resolvePropertyPlaceholders("{{trip.aggregation.timeout}}"));

        restConfiguration()
                .component("servlet")
                .bindingMode(RestBindingMode.json)
                // Error responses are JSON as well
                .skipBindingOnErrorCode(false);

        onException(IllegalArgumentException.class)
                .handled(true)
                .process(exchange -> TripRoutes.setError(exchange, 400));

        rest()
                .get("/bookTrip").to("direct:bookTrip")
                .get("/asyncBookTrip").to("direct:asyncBookTrip");

        from("direct:bookTrip")
                .routeId("bookTrip-http")
                .routeDescription("This is demo service for demonstration telemetry aspects")
                .log(LoggingLevel.INFO, "New book trip request via HTTP")
                // All booking apps get the same dates and destination, also when the client sends none
                .process(exchange -> exchange.getIn().setHeader(Exchange.HTTP_QUERY,
                        TripRequest.fromQuery(exchange, objectMapper).toQuery()))
                .doTry()
                        .multicast(new MergeAggregationStrategy()).parallelProcessing().stopOnException()
                                .to("{{car.booking.url}}?bridgeEndpoint=true")
                                .to("{{flight.booking.url}}?bridgeEndpoint=true")
                                .to("{{hotel.booking.url}}?bridgeEndpoint=true")
                        .end()
                        .log(LoggingLevel.INFO,"Response: ${body}")
                        .unmarshal().json(JsonLibrary.Jackson)
                .endDoTry()
                .doCatch(Exception.class)
                        .log(LoggingLevel.ERROR, "Trip booking failed: ${exception.message}")
                        .removeHeaders("*")
                        .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(502))
                        .setBody(constant(Map.of("error", "A booking service is not available")))
                .end();

        // kafka based 
        from("direct:asyncBookTrip")
                .routeId("bookTrip-kafka-request")
                .routeDescription("This is demo service for demonstration telemetry aspects via Kafka")
                .setHeader(TRIP_ID, simple("${uuid}"))
                .process(exchange -> exchange.setProperty("request", TripRequest.fromQuery(exchange, objectMapper)
                        .toJson(exchange.getIn().getHeader(TRIP_ID, String.class), objectMapper)))
                // Only a sample answer: the booking apps store nothing
                .removeHeader(TripRoutes.OPERATION)
                .log(LoggingLevel.INFO, "New book trip request via Kafka, tripId=${header.tripId}")
                .setHeader(TRIP_DEADLINE, () -> System.currentTimeMillis() + aggregationTimeout)
                // Open the group now, so that a trip without any response is reported too
                .setBody(constant(null))
                .to(ExchangePattern.InOnly, "seda:tripAggregator")
                .setBody(exchangeProperty("request"))
                .multicast().parallelProcessing().stopOnException()
                        .to("kafka:car_input")
                        .to("kafka:flight_input")
                        .to("kafka:hotel_input")
                .end()
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(202))
                .setBody(exchange -> Map.of(
                        TRIP_ID, exchange.getIn().getHeader(TRIP_ID, String.class),
                        "status", "accepted"));

        from("kafka:car_output").routeId("bookTrip-kafka-car").to("seda:tripAggregator");
        from("kafka:flight_output").routeId("bookTrip-kafka-flight").to("seda:tripAggregator");
        from("kafka:hotel_output").routeId("bookTrip-kafka-hotel").to("seda:tripAggregator");

        // Kafka delivers header values as bytes, so convert the correlation key to a String
        from("seda:tripAggregator").routeId("bookTrip-kafka-response")
                .onException(ClosedCorrelationKeyException.class)
                        .handled(true)
                        .log(LoggingLevel.WARN, "Late book trip response ignored, tripId=${header.tripId}: ${body}")
                        .filter(simple("${headerAs(operation, String)} == 'book'"))
                                .setProperty(TRIP_ID, header(TRIP_ID).convertToString())
                                .to("direct:compensate")
                        .end()
                .end()
                .aggregate(header(TRIP_ID).convertToString(), new MergeAggregationStrategy())
                .ignoreInvalidCorrelationKeys()
                .closeCorrelationKeyOnCompletion(10_000)
                // The message that opens the group and three responses
                .completionSize(4)
                .completionTimeout(method(this, "millisUntilDeadline"))
                .choice()
                        .when(simple("${headerAs(operation, String)} == 'book'"))
                                .to("direct:completeAsyncTrip")
                        .when(simple("${exchangeProperty.CamelAggregatedCompletedBy} == 'timeout'"))
                                .log(LoggingLevel.WARN, "Incomplete book trip response, tripId=${exchangeProperty.CamelAggregatedCorrelationKey}, received only: ${body}")
                        .otherwise()
                                .log(LoggingLevel.INFO, "New book trip response, tripId=${exchangeProperty.CamelAggregatedCorrelationKey}: ${body}")
                .end();
    }

    /** Camel restarts the timeout with each response, so give it only the time that is left for the trip. */
    public long millisUntilDeadline(Exchange exchange) {
        String deadline = exchange.getIn().getHeader(TRIP_DEADLINE, String.class);
        return deadline == null
                ? aggregationTimeout
                : Math.max(1, Long.parseLong(deadline) - System.currentTimeMillis());
    }
}
