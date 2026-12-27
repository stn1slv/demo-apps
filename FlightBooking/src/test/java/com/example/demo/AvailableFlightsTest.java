package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

class AvailableFlightsTest {
    private static final LocalDate START = LocalDate.now().plusDays(10);

    private final AvailableFlights flights = new AvailableFlights(150);

    @Test
    void bookingUsesTheRequestAndTheCheapestOffer() {
        BookingRequest request = request("trip-1", START, 2, null);
        Offer cheapest = flights.findOffers(request).get(0);

        Booking booking = flights.book(request);

        assertEquals(cheapest.flight(), booking.flight());
        assertEquals(cheapest.price(), booking.price());
        assertEquals("Rome", booking.destination());
        assertEquals(START, booking.startDate());
    }

    @Test
    void requestedOfferIsSoldOutOnlyOnTheSameDates() {
        String name = flights.findOffers(request(null, START, 1, null)).get(3).flight();
        flights.book(request("trip-1", START, 100, name));

        assertThrows(NotAvailableException.class,
                () -> flights.book(request("trip-2", START.plusDays(1), 100, name)));
        assertEquals(name, flights.book(request("trip-3", START.plusDays(3), 100, name)).flight());

        flights.cancel("trip-1");
        assertEquals(name, flights.book(request("trip-4", START, 100, name)).flight());
    }

    @Test
    void repeatedRequestReturnsTheSameBooking() {
        BookingRequest request = request("trip-1", START, 1, null);

        assertEquals(flights.book(request), flights.book(request));
    }

    @Test
    void requestThatArrivesAfterItsCancellationIsRefused() {
        flights.cancel("trip-1");

        assertThrows(NotAvailableException.class, () -> flights.book(request("trip-1", START, 1, null)));
    }

    @Test
    void tooLargeGroupHasNoOffers() {
        assertTrue(flights.findOffers(request(null, START, 151, null)).isEmpty());
    }

    private static BookingRequest request(String tripId, LocalDate start, int travellers, String name) {
        return new BookingRequest(tripId, "Rome", start, start.plusDays(3), travellers, name);
    }
}
