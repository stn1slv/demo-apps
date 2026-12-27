package com.example.demo;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.apache.camel.Exchange;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * What to book. Missing values are filled with random ones, so an empty request is valid.
 * A missing car, flight or hotel means the cheapest one.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TripRequest(
        String destination,
        LocalDate startDate,
        LocalDate endDate,
        Integer travellers,
        String car,
        String flight,
        String hotel) {

    private static final List<String> DESTINATIONS = List.of("Barcelona", "Berlin", "Lisbon", "London", "Paris", "Prague", "Rome", "Vienna");

    public TripRequest {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        if (destination == null || destination.isBlank()) {
            destination = DESTINATIONS.get(random.nextInt(DESTINATIONS.size()));
        }
        if (startDate == null) {
            if (endDate != null) {
                throw new IllegalArgumentException("startDate is required when endDate is set");
            }
            startDate = LocalDate.now().plusDays(random.nextInt(1, 31));
        }
        if (endDate == null) {
            endDate = startDate.plusDays(random.nextInt(1, 15));
        }
        if (travellers == null) {
            travellers = random.nextInt(1, 5);
        }
        if (startDate.isBefore(LocalDate.now())) {
            throw new IllegalArgumentException("startDate must not be in the past");
        }
        if (!endDate.isAfter(startDate) || endDate.isAfter(startDate.plusYears(1))) {
            throw new IllegalArgumentException("endDate must be after startDate, and at most one year later");
        }
        if (travellers < 1 || travellers > 500) {
            throw new IllegalArgumentException("travellers must be from 1 to 500");
        }
    }

    static TripRequest fromQuery(Exchange exchange, ObjectMapper objectMapper) {
        Map<String, Object> values = new HashMap<>();
        for (String name : List.of("destination", "startDate", "endDate", "travellers")) {
            values.put(name, exchange.getIn().getHeader(name, String.class));
        }
        return objectMapper.convertValue(values, TripRequest.class);
    }

    String toQuery() {
        return "destination=" + URLEncoder.encode(destination, StandardCharsets.UTF_8)
                + "&startDate=" + startDate + "&endDate=" + endDate + "&travellers=" + travellers;
    }

    String toJson(String tripId, ObjectMapper objectMapper) {
        return objectMapper.<ObjectNode>valueToTree(this).put("tripId", tripId).toString();
    }
}
