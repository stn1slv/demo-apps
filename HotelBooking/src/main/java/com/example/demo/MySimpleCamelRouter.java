package com.example.demo;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.camel.Exchange;
import org.apache.camel.LoggingLevel;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.model.rest.RestBindingMode;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

@Component
public class MySimpleCamelRouter extends RouteBuilder {
    private final AvailableHotels hotels;
    private final ObjectMapper objectMapper;

    public MySimpleCamelRouter(AvailableHotels hotels, ObjectMapper objectMapper) {
        this.hotels = hotels;
        this.objectMapper = objectMapper;
    }

    @Override
    public void configure() throws Exception {
        restConfiguration()
                .component("servlet")
                .bindingMode(RestBindingMode.json)
                // Error responses are JSON as well
                .skipBindingOnErrorCode(false);

        onException(IllegalArgumentException.class, JsonProcessingException.class)
                .handled(true)
                .process(exchange -> setError(exchange, 400));
        onException(NotAvailableException.class)
                .handled(true)
                .process(exchange -> setError(exchange, 409));

        rest()
                .get("/bookHotel").to("direct:bookHotel");
        rest("/hotels")
                .get("/offers").to("direct:hotelOffers")
                .post("/bookings").to("direct:createHotelBooking")
                .delete("/bookings/{tripId}").to("direct:cancelHotelBooking");

        from("direct:bookHotel").routeId("bookHotel-http")
                .log(LoggingLevel.INFO, "New book hotel request with traceId=${header.x-b3-traceid}")
                .process(this::readQuery)
                .bean(hotels, "getAvailableHotel");

        from("direct:hotelOffers").routeId("hotelOffers-http")
                .process(this::readQuery)
                .log(LoggingLevel.INFO, "New hotel offers request: ${body}")
                .bean(hotels, "findOffers");

        from("direct:createHotelBooking").routeId("createHotelBooking-http")
                .process(this::readBody)
                .log(LoggingLevel.INFO, "New hotel booking request: ${body}")
                .bean(hotels, "book")
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(201));

        from("direct:cancelHotelBooking").routeId("cancelHotelBooking-http")
                .log(LoggingLevel.INFO, "Cancel hotel booking, tripId=${header.tripId}")
                .process(exchange -> hotels.cancel(exchange.getIn().getHeader("tripId", String.class)))
                .setBody(constant(null))
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(204));

        // kafka based: with the header operation=book the booking is stored, otherwise the answer is only a sample
        from("kafka:hotel_input").routeId("bookHotel-kafka")
                .log(LoggingLevel.INFO, "New book hotel request via Kafka topic")
                .unmarshal().json(BookingRequest.class)
                .choice()
                        .when(simple("${headerAs(operation, String)} == 'book'"))
                                .process(this::bookForReply)
                        .otherwise()
                                .bean(hotels, "getAvailableHotel")
                .end()
                .marshal().json()
                .to("kafka:hotel_output");
    }

    private void readQuery(Exchange exchange) {
        Map<String, Object> values = new HashMap<>();
        for (String name : List.of("destination", "startDate", "endDate", "travellers")) {
            values.put(name, exchange.getIn().getHeader(name, String.class));
        }
        exchange.getIn().setBody(objectMapper.convertValue(values, BookingRequest.class));
    }

    private void readBody(Exchange exchange) {
        Object body = exchange.getIn().getBody();
        exchange.getIn().setBody(objectMapper.convertValue(body == null ? Map.of() : body, BookingRequest.class));
    }

    /** Kafka has no status code, so the reply contains the one that an HTTP response would have. */
    private void bookForReply(Exchange exchange) {
        int status;
        Object body;
        try {
            body = hotels.book(exchange.getIn().getBody(BookingRequest.class));
            status = 201;
        } catch (NotAvailableException e) {
            body = Map.of("error", e.getMessage());
            status = 409;
        }
        exchange.getIn().setBody(Map.of("supplier", "hotel", "status", status, "body", body));
    }

    private static void setError(Exchange exchange, int status) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(
                exchange.getProperty(Exchange.EXCEPTION_CAUGHT, Exception.class));
        String message = cause instanceof JsonProcessingException json ? json.getOriginalMessage() : cause.getMessage();
        exchange.getIn().removeHeaders("*");
        exchange.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, status);
        exchange.getIn().setBody(Map.of("error", message));
    }
}
