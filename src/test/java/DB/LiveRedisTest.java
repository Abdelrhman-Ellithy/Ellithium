package DB;

import Ellithium.core.DB.RedisDatabaseProvider;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.testng.Assert.*;

/** Runs the Redis provider against a real server. See {@link LiveDatabase}. */
public class LiveRedisTest {

    private final String prefix = "ellithium:" + System.nanoTime() + ":";
    private RedisDatabaseProvider redis;
    private LiveDatabase server;

    @BeforeClass
    public void connect() {
        server = LiveDatabase.of("REDIS");
        redis = new RedisDatabaseProvider(server.host(), server.port());
    }

    @AfterClass(alwaysRun = true)
    public void disconnect() {
        if (redis == null) return;
        for (String k : List.of("text", "hash", "list", "set", "short", "p1", "p2", "uri")) redis.delete(prefix + k);
        redis.closeConnection();
    }

    @Test
    public void storesAndDeletesText() {
        String key = prefix + "text";
        assertTrue(redis.isHealthy());
        assertFalse(redis.exists(key));
        redis.set(key, "Zo\u00eb \u0645\u0631\u064a\u0645");
        assertEquals(redis.get(key), "Zo\u00eb \u0645\u0631\u064a\u0645");
        assertEquals(redis.executeQuery(key), redis.get(key));
        assertTrue(redis.delete(key));
        assertFalse(redis.exists(key));
        assertNull(redis.get(key));
    }

    @Test
    public void storesCollections() {
        redis.hset(prefix + "hash", Map.of("a", "1", "b", "2"));
        assertEquals(redis.hgetAll(prefix + "hash"), Map.of("a", "1", "b", "2"));
        redis.lpush(prefix + "list", "x", "y");
        assertEquals(redis.lrange(prefix + "list", 0, -1), List.of("y", "x"));
        redis.sadd(prefix + "set", "m", "n", "m");
        assertEquals(redis.smembers(prefix + "set"), Set.of("m", "n"));
        redis.pipeline(p -> { p.set(prefix + "p1", "1"); p.set(prefix + "p2", "2"); });
        assertEquals(redis.get(prefix + "p2"), "2");
    }

    @Test
    public void valuesExpire() throws InterruptedException {
        redis.setWithExpiry(prefix + "short", "v", 1);
        assertEquals(redis.get(prefix + "short"), "v");
        for (int i = 0; i < 50 && redis.exists(prefix + "short"); i++) Thread.sleep(100);
        assertFalse(redis.exists(prefix + "short"));
        assertFalse(redis.expire(prefix + "missing", 5), "a missing key cannot expire");
    }

    @Test
    public void connectsWithAUri() {
        RedisDatabaseProvider other = new RedisDatabaseProvider("redis://" + server.host() + ":" + server.port() + "/0");
        try {
            other.set(prefix + "uri", "same server");
            assertEquals(redis.get(prefix + "uri"), "same server");
        } finally {
            other.closeConnection();
        }
    }
}
