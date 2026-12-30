package com.flowgrid.execution;

/** Explicit opt-in for a transient handler failure. Other exceptions are permanent. */
public final class RetryableTaskException extends Exception {
    public RetryableTaskException(String message) {
        super(message);
    }
}
