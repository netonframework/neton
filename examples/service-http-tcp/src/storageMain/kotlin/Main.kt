package sample

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import neton.application.Neton
import neton.core.annotations.Logic
import neton.core.annotations.Controller
import neton.core.annotations.Get
import neton.core.service.ConcurrencyPolicy
import neton.core.service.WorkBudget
import neton.core.service.WorkDeadline
import kotlin.time.Duration.Companion.seconds
import neton.database.api.DbContext
import neton.database.database
import neton.http.http
import neton.redis.RedisClient
import neton.redis.redis
import neton.routing.routing

fun main(args: Array<String>) = Neton.run(args) {
    bind(ConcurrencyPolicy::class, ConcurrencyPolicy(application = WorkBudget("application", 8)))
    database { }
    redis { }
    http { port = 18080 }
    routing { }
    onStart { get<StatusLogic>().initialize() }
}

/** Read through the database on every request, even while TCP readers hit Redis. */
@Controller("/stored")
class StoredStatusController(private val logic: StatusLogic) {
    @Get
    suspend fun read(): String = logic.stored()
}

/** Disposable integration fixture. The harness owns both Redis and the SQLite database. */
@Logic
class StatusLogic(private val db: DbContext, private val cache: RedisClient) {
    // This fixture has exactly one logical key and one SQLite connection.
    private val lock = Mutex()
    private val database = WorkBudget("sqlite", 1)

    suspend fun stored(): String = database.run {
        WorkDeadline.within(2.seconds) {
            db.fetchAll("SELECT value FROM demo_status WHERE id = 1").single().string("value")
        }
    }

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
        cache.getValue("status") ?: stored().also { cache.set("status", it) }
    }

    suspend fun update(value: String) = lock.withLock {
        database.run {
            cache.delete("status")
            check(db.execute("UPDATE demo_status SET value = :value WHERE id = 1", mapOf("value" to value)) == 1L)
        }
    }
}
