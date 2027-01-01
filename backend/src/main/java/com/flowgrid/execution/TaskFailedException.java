package com.flowgrid.execution;

/** A failure whose reason is safe to store and show to users. Messages of other exceptions are never exposed. */
public final class TaskFailedException extends Exception {
    private final boolean retryable;

    public TaskFailedException(String reason, boolean retryable) {
        super(reason);
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }
}
