package com.example.demo;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/** What to book. Missing values are filled with random ones, so an empty request is valid. */
public record BookingRequest(
        String tripId,
        String destination,
        LocalDate startDate,
        LocalDate endDate,
        Integer travellers,
        String flight) {

    private static final List<String> DESTINATIONS = List.of("Barcelona", "Berlin", "Lisbon", "London", "Paris", "Prague", "Rome", "Vienna");

    public BookingRequest {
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
        if (!endDate.isAfter(startDate) || endDate.isAfter(startDate.plusYears(1))) {
            throw new IllegalArgumentException("endDate must be after startDate, and at most one year later");
        }
        if (travellers < 1 || travellers > 500) {
            throw new IllegalArgumentException("travellers must be from 1 to 500");
        }
    }
}
