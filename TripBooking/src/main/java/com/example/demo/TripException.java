package com.example.demo;

/** A problem that is reported to the client with the given HTTP status code. */
public class TripException extends RuntimeException {
    private final int status;

    public TripException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }
}
