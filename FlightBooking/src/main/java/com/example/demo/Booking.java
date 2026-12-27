package com.example.demo;

import java.time.LocalDate;

public record Booking(
        int bookingId,
        String flight,
        String destination,
        LocalDate startDate,
        LocalDate endDate,
        int travellers,
        int price) {
}
