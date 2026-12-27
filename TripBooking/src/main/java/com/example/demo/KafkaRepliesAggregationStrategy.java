package com.example.demo;

import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.camel.AggregationStrategy;
import org.apache.camel.Exchange;

/**
 * Collects one reply per booking app as a JSON array. Kafka can deliver a message more than once, so a repeated reply
 * of the same app is ignored and does not count.
 */
public class KafkaRepliesAggregationStrategy implements AggregationStrategy {
    /** Header with the name of the booking app. The message that opens the group does not have it. */
    static final String SUPPLIER = "supplier";
    private static final String REPLIES = "tripReplies";

    @Override
    public Exchange aggregate(Exchange oldExchange, Exchange newExchange) {
        Exchange trip = oldExchange == null ? newExchange : oldExchange;
        if (oldExchange == null) {
            trip.setProperty(REPLIES, new LinkedHashMap<String, String>());
        }
        String supplier = newExchange.getIn().getHeader(SUPPLIER, String.class);
        if (supplier != null) {
            replies(trip).putIfAbsent(supplier, newExchange.getIn().getBody(String.class));
        }
        return trip;
    }

    @Override
    public void onCompletion(Exchange trip) {
        trip.getIn().setBody("[" + String.join(", ", replies(trip).values()) + "]");
    }

    static boolean isComplete(Exchange trip) {
        return replies(trip).keySet().containsAll(Trips.SUPPLIERS);
    }

    /** The received replies by booking app, as text. A reply can be invalid or null. */
    @SuppressWarnings("unchecked")
    static Map<String, String> replies(Exchange trip) {
        return trip.getProperty(REPLIES, Map.class);
    }
}
