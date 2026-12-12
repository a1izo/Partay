package dk.via.partay.data.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Tracks song votes in Redis using a Set per song ({@code votes:song:{queueItemId}}).
 * A Redis Set guarantees at most one vote per guest per song.
 * <p>
 * MySQL stays the source of truth. When a Redis call fails, the store skips Redis for {@link #BACKOFF}, so a
 * missing Redis does not add a connect timeout to every vote (definition of done: the queue updates within 1 s).
 */
@Component
public class RedisVoteStore {

    private static final Logger log = LoggerFactory.getLogger(RedisVoteStore.class);

    /** How long the store skips Redis after a failed call. */
    static final Duration BACKOFF = Duration.ofSeconds(30);

    private final StringRedisTemplate redis;
    private final LongSupplier nanoTime;
    private volatile long skipUntilNanos;
    private volatile boolean down;

    @Autowired
    public RedisVoteStore(StringRedisTemplate redis) {
        this(redis, System::nanoTime);
    }

    RedisVoteStore(StringRedisTemplate redis, LongSupplier nanoTime) {
        this.redis = redis;
        this.nanoTime = nanoTime;
    }

    /** Adds a guest's vote to the song's Redis Set (SADD). Returns true if the vote was newly added. */
    public boolean addVote(long queueItemId, String guestId) {
        String key = voteKey(queueItemId);
        return call("addVote " + key, false, () -> {
            Long added = redis.opsForSet().add(key, guestId);
            return added != null && added > 0;
        });
    }

    /** Removes a guest's vote from the song's Redis Set (SREM). Returns true if a vote was removed. */
    public boolean removeVote(long queueItemId, String guestId) {
        String key = voteKey(queueItemId);
        return call("removeVote " + key, false, () -> {
            Long removed = redis.opsForSet().remove(key, (Object) guestId);
            return removed != null && removed > 0;
        });
    }

    /** Checks whether a guest currently has a vote in the song's Redis Set (SISMEMBER). */
    public boolean hasVoted(long queueItemId, String guestId) {
        String key = voteKey(queueItemId);
        return call("hasVoted " + key, false, () -> Boolean.TRUE.equals(redis.opsForSet().isMember(key, guestId)));
    }

    /** Returns the number of unique guest votes stored in Redis for a song (SCARD). */
    public long countVotes(long queueItemId) {
        String key = voteKey(queueItemId);
        return call("countVotes " + key, 0L, () -> {
            Long size = redis.opsForSet().size(key);
            return size == null ? 0L : size;
        });
    }

    /** Returns all guest IDs that voted for a song in Redis (SMEMBERS). */
    public Set<String> getVoters(long queueItemId) {
        String key = voteKey(queueItemId);
        return call("getVoters " + key, Set.of(), () -> {
            Set<String> members = redis.opsForSet().members(key);
            return members == null ? Set.of() : members;
        });
    }

    /** True while the store skips Redis after a failure. */
    boolean isSkippingRedis() {
        return down && nanoTime.getAsLong() - skipUntilNanos < 0;
    }

    public static String voteKey(long queueItemId) {
        return "votes:song:" + queueItemId;
    }

    private <T> T call(String what, T fallback, Supplier<T> work) {
        if (isSkippingRedis()) {
            return fallback;
        }
        try {
            T result = work.get();
            if (down) {
                down = false;
                log.info("[T3] redis is back, vote sets are updated again");
            }
            return result;
        } catch (RuntimeException e) {
            skipUntilNanos = nanoTime.getAsLong() + TimeUnit.MILLISECONDS.toNanos(BACKOFF.toMillis());
            if (!down) {
                log.warn("[T3] redis {} failed, skipping redis for {} s: {}", what, BACKOFF.toSeconds(), e.getMessage());
            }
            down = true;
            return fallback;
        }
    }
}
