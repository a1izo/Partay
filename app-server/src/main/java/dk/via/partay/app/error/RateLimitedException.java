package dk.via.partay.app.error;

/** Spotify answered 429. A 503 for the caller. {@code retryAfterSeconds} is 0 when Spotify sent no Retry-After. */
public class RateLimitedException extends UpstreamException {

    private final long retryAfterSeconds;

    public RateLimitedException(long retryAfterSeconds, String message) {
        super(503, message);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
