package org.qo.services.taServices

import org.qo.datas.Nodes
import org.qo.db.repository.UserDbRepository
import org.qo.services.loginService.Login
import org.qo.services.loginService.QqLoginService
import org.qo.utils.AuthTokens
import org.springframework.stereotype.Service

@Service
class TaAccessGuard(
	private val nodes: Nodes,
	private val login: Login,
	private val userDbRepository: UserDbRepository,
) {
	fun isTaNodeToken(rawToken: String?): Boolean {
		if (rawToken.isNullOrBlank()) return false
		return nodes.isTaNodeToken(rawToken)
	}

	fun resolveServerIdAcceptingTa(tokenHeader: String?, authorizationHeader: String? = null): Int {
		val resolved = AuthTokens.resolve(tokenHeader, authorizationHeader) ?: return -1
		val standardId = nodes.getServerFromToken(resolved)
		if (standardId >= 0) return standardId
		return nodes.getTaServerId(resolved) ?: -1
	}

	suspend fun isTaUserToken(rawToken: String?): Boolean {
		if (rawToken.isNullOrBlank()) return false
		val (identity, errorCode) = login.validate(rawToken)
		if (errorCode != 0 || identity.isNullOrBlank() || identity.startsWith(QqLoginService.GUEST_PREFIX)) {
			return false
		}
		return userDbRepository.readAsync(identity)?.isTaAccount() == true
	}

	suspend fun isTaRestrictedToken(rawToken: String?): Boolean {
		if (rawToken.isNullOrBlank()) return false
		if (isTaNodeToken(rawToken)) return true
		return isTaUserToken(rawToken)
	}

	fun isRestrictedPath(path: String): Boolean {
		return RESTRICTED_EXACT_PATHS.contains(path) ||
			RESTRICTED_PREFIXES.any { prefix -> path == prefix || path.startsWith("$prefix/") }
	}

	companion object {
		private val RESTRICTED_EXACT_PATHS = setOf(
			"/qo/download/registry",
			"/qo/download/name",
			"/qo/kotshi/player",
			"/qo/authorization/account/kotshi",
		)
		private val RESTRICTED_PREFIXES = listOf(
			"/qo/transportation",
			"/qo/metro",
			"/qo/asking",
			"/qo/authorization/affiliated",
		)
	}
}
