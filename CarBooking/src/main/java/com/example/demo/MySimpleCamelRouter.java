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
    private final AvailableCars cars;
    private final ObjectMapper objectMapper;

    public MySimpleCamelRouter(AvailableCars cars, ObjectMapper objectMapper) {
        this.cars = cars;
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
                .get("/bookCar").to("direct:bookCar");
        rest("/cars")
                .get("/offers").to("direct:carOffers")
                .post("/bookings").to("direct:createCarBooking")
                .delete("/bookings/{tripId}").to("direct:cancelCarBooking");

        from("direct:bookCar").routeId("bookCar-http")
                .log(LoggingLevel.INFO, "New book car request with traceId=${header.x-b3-traceid}")
                .process(this::readQuery)
                .bean(cars, "getAvailableCar");

        from("direct:carOffers").routeId("carOffers-http")
                .process(this::readQuery)
                .log(LoggingLevel.INFO, "New car offers request: ${body}")
                .bean(cars, "findOffers");

        from("direct:createCarBooking").routeId("createCarBooking-http")
                .process(this::readBody)
                .log(LoggingLevel.INFO, "New car booking request: ${body}")
                .bean(cars, "book")
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(201));

        from("direct:cancelCarBooking").routeId("cancelCarBooking-http")
                .log(LoggingLevel.INFO, "Cancel car booking, tripId=${header.tripId}")
                .process(exchange -> cars.cancel(exchange.getIn().getHeader("tripId", String.class)))
                .setBody(constant(null))
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(204));

        // kafka based: with the header operation=book the booking is stored, otherwise the answer is only a sample
        from("kafka:car_input").routeId("bookCar-kafka")
                .log(LoggingLevel.INFO, "New book car request via Kafka topic")
                .unmarshal().json(BookingRequest.class)
                .choice()
                        .when(simple("${headerAs(operation, String)} == 'book'"))
                                .process(this::bookForReply)
                        .otherwise()
                                .bean(cars, "getAvailableCar")
                .end()
                .marshal().json()
                .to("kafka:car_output");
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
            body = cars.book(exchange.getIn().getBody(BookingRequest.class));
            status = 201;
        } catch (NotAvailableException e) {
            body = Map.of("error", e.getMessage());
            status = 409;
        }
        exchange.getIn().setBody(Map.of("supplier", "car", "status", status, "body", body));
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
