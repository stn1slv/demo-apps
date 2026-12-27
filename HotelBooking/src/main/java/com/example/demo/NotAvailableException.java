package com.example.demo;

/** The request is valid, but it cannot be booked. */
public class NotAvailableException extends RuntimeException {
    public NotAvailableException(String message) {
        super(message);
    }
}
