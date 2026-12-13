package dk.via.partay.data.cache;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedisVoteStoreTest {

    private StringRedisTemplate redis;
    private SetOperations<String, String> setOps;
    private RedisVoteStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        setOps = mock(SetOperations.class);
        when(redis.opsForSet()).thenReturn(setOps);
        store = new RedisVoteStore(redis);
    }

    @Test
    void addVoteAddsGuestToSongSetAndEnforcesOneVotePerGuest() {
        when(setOps.add("votes:song:42", "guest-1")).thenReturn(1L).thenReturn(0L);

        assertTrue(store.addVote(42L, "guest-1"));
        assertFalse(store.addVote(42L, "guest-1"));
        verify(setOps, times(2)).add("votes:song:42", "guest-1");
    }

    @Test
    void removeVoteRemovesGuestFromSongSet() {
        when(setOps.remove("votes:song:42", (Object) "guest-1")).thenReturn(1L).thenReturn(0L);

        assertTrue(store.removeVote(42L, "guest-1"));
        assertFalse(store.removeVote(42L, "guest-1"));
        verify(setOps, times(2)).remove("votes:song:42", (Object) "guest-1");
    }

    @Test
    void hasVotedCountVotesAndGetVotersDelegateToRedisSet() {
        when(setOps.isMember("votes:song:42", "guest-1")).thenReturn(true);
        when(setOps.size("votes:song:42")).thenReturn(2L);
        when(setOps.members("votes:song:42")).thenReturn(Set.of("guest-1", "guest-2"));

        assertTrue(store.hasVoted(42L, "guest-1"));
        assertEquals(2L, store.countVotes(42L));
        assertEquals(Set.of("guest-1", "guest-2"), store.getVoters(42L));
    }

    @Test
    void redisFailuresAreSwallowedAndReturnSafeDefaults() {
        when(setOps.add("votes:song:42", "guest-1")).thenThrow(new RuntimeException("redis down"));
        when(setOps.remove("votes:song:42", (Object) "guest-1")).thenThrow(new RuntimeException("redis down"));
        when(setOps.isMember("votes:song:42", "guest-1")).thenThrow(new RuntimeException("redis down"));
        when(setOps.size("votes:song:42")).thenThrow(new RuntimeException("redis down"));
        when(setOps.members("votes:song:42")).thenThrow(new RuntimeException("redis down"));

        assertFalse(store.addVote(42L, "guest-1"));
        assertFalse(store.removeVote(42L, "guest-1"));
        assertFalse(store.hasVoted(42L, "guest-1"));
        assertEquals(0L, store.countVotes(42L));
        assertEquals(Set.of(), store.getVoters(42L));
    }

    @Test
    void afterAFailureRedisIsSkippedForTheBackoffThenTriedAgain() {
        long[] now = {0};
        RedisVoteStore timed = new RedisVoteStore(redis, () -> now[0]);
        when(setOps.add("votes:song:42", "guest-1")).thenThrow(new RuntimeException("redis down")).thenReturn(1L);

        assertFalse(timed.addVote(42L, "guest-1"));
        assertTrue(timed.isSkippingRedis());

        now[0] += java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        assertFalse(timed.addVote(42L, "guest-1"));
        verify(setOps, times(1)).add("votes:song:42", "guest-1"); // skipped, no second connect attempt

        now[0] += RedisVoteStore.BACKOFF.toNanos();
        assertFalse(timed.isSkippingRedis());
        assertTrue(timed.addVote(42L, "guest-1"));
        verify(setOps, times(2)).add("votes:song:42", "guest-1");
    }
}
