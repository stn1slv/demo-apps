package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

class AvailableCarsTest {
    private static final LocalDate START = LocalDate.now().plusDays(10);

    private final AvailableCars cars = new AvailableCars(10);

    @Test
    void bookingUsesTheRequestAndTheCheapestOffer() {
        BookingRequest request = request("trip-1", START, 2, null);
        Offer cheapest = cars.findOffers(request).get(0);

        Booking booking = cars.book(request);

        assertEquals(cheapest.car(), booking.car());
        assertEquals(cheapest.price(), booking.price());
        assertEquals("Rome", booking.destination());
        assertEquals(START, booking.startDate());
    }

    @Test
    void requestedOfferIsSoldOutOnlyOnTheSameDates() {
        String name = cars.findOffers(request(null, START, 1, null)).get(3).car();
        cars.book(request("trip-1", START, 30, name));

        assertThrows(NotAvailableException.class,
                () -> cars.book(request("trip-2", START.plusDays(1), 30, name)));
        assertEquals(name, cars.book(request("trip-3", START.plusDays(3), 30, name)).car());

        cars.cancel("trip-1");
        assertEquals(name, cars.book(request("trip-4", START, 30, name)).car());
    }

    @Test
    void repeatedRequestReturnsTheSameBooking() {
        BookingRequest request = request("trip-1", START, 1, null);

        assertEquals(cars.book(request), cars.book(request));
    }

    @Test
    void requestThatArrivesAfterItsCancellationIsRefused() {
        cars.cancel("trip-1");

        assertThrows(NotAvailableException.class, () -> cars.book(request("trip-1", START, 1, null)));
    }

    @Test
    void tooLargeGroupHasNoOffers() {
        assertTrue(cars.findOffers(request(null, START, 51, null)).isEmpty());
    }

    private static BookingRequest request(String tripId, LocalDate start, int travellers, String name) {
        return new BookingRequest(tripId, "Rome", start, start.plusDays(3), travellers, name);
    }
}
