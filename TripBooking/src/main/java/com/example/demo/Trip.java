package com.example.demo;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record Trip(
        String tripId,
        Status status,
        TripRequest request,
        Map<String, JsonNode> bookings,
        Integer totalPrice,
        String error) {

    public enum Status {
        /** Waiting for the Kafka responses of the booking apps. */
        PENDING,
        CONFIRMED,
        /** A booking app has nothing available. */
        REJECTED,
        /** A booking app did not answer correctly or in time. */
        FAILED,
        CANCELLED
    }

    Trip withStatus(Status newStatus) {
        return new Trip(tripId, newStatus, request, bookings, totalPrice, error);
    }
}
