package neton.core.module

import neton.core.interfaces.RequestEngine

/** KSP hook for collecting declarations without starting a module or invoking its handlers. */
interface ContractRouteContributor {
    fun registerContractRoutes(engine: RequestEngine)
}
