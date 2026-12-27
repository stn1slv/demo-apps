package com.example.demo;

import com.fasterxml.jackson.databind.JsonNode;

/** The answer of one booking app, over HTTP or Kafka. The status is an HTTP status code, or 0 without any answer. */
public record Reply(String supplier, int status, JsonNode body) {

    boolean isSuccessful() {
        return status >= 200 && status < 300;
    }

    /** A booking app confirms a booking only if it also sends the booking. */
    boolean isBooking() {
        return isSuccessful() && body != null && body.isObject();
    }

    boolean isRefused() {
        return status == 409;
    }

    String error() {
        String message = body == null ? "" : body.path("error").asText();
        return supplier + ": " + (message.isEmpty() ? "no valid answer" : message);
    }
}
