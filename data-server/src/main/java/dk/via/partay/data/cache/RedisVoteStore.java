package dk.via.partay.data.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Tracks song votes in Redis using a Set per song ({@code votes:song:{queueItemId}}).
 * A Redis Set guarantees at most one vote per guest per song.
 */
@Component
public class RedisVoteStore {

    private static final Logger log = LoggerFactory.getLogger(RedisVoteStore.class);

    private final StringRedisTemplate redis;

    public RedisVoteStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Adds a guest's vote to the song's Redis Set (SADD). Returns true if the vote was newly added. */
    public boolean addVote(long queueItemId, String guestId) {
        String key = voteKey(queueItemId);
        try {
            Long added = redis.opsForSet().add(key, guestId);
            return added != null && added > 0;
        } catch (Exception e) {
            log.warn("[T3] redis addVote {} guest {} failed: {}", key, guestId, e.getMessage());
            return false;
        }
    }

    /** Removes a guest's vote from the song's Redis Set (SREM). Returns true if a vote was removed. */
    public boolean removeVote(long queueItemId, String guestId) {
        String key = voteKey(queueItemId);
        try {
            Long removed = redis.opsForSet().remove(key, (Object) guestId);
            return removed != null && removed > 0;
        } catch (Exception e) {
            log.warn("[T3] redis removeVote {} guest {} failed: {}", key, guestId, e.getMessage());
            return false;
        }
    }

    /** Checks whether a guest currently has a vote in the song's Redis Set (SISMEMBER). */
    public boolean hasVoted(long queueItemId, String guestId) {
        String key = voteKey(queueItemId);
        try {
            return Boolean.TRUE.equals(redis.opsForSet().isMember(key, guestId));
        } catch (Exception e) {
            log.warn("[T3] redis hasVoted {} guest {} failed: {}", key, guestId, e.getMessage());
            return false;
        }
    }

    /** Returns the number of unique guest votes stored in Redis for a song (SCARD). */
    public long countVotes(long queueItemId) {
        String key = voteKey(queueItemId);
        try {
            Long size = redis.opsForSet().size(key);
            return size == null ? 0L : size;
        } catch (Exception e) {
            log.warn("[T3] redis countVotes {} failed: {}", key, e.getMessage());
            return 0L;
        }
    }

    /** Returns all guest IDs that voted for a song in Redis (SMEMBERS). */
    public Set<String> getVoters(long queueItemId) {
        String key = voteKey(queueItemId);
        try {
            Set<String> members = redis.opsForSet().members(key);
            return members == null ? Set.of() : members;
        } catch (Exception e) {
            log.warn("[T3] redis getVoters {} failed: {}", key, e.getMessage());
            return Set.of();
        }
    }

    public static String voteKey(long queueItemId) {
        return "votes:song:" + queueItemId;
    }
}
