package com.example.demo;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Offers and bookings, kept in memory. One room for two people. */
@Component
public class AvailableHotels {
    /** Price per night before the destination factor. */
    private static final Map<String, Integer> RATES = Map.ofEntries(
            Map.entry("Four Seasons", 320),
            Map.entry("Sheraton", 165),
            Map.entry("The Ritz", 350),
            Map.entry("Marriott", 170),
            Map.entry("Hilton", 160),
            Map.entry("Accor", 95),
            Map.entry("Hyatt", 180),
            Map.entry("Radisson", 120)
    );

    private final int stock;
    private final AtomicInteger lastBookingId = new AtomicInteger(ThreadLocalRandom.current().nextInt(1000));
    /** A trip has at most one hotel booking, so the trip ID is the key. */
    private final Map<String, Booking> bookings = new HashMap<>();
    /** Remembered, so that a booking request that arrives after its cancellation is refused. */
    private final Set<String> cancelledTrips = new HashSet<>();

    /** @param stock number of rooms of each hotel per destination and day */
    public AvailableHotels(@Value("${hotel.stock}") int stock) {
        this.stock = stock;
    }

    /** A random booking that is not stored and does not use the stock, so load tests never run out of rooms. */
    public Booking getAvailableHotel(BookingRequest request) {
        List<String> names = List.copyOf(RATES.keySet());
        String name = names.get(ThreadLocalRandom.current().nextInt(names.size()));
        return newBooking(name, price(RATES.get(name), request), request);
    }

    /** All offers with enough rooms for the request, the cheapest first. */
    public synchronized List<Offer> findOffers(BookingRequest request) {
        return RATES.entrySet().stream()
                .map(entry -> {
                    String name = entry.getKey();
                    return new Offer(name, price(entry.getValue(), request), stock - used(name, request));
                })
                .filter(offer -> offer.available() >= units(request.travellers()))
                .sorted(Comparator.comparingInt(Offer::price).thenComparing(Offer::hotel))
                .toList();
    }

    /** Books the requested hotel, or the cheapest one. A repeated request returns the same booking. */
    public synchronized Booking book(BookingRequest request) {
        if (request.tripId() == null || request.tripId().isBlank()) {
            throw new IllegalArgumentException("tripId is required");
        }
        if (cancelledTrips.contains(request.tripId())) {
            throw new NotAvailableException("Trip " + request.tripId() + " is already cancelled");
        }
        return bookings.computeIfAbsent(request.tripId(), id -> findOffers(request).stream()
                .filter(offer -> request.hotel() == null || request.hotel().equalsIgnoreCase(offer.hotel()))
                .findFirst()
                .map(offer -> newBooking(offer.hotel(), offer.price(), request))
                .orElseThrow(() -> new NotAvailableException("No hotel available for " + request.travellers()
                        + " travellers in " + request.destination())));
    }

    /** Safe to repeat, and safe for a trip that has no booking here. */
    public synchronized void cancel(String tripId) {
        cancelledTrips.add(tripId);
        bookings.remove(tripId);
    }

    private Booking newBooking(String name, int price, BookingRequest request) {
        return new Booking(lastBookingId.incrementAndGet(), name, request.destination(),
                request.startDate(), request.endDate(), request.travellers(), price);
    }

    private static int price(int rate, BookingRequest request) {
        long days = ChronoUnit.DAYS.between(request.startDate(), request.endDate());
        // Each destination has its own constant price level, from 0.8 to 1.4
        double level = 0.8 + Math.floorMod(request.destination().toLowerCase().hashCode(), 61) / 100.0;
        return (int) Math.round(rate * days * units(request.travellers()) * level);
    }

    private static int units(int travellers) {
        return (travellers + 1) / 2;
    }

    /** The highest number of rooms in use on any day of the requested period. */
    private int used(String name, BookingRequest request) {
        List<Booking> sameOffer = bookings.values().stream()
                .filter(booking -> booking.hotel().equals(name)
                        && booking.destination().equalsIgnoreCase(request.destination()))
                .toList();
        return request.startDate().datesUntil(request.endDate())
                .mapToInt(day -> sameOffer.stream()
                        .filter(booking -> isActive(booking, day))
                        .mapToInt(booking -> units(booking.travellers()))
                        .sum())
                .max().orElse(0);
    }

    private static boolean isActive(Booking booking, LocalDate day) {
        return !day.isBefore(booking.startDate()) && day.isBefore(booking.endDate());
    }
}
