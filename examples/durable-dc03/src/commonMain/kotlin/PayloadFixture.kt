import kotlinx.coroutines.runBlocking
import neton.core.Neton
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.durable.PayloadCatalog
import neton.durable.PayloadUpload
import neton.http.client.HttpClient
import neton.http.client.create
import neton.http.http
import neton.routing.get
import neton.routing.post
import neton.routing.routing
import neton.storage.SourceConfig
import neton.storage.StorageOperatorFactory
import neton.storage.WriteOptions

internal fun payloadFixture(args: Array<String>, port: Int, auth: String, db: DbContext, env: (String) -> String) {
    val client = HttpClient.create { }
    val storage = StorageOperatorFactory.create(SourceConfig(type = "s3", endpoint = env("ENDPOINT"),
        region = "us-east-1", bucket = env("BUCKET"), accessKey = env("ACCESS"), secretKey = env("SECRET"), pathStyle = true), client)
    val catalog = PayloadCatalog(db, "local")

    suspend fun digest(payload: String) = db.fetchAll("SELECT encode(sha256(convert_to(:payload, 'UTF8')), 'hex') AS digest",
        mapOf("payload" to payload)).single().string("digest")

    try {
        Neton.run(args) {
            http { this.port = port }
            routing {
                get("/ready") { it.response.text("payload") }
                for (op in listOf("begin", "put", "stage", "attach", "detach", "read", "collect")) post("/payload/$op") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else {
                        val fields = ctx.request.text().split('|', limit = 3)
                        val key = fields.first()
                        val response = when (op) {
                            "begin" -> catalog.begin(60_000, 60_000).let { "${it.key}|${it.token}" }
                            "put" -> {
                                // Fault barrier after the fixture accepted the upload request, before writing to S3.
                                db.fetchAll("SELECT id FROM payload_put_gate WHERE id=1 FOR UPDATE")
                                storage.write(key, fields[1].encodeToByteArray(), WriteOptions(overwrite = false))
                                "STORED"
                            }
                            "stage" -> if (catalog.stage(PayloadUpload(key, fields[1]), digest(storage.read(key).decodeToString(throwOnInvalidSequence = true)))) "STAGED" else null
                            "attach", "detach" -> db.transaction {
                                val owner = fields[1]
                                if (fetchAll("SELECT 1 FROM fixture_payload_owner WHERE id=:id FOR UPDATE", mapOf("id" to owner)).isEmpty()) null
                                else if (op == "attach" && catalog.attach(key, owner)) {
                                    fetchAll("SELECT id FROM payload_attach_gate WHERE id=1 FOR UPDATE")
                                    "ATTACHED"
                                }
                                else if (op == "detach" && catalog.detach(key, owner)) "DETACHED"
                                else null
                            }
                            "read" -> catalog.read(key, fields[1], fields[2], 30_000) { objectKey, expected ->
                                db.fetchAll("SELECT id FROM payload_read_gate WHERE id=1 FOR UPDATE")
                                val bytes = storage.read(objectKey).decodeToString(throwOnInvalidSequence = true)
                                check(digest(bytes) == expected)
                                bytes
                            }
                            else -> if (catalog.collect(key) { objectKey ->
                                    storage.delete(objectKey)
                                    db.fetchAll("SELECT id FROM payload_delete_gate WHERE id=1 FOR UPDATE")
                                }) "DELETED" else null
                        }
                        if (response == null) ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text(response ?: "REFUSED")
                    }
                }
            }
        }
    } finally { runBlocking { client.close() } }
}
