package org.qo.services.taServices

import kotlinx.coroutines.reactor.mono
import org.qo.utils.AuthTokens
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.nio.charset.StandardCharsets

@Component
class TaRestrictionWebFilter(
	private val taAccessGuard: TaAccessGuard,
) : WebFilter {
	override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
		val request = exchange.request
		if (request.method == HttpMethod.OPTIONS) {
			return chain.filter(exchange)
		}
		val path = request.path.pathWithinApplication().value()
		if (!taAccessGuard.isRestrictedPath(path)) {
			return chain.filter(exchange)
		}
		val headers = request.headers
		val resolvedToken = AuthTokens.resolve(
			headers.getFirst("token") ?: headers.getFirst("Token"),
			headers.getFirst(HttpHeaders.AUTHORIZATION),
		)
		if (resolvedToken.isNullOrBlank()) {
			return chain.filter(exchange)
		}
		return mono { taAccessGuard.isTaRestrictedToken(resolvedToken) }
			.flatMap { restricted ->
				if (!restricted) {
					chain.filter(exchange)
				} else {
					val response = exchange.response
					response.statusCode = HttpStatus.FORBIDDEN
					response.headers.contentType = MediaType.APPLICATION_JSON
					val bytes = TA_FORBIDDEN_BODY.toByteArray(StandardCharsets.UTF_8)
					response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)))
				}
			}
	}

	companion object {
		const val TA_FORBIDDEN_BODY =
			"""{"code":403,"error":"ta_restricted","message":"欢迎来到 Thulium！该服务面向 QO 本体正式成员开放，在服务器游玩满 3 小时后前往个人中心绑定 QQ 并加入 QO 官方群，即可升级成为正式成员体验完整服务。"}"""
	}
}
