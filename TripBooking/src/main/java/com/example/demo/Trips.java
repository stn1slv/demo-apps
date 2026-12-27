package com.example.demo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.example.demo.Trip.Status;
import com.fasterxml.jackson.databind.JsonNode;

/** All trips and their state, kept in memory. */
@Component
public class Trips {
    /** The booking apps that must all confirm a trip. */
    static final List<String> SUPPLIERS = List.of("car", "flight", "hotel");

    private final Map<String, Trip> trips = new LinkedHashMap<>();

    public synchronized Trip create(TripRequest request) {
        Trip trip = new Trip(UUID.randomUUID().toString(), Status.PENDING, request, null, null, null);
        trips.put(trip.tripId(), trip);
        return trip;
    }

    public synchronized Trip get(String tripId) {
        Trip trip = trips.get(tripId);
        if (trip == null) {
            throw new TripException(404, "There is no trip " + tripId);
        }
        return trip;
    }

    public synchronized List<Trip> list() {
        return List.copyOf(trips.values());
    }

    /** Only a pending trip changes its state here, so repeated or late replies have no effect. */
    public synchronized void complete(String tripId, List<Reply> replies) {
        trips.computeIfPresent(tripId, (id, trip) -> trip.status() == Status.PENDING ? completed(trip, replies) : trip);
    }

    private static Trip completed(Trip trip, List<Reply> replies) {
        List<Reply> failed = replies.stream().filter(reply -> !reply.isSuccessful()).toList();
        Map<String, JsonNode> bookings = new LinkedHashMap<>();
        replies.stream().filter(Reply::isSuccessful).forEach(reply -> bookings.put(reply.supplier(), reply.body()));
        if (failed.isEmpty() && bookings.keySet().containsAll(SUPPLIERS)) {
            int totalPrice = bookings.values().stream().mapToInt(booking -> booking.path("price").asInt()).sum();
            return new Trip(trip.tripId(), Status.CONFIRMED, trip.request(), bookings, totalPrice, null);
        }
        Status status = failed.stream().anyMatch(Reply::isRefused) ? Status.REJECTED : Status.FAILED;
        String error = failed.isEmpty()
                ? "Only " + bookings.size() + " of " + SUPPLIERS.size() + " booking apps answered in time"
                : failed.stream().map(Reply::error).collect(Collectors.joining("; "));
        return new Trip(trip.tripId(), status, trip.request(), null, null, error);
    }

    /**
     * True if no booking app may keep a booking for this trip. This includes unknown trips: after a restart,
     * nobody could cancel their bookings later.
     */
    public synchronized boolean mustNotHaveBookings(String tripId) {
        Trip trip = trips.get(tripId);
        return trip == null || (trip.status() != Status.PENDING && trip.status() != Status.CONFIRMED);
    }

    public synchronized void checkCanBeCancelled(String tripId) {
        if (get(tripId).status() == Status.PENDING) {
            throw new TripException(409, "Trip " + tripId + " is still pending");
        }
    }

    /** A rejected or failed trip keeps its state: the client may repeat the cancellation of its bookings. */
    public synchronized Trip cancelled(String tripId, List<Reply> replies) {
        List<Reply> failed = replies.stream().filter(reply -> !reply.isSuccessful()).toList();
        if (!failed.isEmpty()) {
            throw new TripException(502, "Not all bookings are cancelled, please repeat the request. "
                    + failed.stream().map(Reply::error).collect(Collectors.joining("; ")));
        }
        return trips.computeIfPresent(tripId,
                (id, trip) -> trip.status() == Status.CONFIRMED ? trip.withStatus(Status.CANCELLED) : trip);
    }
}
