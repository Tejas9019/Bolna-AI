package com.bolna.ai.telephony;

import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.twilio.queue.enabled"}, havingValue = "true")
public class SharedCallSlots {
    private static final String EXPIRIES = "{bolna-voice}:slot-expiries";
    private static final String OWNERS = "{bolna-voice}:slot-owners";
    private static final List<String> SLOT_KEYS = List.of(EXPIRIES, OWNERS);
    private static final String CLOCK = """
            local time = redis.call('TIME')
            local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
            """;
    private static final String EXPIRE = """
            local expired = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', now)
            for _, member in ipairs(expired) do
                redis.call('HDEL', KEYS[2], member)
            end
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            """;
    private static final RedisScript<Long> RESERVE = RedisScript.of(CLOCK + EXPIRE + """
            local owner = redis.call('HGET', KEYS[2], ARGV[1])
            if owner then return owner == 'queued' and 1 or 0 end
            if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[2]) then return 0 end
            redis.call('HSET', KEYS[2], ARGV[1], 'queued')
            redis.call('ZADD', KEYS[1], now + 30000, ARGV[1])
            return 1
            """, Long.class);
    private static final RedisScript<Long> HOLD = RedisScript.of(CLOCK + """
            local expiry = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if not expiry or tonumber(expiry) <= now then return 0 end
            if redis.call('HGET', KEYS[2], ARGV[1]) ~= ARGV[2] then return 0 end
            redis.call('HSET', KEYS[2], ARGV[1], ARGV[3])
            redis.call('ZADD', KEYS[1], now + 45000, ARGV[1])
            return 1
            """, Long.class);
    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('HGET', KEYS[2], ARGV[1]) ~= ARGV[2] then return 0 end
            redis.call('HDEL', KEYS[2], ARGV[1])
            return redis.call('ZREM', KEYS[1], ARGV[1])
            """, Long.class);
    private static final RedisScript<Long> RESERVED = RedisScript.of(CLOCK + """
            local expiry = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if expiry and tonumber(expiry) > now and redis.call('HGET', KEYS[2], ARGV[1]) == 'queued'
            then return 1 end
            return 0
            """, Long.class);
    private static final RedisScript<Long> AVAILABLE = RedisScript.of(CLOCK + EXPIRE + """
            return redis.call('ZCARD', KEYS[1]) < tonumber(ARGV[1]) and 1 or 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final String capacity;
    private final Duration dialInterval;

    SharedCallSlots(StringRedisTemplate redis,
            @Value("${bolna.twilio.queue.capacity}") int capacity,
            @Value("${bolna.twilio.queue.outbound-interval-ms}") long dialIntervalMs) {
        if (capacity < 1 || dialIntervalMs < 1) {
            throw new IllegalArgumentException("Queue capacity and outbound interval must be positive");
        }
        this.redis = redis;
        this.capacity = Integer.toString(capacity);
        this.dialInterval = Duration.ofMillis(dialIntervalMs);
    }

    static boolean validCallSid(String callSid) {
        return callSid != null && callSid.matches("CA[0-9a-fA-F]{32}");
    }

    public boolean reserve(String callSid) {
        redis.opsForValue().set("{bolna-voice}:queue-poll", "1", Duration.ofSeconds(10));
        return one(redis.execute(RESERVE, SLOT_KEYS, callSid, capacity));
    }

    public boolean reserved(String callSid) {
        return one(redis.execute(RESERVED, SLOT_KEYS, callSid));
    }

    boolean claim(String callSid, String owner) {
        return one(redis.execute(HOLD, SLOT_KEYS, callSid, "queued", owner));
    }

    boolean renew(String callSid, String owner) {
        return one(redis.execute(HOLD, SLOT_KEYS, callSid, owner, owner));
    }

    void release(String callSid, String owner) {
        redis.execute(RELEASE, SLOT_KEYS, callSid, owner);
    }

    void markReady(String callSid) {
        redis.opsForValue().set(readyKey(callSid), "1", Duration.ofHours(1));
    }

    public boolean wasReady(String callSid) {
        return Boolean.TRUE.equals(redis.hasKey(readyKey(callSid)));
    }

    boolean permitCallback() {
        return hasCallbackCapacity()
                && Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("{bolna-voice}:callback-rate", "1", dialInterval));
    }

    boolean hasCallbackCapacity() {
        return !Boolean.TRUE.equals(redis.hasKey("{bolna-voice}:queue-poll"))
                && one(redis.execute(AVAILABLE, SLOT_KEYS, capacity));
    }

    private static String readyKey(String callSid) {
        return "{bolna-voice}:ready:" + callSid;
    }

    private static boolean one(Long result) {
        return Long.valueOf(1).equals(result);
    }
}
