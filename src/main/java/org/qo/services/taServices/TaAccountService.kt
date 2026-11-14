package org.qo.services.taServices

import com.google.gson.JsonObject
import org.qo.datas.Mapping
import org.qo.db.repository.UserDbRepository
import org.qo.services.loginService.AffiliatedAccountServices
import org.qo.services.loginService.Login
import org.qo.services.loginService.LoginClientId
import org.qo.services.loginService.QqLoginService
import org.qo.services.loginService.RecentLoginService
import org.qo.services.messageServices.Msg
import org.qo.utils.UserProcess
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class TaAccountService(
	private val userDbRepository: UserDbRepository,
	private val login: Login,
	private val affiliatedAccountServices: AffiliatedAccountServices,
	private val recentLoginService: RecentLoginService,
	private val taAccessGuard: TaAccessGuard,
) {
	data class ServiceResponse(val status: HttpStatus, val body: JsonObject)

	suspend fun getPlayerStatus(
		nodeTokenHeader: String?,
		authorizationHeader: String?,
		name: String?,
	): ServiceResponse {
		if (taAccessGuard.resolveServerIdAcceptingTa(nodeTokenHeader, authorizationHeader) < 0) {
			return error(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "需要有效的服务器节点令牌")
		}
		val normalized = name?.trim().orEmpty()
		if (!USERNAME_REGEX.matches(normalized)) {
			return error(HttpStatus.BAD_REQUEST, "INVALID_USERNAME", "用户名格式无效")
		}
		val user = userDbRepository.readAsync(normalized)
		if (user == null) {
			val affiliated = affiliatedAccountServices.validateAffiliatedAccountAsync(normalized).first
			return ServiceResponse(
				HttpStatus.OK,
				JsonObject().apply {
					addProperty("code", 1)
					addProperty("registered", false)
					addProperty("affiliated", affiliated)
					addProperty("frozen", false)
					addProperty("temp", false)
					addProperty("playtime", 0)
					addProperty("required_playtime", MIN_UPGRADE_PLAYTIME_MINUTES)
				},
			)
		}
		val isTa = user.isTaAccount()
		return ServiceResponse(
			HttpStatus.OK,
			JsonObject().apply {
				addProperty("code", 0)
				addProperty("registered", true)
				addProperty("affiliated", false)
				addProperty("username", user.username)
				addProperty("frozen", user.frozen == true)
				addProperty("account_type", if (isTa) "ta" else "qo")
				addProperty("temp", isTa)
				addProperty("playtime", user.playtime ?: 0)
				addProperty("required_playtime", MIN_UPGRADE_PLAYTIME_MINUTES)
			},
		)
	}

	suspend fun registerTaAccount(
		nodeTokenHeader: String?,
		authorizationHeader: String?,
		name: String?,
		password: String?,
		ip: String?,
	): ServiceResponse {
		if (taAccessGuard.resolveServerIdAcceptingTa(nodeTokenHeader, authorizationHeader) < 0) {
			return error(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "需要有效的服务器节点令牌")
		}
		val normalized = name?.trim().orEmpty()
		if (!USERNAME_REGEX.matches(normalized) || normalized.startsWith(QqLoginService.GUEST_PREFIX, ignoreCase = true)) {
			return error(HttpStatus.BAD_REQUEST, "INVALID_USERNAME", "用户名须为 3-16 位字母、数字或下划线")
		}
		if (password == null || password.length !in 8..128) {
			return error(HttpStatus.BAD_REQUEST, "INVALID_PASSWORD", "密码长度须为 8-128 位")
		}
		if (userDbRepository.readAsync(normalized) != null ||
			affiliatedAccountServices.validateAffiliatedAccountAsync(normalized).first
		) {
			return error(HttpStatus.CONFLICT, "USERNAME_EXISTS", "该用户名已注册")
		}
		val syntheticUid = userDbRepository.allocateSyntheticTaUidAsync()
		val encryptedPassword = UserProcess.computePassword(password, true)
		val now = System.currentTimeMillis()
		val newUser = Mapping.Users(
			username = normalized,
			uid = syntheticUid,
			frozen = false,
			remain = 3,
			economy = 0,
			signed = false,
			playtime = 0,
			temp = true,
			invite = 0,
			password = encryptedPassword,
			profile_id = UUID.randomUUID().toString(),
			exp_level = 0,
			score = 0,
			damage = 0L,
			last_login = now,
		)
		val created = runCatching { userDbRepository.createTaAsync(newUser) }.getOrElse { false }
		if (!created) {
			return error(HttpStatus.CONFLICT, "USERNAME_EXISTS", "注册失败或用户名已存在")
		}
		UserProcess.evictRegCache(normalized)
		val token = login.generateToken(64)
		login.insertIntoAsync(token, normalized, LoginClientId.GAME)
		if (!ip.isNullOrBlank()) {
			recentLoginService.recordSuccessfulLogin(normalized, ip)
		}
		return ServiceResponse(
			HttpStatus.OK,
			JsonObject().apply {
				addProperty("result", true)
				addProperty("code", "REGISTERED")
				addProperty("username", normalized)
				addProperty("account_type", "ta")
				addProperty("temp", true)
				addProperty("playtime", 0)
				addProperty("required_playtime", MIN_UPGRADE_PLAYTIME_MINUTES)
				addProperty("token", token)
			},
		)
	}

	suspend fun loginPlayer(
		nodeTokenHeader: String?,
		authorizationHeader: String?,
		name: String?,
		password: String?,
		ip: String?,
	): ServiceResponse {
		if (taAccessGuard.resolveServerIdAcceptingTa(nodeTokenHeader, authorizationHeader) < 0) {
			return error(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "需要有效的服务器节点令牌")
		}
		val normalized = name?.trim().orEmpty()
		if (normalized.isEmpty() || password.isNullOrEmpty() || password.length > 128) {
			return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "用户名或密码格式错误")
		}
		val user = userDbRepository.readAsync(normalized)
		if (user == null) {
			return if (affiliatedAccountServices.validateAffiliatedAccountAsync(normalized).first) {
				error(HttpStatus.FORBIDDEN, "AFFILIATED_NOT_ALLOWED", "Thulium 服务器暂不支持使用附属账户登录，请使用主账号或 /reg 注册独立账号")
			} else {
				error(HttpStatus.NOT_FOUND, "NOT_REGISTERED", "该玩家尚未注册，请使用 /reg <密码> 注册")
			}
		}
		if (user.frozen == true) {
			return error(HttpStatus.FORBIDDEN, "ACCOUNT_FROZEN", "该账号已被冻结")
		}
		if (!UserProcess.passwordMatches(password, user.password)) {
			return error(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "密码错误")
		}
		if (user.password.startsWith("\$SHA\$")) {
			runCatching {
				val upgradedHash = UserProcess.computePassword(password, true)
				userDbRepository.updatePasswordAsync(user.uid, upgradedHash)
			}
		}
		userDbRepository.updateLastLoginByUsernameAsync(user.username, System.currentTimeMillis())
		val token = login.generateToken(64)
		login.insertIntoAsync(token, user.username, LoginClientId.GAME)
		if (!ip.isNullOrBlank()) {
			recentLoginService.recordSuccessfulLogin(user.username, ip)
		}
		val isTa = user.isTaAccount()
		return ServiceResponse(
			HttpStatus.OK,
			JsonObject().apply {
				addProperty("result", true)
				addProperty("code", "OK")
				addProperty("username", user.username)
				addProperty("account_type", if (isTa) "ta" else "qo")
				addProperty("temp", isTa)
				addProperty("playtime", user.playtime ?: 0)
				addProperty("required_playtime", MIN_UPGRADE_PLAYTIME_MINUTES)
				addProperty("token", token)
			},
		)
	}

	suspend fun getUpgradeStatus(userToken: String?): ServiceResponse {
		val user = resolveAuthenticatedUser(userToken) ?: return unauthorizedUser()
		val isTa = user.isTaAccount()
		val playtime = user.playtime ?: 0
		return ServiceResponse(
			HttpStatus.OK,
			JsonObject().apply {
				addProperty("result", true)
				addProperty("username", user.username)
				addProperty("account_type", if (isTa) "ta" else "qo")
				addProperty("temp", isTa)
				if (!isTa) {
					addProperty("uid", user.uid)
				}
				addProperty("playtime", playtime)
				addProperty("required_playtime", MIN_UPGRADE_PLAYTIME_MINUTES)
				addProperty("can_upgrade", isTa && user.frozen != true && playtime >= MIN_UPGRADE_PLAYTIME_MINUTES)
			},
		)
	}

	suspend fun requestQqUpgrade(userToken: String?, qq: Long?): ServiceResponse {
		val user = resolveAuthenticatedUser(userToken) ?: return unauthorizedUser()
		if (user.frozen == true) {
			return error(HttpStatus.FORBIDDEN, "ACCOUNT_FROZEN", "账号已被冻结，无法绑定 QQ")
		}
		if (!user.isTaAccount()) {
			return error(HttpStatus.CONFLICT, "ALREADY_FORMAL", "当前账号已经是正式账号，无需重复升级")
		}
		val playtime = user.playtime ?: 0
		if (playtime < MIN_UPGRADE_PLAYTIME_MINUTES) {
			return ServiceResponse(
				HttpStatus.FORBIDDEN,
				JsonObject().apply {
					addProperty("result", false)
					addProperty("code", "INSUFFICIENT_PLAYTIME")
					addProperty(
						"message",
						"需游玩满 $MIN_UPGRADE_PLAYTIME_MINUTES 分钟（3 小时）后才能绑定 QQ（当前 $playtime 分钟）",
					)
					addProperty("playtime", playtime)
					addProperty("required_playtime", MIN_UPGRADE_PLAYTIME_MINUTES)
				},
			)
		}
		if (qq == null || qq < 10_000L || qq > 999_999_999_999L) {
			return error(HttpStatus.BAD_REQUEST, "INVALID_QQ", "请输入有效的 QQ 号")
		}
		if (userDbRepository.readAsync(qq) != null) {
			return error(HttpStatus.CONFLICT, "QQ_ALREADY_BOUND", "该 QQ 号已绑定其他 QO 账号")
		}
		val token = login.generateToken(32)
		UserProcess.addTaUpgradePending(user.username, user.uid, qq, token)
		Msg.putSys(
			"TA 账号 ${user.username} 请求绑定 QQ $qq 升级为正式账号，请本人在 QO 官方群内于 2 小时内发送 .approve-register $token",
		)
		return ServiceResponse(
			HttpStatus.OK,
			JsonObject().apply {
				addProperty("result", true)
				addProperty("code", "PENDING_GROUP_APPROVAL")
				addProperty("username", user.username)
				addProperty("qq", qq)
				addProperty("token", token)
				addProperty("command", ".approve-register $token")
				addProperty("expires_in", 7200)
				addProperty("playtime", playtime)
				addProperty("required_playtime", MIN_UPGRADE_PLAYTIME_MINUTES)
			},
		)
	}

	private suspend fun resolveAuthenticatedUser(userToken: String?): Mapping.Users? {
		if (userToken.isNullOrBlank()) return null
		val (identity, errorCode) = login.validate(userToken)
		if (errorCode != 0 || identity.isNullOrBlank() || identity.startsWith(QqLoginService.GUEST_PREFIX)) {
			return null
		}
		return userDbRepository.readAsync(identity)
	}

	private fun unauthorizedUser(): ServiceResponse =
		error(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "请先使用账号密码登录")

	private fun error(status: HttpStatus, code: String, message: String): ServiceResponse =
		ServiceResponse(
			status,
			JsonObject().apply {
				addProperty("result", false)
				addProperty("code", code)
				addProperty("message", message)
			},
		)

	companion object {
		const val MIN_UPGRADE_PLAYTIME_MINUTES = UserProcess.TA_UPGRADE_MIN_PLAYTIME_MINUTES
		private val USERNAME_REGEX = Regex("^[A-Za-z0-9_]{3,16}$")
	}
}
