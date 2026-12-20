package com.rajnishsystems.in.chatbot.service;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.Refill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class RateLimitingService {

    private static final Logger log = LoggerFactory.getLogger(RateLimitingService.class);
    private static final String REDIS_KEY_PREFIX = "ratelimit:";
    private static final int MAX_CACHED_BUCKETS = 10_000;
    private static final long STALE_BUCKET_MS = Duration.ofHours(25).toMillis();

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> FIXED_WINDOW_SCRIPT = buildFixedWindowScript();

    private record BucketEntry(Bucket bucket, long lastAccessMs) {
        BucketEntry touch(long nowMs) {
            return new BucketEntry(bucket, nowMs);
        }
    }

    private final StringRedisTemplate redisTemplate;
    private final Map<String, BucketEntry> cache = new ConcurrentHashMap<>();

    public RateLimitingService() {
        this((StringRedisTemplate) null);
    }

    @Autowired
    public RateLimitingService(ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null);
    }

    public RateLimitingService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public Bucket resolveBucket(String key) {
        return getOrCreateBucket(key, 50, Duration.ofDays(1));
    }

    public ConsumptionProbe tryConsume(String key, long capacity, Duration refillPeriod) {
        if (redisTemplate != null) {
            try {
                long windowMs = Math.max(1000L, refillPeriod.toMillis());
                @SuppressWarnings("unchecked")
                List<Long> res = (List<Long>) redisTemplate.execute(
                        FIXED_WINDOW_SCRIPT,
                        List.of(REDIS_KEY_PREFIX + key),
                        String.valueOf(windowMs)
                );
                if (res != null && res.size() >= 2 && res.get(0) != null && res.get(1) != null) {
                    long count = res.get(0);
                    long ttlMs = Math.max(1000L, res.get(1));
                    long resetNanos = ttlMs * 1_000_000L;
                    if (count <= capacity) {
                        return ConsumptionProbe.consumed(Math.max(0L, capacity - count), resetNanos);
                    }
                    return ConsumptionProbe.rejected(0L, resetNanos, resetNanos);
                }
            } catch (Exception ex) {
                log.warn("Redis rate-limit check failed for '{}' (using in-memory fallback): {}", key, ex.getMessage());
            }
        }

        Bucket bucket = getOrCreateBucket(key, capacity, refillPeriod);
        return bucket.tryConsumeAndReturnRemaining(1);
    }

    @SuppressWarnings("rawtypes")
    private static DefaultRedisScript<List> buildFixedWindowScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setResultType(List.class);
        script.setScriptText("""
                local current = redis.call('INCR', KEYS[1])
                local ttl = redis.call('PTTL', KEYS[1])
                if current == 1 or ttl < 0 then
                    redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[1]))
                    ttl = tonumber(ARGV[1])
                end
                return {current, ttl}
                """);
        return script;
    }

    private Bucket getOrCreateBucket(String key, long capacity, Duration refillPeriod) {
        long nowMs = System.currentTimeMillis();
        if (cache.size() >= MAX_CACHED_BUCKETS) {
            evictStaleBuckets(nowMs);
        }

        BucketEntry entry = cache.compute(key, (k, existing) -> {
            if (existing != null) {
                return existing.touch(nowMs);
            }
            Bandwidth limit = Bandwidth.classic(capacity, Refill.intervally(capacity, refillPeriod));
            Bucket created = Bucket.builder().addLimit(limit).build();
            return new BucketEntry(created, nowMs);
        });
        return entry.bucket();
    }

    private void evictStaleBuckets(long nowMs) {
        Iterator<Map.Entry<String, BucketEntry>> iterator = cache.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, BucketEntry> entry = iterator.next();
            if (nowMs - entry.getValue().lastAccessMs() > STALE_BUCKET_MS) {
                iterator.remove();
            }
        }
        if (cache.size() >= MAX_CACHED_BUCKETS) {
            cache.clear();
        }
    }
}
