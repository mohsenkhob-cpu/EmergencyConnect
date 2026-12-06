package com.rahyab.next;

/** Bounded grace for transient HTTPS failure while the native tunnel is still alive. */
final class NativeHealthPolicy {
    private int failures;

    int failures() { return failures; }
    void reset() { failures = 0; }

    /** Milliseconds to retry, or zero when persistent failure warrants teardown. */
    long record(boolean reachable) {
        if (reachable) {
            reset();
            return 30_000L;
        }
        return switch (++failures) {
            case 1 -> 5_000L;
            case 2 -> 10_000L;
            default -> 0L;
        };
    }
}
