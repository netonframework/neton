package sample

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import neton.application.Neton
import neton.core.annotations.Logic
import neton.database.api.DbContext
import neton.database.database
import neton.http.http
import neton.redis.RedisClient
import neton.redis.redis
import neton.routing.routing

fun main(args: Array<String>) = Neton.run(args) {
    database { }
    redis { }
    http { port = 18080 }
    routing { }
    onStart { get<StatusLogic>().initialize() }
}

/** Disposable integration fixture. The harness owns both Redis and the SQLite database. */
@Logic
class StatusLogic(private val db: DbContext, private val cache: RedisClient) {
    private val lock = Mutex()

    suspend fun checkBackend(): String {
        db.fetchAll("SELECT 1")
        cache.getValue("status")
        return "sqlite+redis"
    }

    suspend fun initialize() {
        db.execute("CREATE TABLE demo_status (id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
        db.execute("INSERT INTO demo_status VALUES (1, 'empty')")
    }

    suspend fun read(): String = lock.withLock {
        cache.getValue("status") ?: db.fetchAll("SELECT value FROM demo_status WHERE id = 1")
            .single().string("value").also { cache.set("status", it) }
    }

    suspend fun update(value: String) = lock.withLock {
        cache.delete("status")
        check(db.execute("UPDATE demo_status SET value = :value WHERE id = 1", mapOf("value" to value)) == 1L)
    }
}
