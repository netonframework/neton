package neton.http

import kotlinx.coroutines.CancellationException

import neton.core.http.HttpContext
import neton.core.http.HttpException
import neton.core.http.NetonErrorCode
import neton.core.http.NetonErrorMessage
import neton.core.interfaces.Identity
import neton.core.interfaces.PostAuthenticationHandler
import neton.core.interfaces.RequestContext
import neton.core.interfaces.RouteDefinition
import neton.core.interfaces.RouteGroupSecurityConfig
import neton.core.interfaces.RouteGroupSecurityConfigs
import neton.core.interfaces.SecurityAttributes
import neton.core.interfaces.SecurityConfiguration
import neton.core.security.AllowAllGuard
import neton.core.security.RequireIdentityGuard

internal enum class RouteAuthentication {
    ANONYMOUS_ALLOWED,
    AUTHENTICATE_IF_CONFIGURED,
    REQUIRED,
}

internal fun routeAuthentication(route: RouteDefinition, group: RouteGroupSecurityConfig?): RouteAuthentication {
    val hasPermission = route.permission != null
    if (route.allowAnonymous ||
        (group != null && route.pattern in group.allowAnonymous) ||
        (group != null && !group.requireAuth && !route.requireAuth && !hasPermission)
    ) return RouteAuthentication.ANONYMOUS_ALLOWED
    return if (route.requireAuth || group?.requireAuth == true || hasPermission) {
        RouteAuthentication.REQUIRED
    } else {
        RouteAuthentication.AUTHENTICATE_IF_CONFIGURED
    }
}

/**
 * 安全预处理逻辑（可测入口）
 * v1.2：Identity 体系 + @Permission + PermissionEvaluator + 路由组白名单
 *
 * 优先级：@AllowAnonymous > whitelist > group.requireAuth
 */
/** Adapter SPI used by alternative HTTP transports before route dispatch. */
suspend fun runSecurityPreHandle(
    route: RouteDefinition,
    httpContext: HttpContext,
    requestContext: RequestContext,
    securityConfig: SecurityConfiguration?,
    routeGroupSecurityConfigs: RouteGroupSecurityConfigs? = null
) {
    // 1. 计算 isAnonymousAllowed
    val groupConfig = requestContext.routeGroup?.let { routeGroupSecurityConfigs?.configs?.get(it) }
    val authentication = routeAuthentication(route, groupConfig)
    if (authentication == RouteAuthentication.ANONYMOUS_ALLOWED) {
        // 匿名放行：不要求 token，但若携带有效 token 则尽力填充 identity（可选认证），
        // 供"公开但个性化"的端点使用（如 VIP 看片鉴权、关注标记）。认证失败静默忽略。
        val optionalAuthr = securityConfig
            ?.takeIf { it.isEnabled }
            ?.let { it.getAuthenticatorByGroup?.invoke(requestContext.routeGroup) ?: it.defaultAuthenticator }
        val optionalIdentity = try {
            optionalAuthr?.authenticate(requestContext)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (optionalIdentity != null) {
            httpContext.setAttribute(SecurityAttributes.IDENTITY, optionalIdentity)
            notifyAfterAuthentication(httpContext, optionalIdentity, requestContext)
        } else {
            httpContext.removeAttribute(SecurityAttributes.IDENTITY)
        }
        return
    }

    // 2. 安全未配置时的 fail-fast
    val requireAuth = authentication == RouteAuthentication.REQUIRED

    if (securityConfig == null || !securityConfig.isEnabled) {
        if (requireAuth) {
            // 部署配置错误：句子只进日志（未处理异常 → 500 INTERNAL_ERROR），不进响应信封
            throw IllegalStateException(
                "Configuration error: @RequireAuth requires SecurityComponent. Add: install(SecurityComponent()) { }"
            )
        }
        httpContext.removeAttribute(SecurityAttributes.IDENTITY)
        return
    }

    // 3. 认证
    val authenticator = securityConfig.getAuthenticatorByGroup?.invoke(requestContext.routeGroup)
        ?: securityConfig.defaultAuthenticator
    if (requireAuth && authenticator == null) {
        throw IllegalStateException(
            "Configuration error: @RequireAuth requires at least one Authenticator. Add: security { registerJwtAuthenticator(...) } or registerBasicAuthenticator(...)"
        )
    }

    val identity = if (authenticator != null) {
        authenticator.authenticate(requestContext)
    } else {
        null
    }

    if (identity == null && requireAuth) {
        throw authenticator?.unauthenticatedResponse(requestContext)
            ?: HttpException(NetonErrorCode.AUTH_REQUIRED, NetonErrorMessage.AUTH_REQUIRED)
    }

    // 4. 存储 identity
    if (identity != null) {
        httpContext.setAttribute(SecurityAttributes.IDENTITY, identity)
        notifyAfterAuthentication(httpContext, identity, requestContext)
    } else {
        httpContext.removeAttribute(SecurityAttributes.IDENTITY)
    }

    // 5. 权限检查（仅当 route.permission != null）
    val permission = route.permission
    if (permission != null && identity != null) {
        val evaluator = securityConfig.permissionEvaluator
        val allowed = if (evaluator != null) {
            evaluator.allowed(identity, permission, requestContext)
        } else {
            identity.hasPermission(permission)
        }
        if (!allowed) {
            throw HttpException(NetonErrorCode.PERMISSION_DENIED, NetonErrorMessage.PERMISSION_DENIED)
        }
    } else if (permission != null && identity == null) {
        throw authenticator?.unauthenticatedResponse(requestContext)
            ?: HttpException(NetonErrorCode.AUTH_REQUIRED, NetonErrorMessage.AUTH_REQUIRED)
    }

    // 6. Guard 检查
    val guard = if (requireAuth) {
        securityConfig.getGuardByGroup?.invoke(requestContext.routeGroup)
            ?: securityConfig.defaultGuard
            ?: RequireIdentityGuard()
    } else {
        AllowAllGuard()
    }

    val allowed = guard.checkPermission(identity, requestContext)
    if (!allowed) {
        throw HttpException(NetonErrorCode.PERMISSION_DENIED, NetonErrorMessage.PERMISSION_DENIED)
    }
}

/**
 * 认证成功挂点（[PostAuthenticationHandler]，典型用途：cookie 会话滑动续期）。
 * 处理器绑在应用上下文上；没有应用上下文的传输或注册了别的实现之外的场景自然跳过。
 * 续期属于增益路径：除协程取消外吞掉实现方漏抛的异常——不能让一次失败的续期拦住
 * 已经通过认证/鉴权的请求（接口约定实现不得抛，这里是兜底）。
 */
private suspend fun notifyAfterAuthentication(
    httpContext: HttpContext,
    identity: Identity,
    requestContext: RequestContext,
) {
    val handler = httpContext.getApplicationContext()?.getOrNull(PostAuthenticationHandler::class) ?: return
    try {
        handler.onAuthenticated(httpContext, identity, requestContext)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
    }
}
