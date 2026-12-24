package fixture.billing

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import neton.core.annotations.Controller
import neton.core.annotations.Body
import neton.core.annotations.Get
import neton.core.annotations.Module
import neton.core.annotations.Post
import neton.validation.annotations.Min

@Module(id = "billing", dependsOn = [])
object Billing

@Serializable
data class ReceiptView(@SerialName("receipt_id") val id: String, val count: Int = 0)

@Serializable
data class ReceiptInput(@Min(1) val count: Int)

@Serializable
data class ReceiptPage<T>(
    val byId: Map<String, T>,
    val rows: List<T>,
    val groups: List<List<T>>,
    @SerialName("next_id") @Serializable(with = kotlinx.serialization.builtins.LongAsStringSerializer::class)
    val nextId: Long,
    @kotlinx.serialization.Transient val localTrace: Any = Any(),
)

@Controller("/billing")
class BillingContractController {
    @Get("/")
    fun latest(): ReceiptView = ReceiptView("latest")

    @Get("/{id}")
    fun receipt(id: String): ReceiptView = ReceiptView(id)

    @Get("/region/{region}/{id}")
    fun regional(region: String, id: String): ReceiptView = ReceiptView("$region/$id")

    @Get("/history/page")
    fun history(@neton.core.annotations.Query("ref_id") ref: Long): ReceiptPage<ReceiptView?> =
        ReceiptPage(mapOf("hit" to ReceiptView(ref.toString()), "miss" to null),
            listOf(ReceiptView(ref.toString()), null), listOf(listOf(null), emptyList()), ref)

    @Post("/")
    fun create(@Body input: ReceiptInput): ReceiptView = ReceiptView("new", input.count)
}
