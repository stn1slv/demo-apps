package com.example.demo;

import java.time.LocalDate;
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

/** Offers and bookings, kept in memory. One seat per person. */
@Component
public class AvailableFlights {
    /** Return ticket price before the destination factor. */
    private static final Map<String, Integer> RATES = Map.ofEntries(
            Map.entry("American Airlines", 190),
            Map.entry("Delta Air Lines", 195),
            Map.entry("Lufthansa", 170),
            Map.entry("United Airlines", 185),
            Map.entry("Air France–KLM", 165),
            Map.entry("IAG", 160),
            Map.entry("Southwest Airlines", 120),
            Map.entry("China Southern Airlines", 150),
            Map.entry("All Nippon Airways", 210),
            Map.entry("China Eastern Airlines", 145),
            Map.entry("Ryanair", 60),
            Map.entry("Air China", 155),
            Map.entry("British Airways", 175),
            Map.entry("Emirates", 240),
            Map.entry("Turkish Airlines", 140),
            Map.entry("Qatar Airways", 230)
    );

    private final int stock;
    private final AtomicInteger lastBookingId = new AtomicInteger(ThreadLocalRandom.current().nextInt(1000));
    /** A trip has at most one flight booking, so the trip ID is the key. */
    private final Map<String, Booking> bookings = new HashMap<>();
    /** Remembered, so that a booking request that arrives after its cancellation is refused. */
    private final Set<String> cancelledTrips = new HashSet<>();

    /** @param stock number of seats of each flight per destination and day */
    public AvailableFlights(@Value("${flight.stock}") int stock) {
        this.stock = stock;
    }

    /** A random booking that is not stored and does not use the stock, so load tests never run out of seats. */
    public Booking getAvailableFlight(BookingRequest request) {
        List<String> names = List.copyOf(RATES.keySet());
        String name = names.get(ThreadLocalRandom.current().nextInt(names.size()));
        return newBooking(flightName(name, request.destination()), price(RATES.get(name), request), request);
    }

    /** All offers with enough seats for the request, the cheapest first. */
    public synchronized List<Offer> findOffers(BookingRequest request) {
        return RATES.entrySet().stream()
                .map(entry -> {
                    String name = flightName(entry.getKey(), request.destination());
                    return new Offer(name, price(entry.getValue(), request), stock - used(name, request));
                })
                .filter(offer -> offer.available() >= units(request.travellers()))
                .sorted(Comparator.comparingInt(Offer::price).thenComparing(Offer::flight))
                .toList();
    }

    /** Books the requested flight, or the cheapest one. A repeated request returns the same booking. */
    public synchronized Booking book(BookingRequest request) {
        if (request.tripId() == null || request.tripId().isBlank()) {
            throw new IllegalArgumentException("tripId is required");
        }
        if (cancelledTrips.contains(request.tripId())) {
            throw new NotAvailableException("Trip " + request.tripId() + " is already cancelled");
        }
        return bookings.computeIfAbsent(request.tripId(), id -> findOffers(request).stream()
                .filter(offer -> request.flight() == null || request.flight().equalsIgnoreCase(offer.flight()))
                .findFirst()
                .map(offer -> newBooking(offer.flight(), offer.price(), request))
                .orElseThrow(() -> new NotAvailableException("No flight available for " + request.travellers()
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
        // Each destination has its own constant price level, from 0.8 to 1.4
        double level = 0.8 + Math.floorMod(request.destination().toLowerCase().hashCode(), 61) / 100.0;
        return (int) Math.round(rate * units(request.travellers()) * level);
    }

    private static int units(int travellers) {
        return travellers;
    }

    /** The highest number of seats in use on any day of the requested period. */
    private int used(String name, BookingRequest request) {
        List<Booking> sameOffer = bookings.values().stream()
                .filter(booking -> booking.flight().equals(name)
                        && booking.destination().equalsIgnoreCase(request.destination()))
                .toList();
        return request.startDate().datesUntil(request.endDate())
                .mapToInt(day -> sameOffer.stream()
                        .filter(booking -> isActive(booking, day))
                        .mapToInt(booking -> units(booking.travellers()))
                        .sum())
                .max().orElse(0);
    }

    /** An airline always has the same flight number for a destination. */
    private static String flightName(String airline, String destination) {
        return airline + " " + (100 + Math.floorMod((airline + destination.toLowerCase()).hashCode(), 900));
    }

    private static boolean isActive(Booking booking, LocalDate day) {
        return !day.isBefore(booking.startDate()) && day.isBefore(booking.endDate());
    }
}
