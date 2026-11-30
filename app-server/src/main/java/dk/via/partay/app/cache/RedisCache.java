package dk.via.partay.app.cache;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class RedisCache {

    private static final Logger log = LoggerFactory.getLogger(RedisCache.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final Duration ttl;

    public RedisCache(StringRedisTemplate redis, ObjectMapper mapper, @Value("${redis.ttl-minutes}") long ttlMinutes) {
        this.redis = redis;
        this.mapper = mapper;
        this.ttl = Duration.ofMinutes(ttlMinutes);
    }

    public <T> T get(String key, Class<T> type) {
        try {
            String json = redis.opsForValue().get(key);
            return json == null ? null : mapper.readValue(json, type);
        } catch (Exception e) {
            log.warn("[T2] redis get {} failed: {}", key, e.getMessage());
            return null;
        }
    }

    public <T> T get(String key, TypeReference<T> type) {
        try {
            String json = redis.opsForValue().get(key);
            return json == null ? null : mapper.readValue(json, type);
        } catch (Exception e) {
            log.warn("[T2] redis get {} failed: {}", key, e.getMessage());
            return null;
        }
    }

    public void put(String key, Object value) {
        try {
            redis.opsForValue().set(key, mapper.writeValueAsString(value), ttl);
        } catch (Exception e) {
            log.warn("[T2] redis put {} failed: {}", key, e.getMessage());
        }
    }

    public void evict(String key) {
        try {
            redis.delete(key);
        } catch (Exception e) {
            log.warn("[T2] redis evict {} failed: {}", key, e.getMessage());
        }
    }
}
