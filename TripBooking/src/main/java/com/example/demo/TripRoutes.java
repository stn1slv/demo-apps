package com.example.demo;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.camel.Exchange;
import org.apache.camel.ExchangePattern;
import org.apache.camel.LoggingLevel;
import org.apache.camel.Message;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.processor.aggregate.GroupedBodyAggregationStrategy;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Search, create, read and cancel trips. If one booking app cannot confirm its part of a trip, the bookings in the
 * other apps are cancelled (Saga pattern).
 */
@Component
public class TripRoutes extends RouteBuilder {
    /** Kafka header. Without the value "book", the booking apps answer with a sample and store nothing. */
    static final String OPERATION = "operation";
    static final String BOOK = "book";

    /** The headers can be replaced by the calls to the booking apps, so the routes keep the trip ID in a property. */
    private static final String TRIP_ID = MySimpleCamelRouter.TRIP_ID;

    private final Trips trips;
    private final ObjectMapper objectMapper;

    public TripRoutes(Trips trips, ObjectMapper objectMapper) {
        this.trips = trips;
        this.objectMapper = objectMapper;
    }

    @Override
    public void configure() throws Exception {
        onException(IllegalArgumentException.class, JsonProcessingException.class)
                .handled(true)
                .process(exchange -> setError(exchange, 400));
        onException(TripException.class)
                .handled(true)
                .process(exchange -> setError(exchange,
                        exchange.getProperty(Exchange.EXCEPTION_CAUGHT, TripException.class).getStatus()));

        rest("/trips")
                .get().to("direct:listTrips")
                .get("/offers").to("direct:findOffers")
                .get("/{tripId}").to("direct:getTrip")
                .post().to("direct:createTrip")
                .delete("/{tripId}").to("direct:cancelTrip");

        from("direct:listTrips").routeId("listTrips")
                .setBody(exchange -> trips.list());

        from("direct:getTrip").routeId("getTrip")
                .setBody(exchange -> trips.get(exchange.getIn().getHeader(TRIP_ID, String.class)));

        from("direct:findOffers").routeId("findOffers")
                .process(exchange -> exchange.setProperty("request", TripRequest.fromQuery(exchange, objectMapper)))
                .log(LoggingLevel.INFO, "New offers request: ${exchangeProperty.request}")
                .process(exchange -> prepareCall(exchange, "GET", "/offers",
                        exchange.getProperty("request", TripRequest.class).toQuery(), null))
                .to("direct:callSuppliers")
                .process(this::setOffers);

        from("direct:createTrip").routeId("createTrip")
                .process(this::createTrip)
                .log(LoggingLevel.INFO, "New trip ${exchangeProperty.tripId}: ${exchangeProperty.trip.request}")
                .choice()
                        .when(header("async").isEqualTo("true"))
                                .to("direct:createTripAsync")
                        .otherwise()
                                .to("direct:createTripSync")
                .end();

        from("direct:createTripSync").routeId("createTrip-http")
                .process(exchange -> prepareCall(exchange, "POST", "/bookings", null, supplierRequest(exchange)))
                .to("direct:callSuppliers")
                .to("direct:completeTrip")
                .process(exchange -> setTrip(exchange, statusCode(currentTrip(exchange))));

        // The replies arrive in the route bookTrip-kafka-response, which continues with direct:completeAsyncTrip
        from("direct:createTripAsync").routeId("createTrip-kafka")
                .doTry()
                        .process(this::prepareKafkaRequest)
                        .setBody(constant(null))
                        .to(ExchangePattern.InOnly, "seda:tripAggregator")
                        .setBody(this::supplierRequest)
                        .multicast().parallelProcessing().stopOnException()
                                .to("kafka:car_input")
                                .to("kafka:flight_input")
                                .to("kafka:hotel_input")
                        .end()
                        .process(exchange -> setTrip(exchange, 202))
                .endDoTry()
                .doCatch(Exception.class)
                        .log(LoggingLevel.ERROR, "Trip ${exchangeProperty.tripId} not sent to Kafka: ${exception.message}")
                        .setBody(constant(List.of()))
                        .to("direct:completeTrip")
                        .process(exchange -> setTrip(exchange, 502))
                .end();

        from("direct:completeAsyncTrip").routeId("completeAsyncTrip")
                .setProperty(TRIP_ID, exchangeProperty(Exchange.AGGREGATED_CORRELATION_KEY))
                .process(exchange -> exchange.getIn().setBody(
                        KafkaRepliesAggregationStrategy.replies(exchange).entrySet().stream()
                                .map(reply -> readKafkaReply(tripId(exchange), reply.getKey(), reply.getValue()))
                                .toList()))
                .to("direct:completeTrip");

        // Body: list of replies
        from("direct:completeTrip").routeId("completeTrip")
                .process(exchange -> trips.complete(tripId(exchange), replies(exchange)))
                .to("direct:compensate");

        // Also called for replies that arrive after the deadline
        from("direct:compensate").routeId("compensateTrip")
                .filter(exchange -> trips.mustNotHaveBookings(tripId(exchange)))
                        .log(LoggingLevel.WARN, "Trip ${exchangeProperty.tripId} is not confirmed, cancelling its bookings")
                        .to("direct:cancelBookings")
                        .filter(exchange -> !replies(exchange).stream().allMatch(Reply::isSuccessful))
                                .log(LoggingLevel.ERROR, "Trip ${exchangeProperty.tripId}: not all bookings are cancelled, repeat with DELETE /camel/trips/${exchangeProperty.tripId}")
                        .end()
                .end();

        from("direct:cancelTrip").routeId("cancelTrip")
                .setProperty(TRIP_ID, header(TRIP_ID))
                .log(LoggingLevel.INFO, "Cancel trip ${exchangeProperty.tripId}")
                .process(exchange -> trips.checkCanBeCancelled(tripId(exchange)))
                .to("direct:cancelBookings")
                .process(exchange -> trips.cancelled(tripId(exchange), replies(exchange)))
                .process(exchange -> setTrip(exchange, 200));

        from("direct:cancelBookings").routeId("cancelBookings")
                .process(exchange -> prepareCall(exchange, "DELETE", "/bookings/" + tripId(exchange), null, null))
                .to("direct:callSuppliers");

        // Calls all booking apps at the same time. The result is a list with one reply per app, also after an error.
        from("direct:callSuppliers").routeId("callSuppliers")
                .split(constant(Trips.SUPPLIERS), new GroupedBodyAggregationStrategy()).parallelProcessing()
                        .setProperty("supplier", body())
                        .process(this::setCall)
                        .doTry()
                                .toD("${exchangeProperty.supplierUrl}?bridgeEndpoint=true&throwExceptionOnFailure=false")
                                .process(this::readReply)
                        .doCatch(Exception.class)
                                .log(LoggingLevel.ERROR, "No valid answer from the ${exchangeProperty.supplier} booking app: ${exception.message}")
                                .setBody(exchange -> new Reply(exchange.getProperty("supplier", String.class), 0, null))
                        .end()
                .end();
    }

    private static void prepareCall(Exchange exchange, String method, String path, String query, String body) {
        exchange.setProperty("callMethod", method);
        exchange.setProperty("callPath", path);
        exchange.setProperty("callQuery", query);
        exchange.setProperty("callBody", body);
    }

    private void setCall(Exchange exchange) {
        String supplier = exchange.getProperty("supplier", String.class);
        exchange.setProperty("supplierUrl",
                exchange.getContext().resolvePropertyPlaceholders("{{" + supplier + ".service.url}}"));
        Message message = exchange.getIn();
        message.removeHeaders("*");
        message.setHeader(Exchange.HTTP_METHOD, exchange.getProperty("callMethod"));
        message.setHeader(Exchange.HTTP_PATH, exchange.getProperty("callPath"));
        message.setHeader(Exchange.HTTP_QUERY, exchange.getProperty("callQuery"));
        message.setHeader(Exchange.CONTENT_TYPE, "application/json");
        message.setBody(exchange.getProperty("callBody"));
    }

    private void readReply(Exchange exchange) throws Exception {
        Message message = exchange.getMessage();
        int status = message.getHeader(Exchange.HTTP_RESPONSE_CODE, Integer.class);
        JsonNode body = null;
        if (status != 204) {
            try (InputStream stream = message.getBody(InputStream.class)) {
                body = objectMapper.readTree(stream);
            }
        }
        message.setBody(new Reply(exchange.getProperty("supplier", String.class), status, body));
    }

    /** An invalid reply counts as a failure, so that the trip is completed and its bookings are cancelled. */
    private Reply readKafkaReply(String tripId, String supplier, String json) {
        try {
            Reply reply = objectMapper.readValue(json, Reply.class);
            return new Reply(supplier, reply.status(), reply.body());
        } catch (Exception e) {
            log.error("Trip {}: no valid Kafka reply from the {} booking app: {}", tripId, supplier, e.getMessage());
            return new Reply(supplier, 0, null);
        }
    }

    private void createTrip(Exchange exchange) {
        Object body = exchange.getIn().getBody();
        Trip trip = trips.create(objectMapper.convertValue(body == null ? Map.of() : body, TripRequest.class));
        exchange.setProperty("trip", trip);
        exchange.setProperty(TRIP_ID, trip.tripId());
    }

    private String supplierRequest(Exchange exchange) {
        return exchange.getProperty("trip", Trip.class).request().toJson(tripId(exchange), objectMapper);
    }

    private void prepareKafkaRequest(Exchange exchange) {
        exchange.getIn().removeHeaders("*");
        exchange.getIn().setHeader(TRIP_ID, tripId(exchange));
        exchange.getIn().setHeader(OPERATION, BOOK);
        exchange.getIn().setHeader(MySimpleCamelRouter.TRIP_DEADLINE,
                System.currentTimeMillis() + Long.parseLong(
                        exchange.getContext().resolvePropertyPlaceholders("{{trip.aggregation.timeout}}")));
    }

    private void setOffers(Exchange exchange) {
        List<Reply> replies = replies(exchange);
        List<Reply> failed = replies.stream().filter(reply -> !reply.isSuccessful()).toList();
        if (!failed.isEmpty()) {
            throw new TripException(502, failed.stream().map(Reply::error).collect(Collectors.joining("; ")));
        }
        Map<String, Object> offers = new LinkedHashMap<>();
        offers.put("request", exchange.getProperty("request"));
        replies.forEach(reply -> offers.put(reply.supplier() + "s", reply.body()));
        setResponse(exchange, 200, offers);
    }

    private static int statusCode(Trip trip) {
        return switch (trip.status()) {
            case CONFIRMED -> 201;
            case REJECTED -> 409;
            default -> 502;
        };
    }

    private Trip currentTrip(Exchange exchange) {
        return trips.get(tripId(exchange));
    }

    private void setTrip(Exchange exchange, int status) {
        Trip trip = currentTrip(exchange);
        setResponse(exchange, status, trip);
        exchange.getIn().setHeader("Location", "/camel/trips/" + trip.tripId());
    }

    private static void setResponse(Exchange exchange, int status, Object body) {
        exchange.getIn().removeHeaders("*");
        exchange.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, status);
        exchange.getIn().setBody(body);
    }

    static void setError(Exchange exchange, int status) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(
                exchange.getProperty(Exchange.EXCEPTION_CAUGHT, Exception.class));
        String message = cause instanceof JsonProcessingException json ? json.getOriginalMessage() : cause.getMessage();
        setResponse(exchange, status, Map.of("error", message));
    }

    private static String tripId(Exchange exchange) {
        return exchange.getProperty(TRIP_ID, String.class);
    }

    @SuppressWarnings("unchecked")
    private static List<Reply> replies(Exchange exchange) {
        return exchange.getIn().getBody(List.class);
    }
}
