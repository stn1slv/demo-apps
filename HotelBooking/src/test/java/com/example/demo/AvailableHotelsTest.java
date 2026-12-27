package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

class AvailableHotelsTest {
    private static final LocalDate START = LocalDate.now().plusDays(10);

    private final AvailableHotels hotels = new AvailableHotels(10);

    @Test
    void bookingUsesTheRequestAndTheCheapestOffer() {
        BookingRequest request = request("trip-1", START, 2, null);
        Offer cheapest = hotels.findOffers(request).get(0);

        Booking booking = hotels.book(request);

        assertEquals(cheapest.hotel(), booking.hotel());
        assertEquals(cheapest.price(), booking.price());
        assertEquals("Rome", booking.destination());
        assertEquals(START, booking.startDate());
    }

    @Test
    void requestedOfferIsSoldOutOnlyOnTheSameDates() {
        String name = hotels.findOffers(request(null, START, 1, null)).get(3).hotel();
        hotels.book(request("trip-1", START, 12, name));

        assertThrows(NotAvailableException.class,
                () -> hotels.book(request("trip-2", START.plusDays(1), 12, name)));
        assertEquals(name, hotels.book(request("trip-3", START.plusDays(3), 12, name)).hotel());

        hotels.cancel("trip-1");
        assertEquals(name, hotels.book(request("trip-4", START, 12, name)).hotel());
    }

    @Test
    void repeatedRequestReturnsTheSameBooking() {
        BookingRequest request = request("trip-1", START, 1, null);

        assertEquals(hotels.book(request), hotels.book(request));
    }

    @Test
    void requestThatArrivesAfterItsCancellationIsRefused() {
        hotels.cancel("trip-1");

        assertThrows(NotAvailableException.class, () -> hotels.book(request("trip-1", START, 1, null)));
    }

    @Test
    void tooLargeGroupHasNoOffers() {
        assertTrue(hotels.findOffers(request(null, START, 21, null)).isEmpty());
    }

    private static BookingRequest request(String tripId, LocalDate start, int travellers, String name) {
        return new BookingRequest(tripId, "Rome", start, start.plusDays(3), travellers, name);
    }
}
