package co.datapipelines.executor;

import java.util.List;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * A test template that lets a Kotlin double see every Lua script call before it runs.
 *
 * <p>Spring Data Redis 4 declares {@code RedisScript<T>} with a non-null {@code T} and
 * {@code RedisTemplate.execute(RedisScript<T>, List, Object...)} with an unbounded {@code T}.
 * Kotlin can neither restate that override with {@code T : Any?} (the script's bound is violated)
 * nor with {@code T : Any} (it then overrides nothing), so the override lives here, in Java, and
 * forwards to the non-generic {@link #beforeScript} hook unchanged (#834).
 */
abstract class ScriptObservingRedisTemplate extends StringRedisTemplate {
    ScriptObservingRedisTemplate(RedisConnectionFactory connectionFactory) {
        super(connectionFactory);
    }

    /** Called with the script and its keys before the call reaches Redis; throw to refuse it. */
    protected abstract void beforeScript(RedisScript<?> script, List<String> keys);

    @Override
    public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
        beforeScript(script, keys);
        return super.execute(script, keys, args);
    }
}
