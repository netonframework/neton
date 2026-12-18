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

@Controller("/billing")
class BillingContractController {
    @Get("/")
    fun latest(): ReceiptView = ReceiptView("latest")

    @Get("/{id}")
    fun receipt(id: String): ReceiptView = ReceiptView(id)

    @Post("/")
    fun create(@Body input: ReceiptInput): ReceiptView = ReceiptView("new", input.count)
}
