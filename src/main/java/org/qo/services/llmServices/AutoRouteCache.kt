package org.qo.services.llmServices

import kotlinx.coroutines.CompletableDeferred
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.time.Duration.Companion.minutes

// Owned by one decision configuration. A provider reload starts with an empty cache.
internal class AutoRouteCache(private val clock: () -> Long = System::nanoTime) {
	private class Entry(val mode: String, val created: Long)
	private val recent = LinkedHashMap<String, Entry>(64, 0.75f, true)
	private val pending = mutableMapOf<String, CompletableDeferred<String?>>()

	private fun lookup(key: String, hasConversation: Boolean): String? {
		val entry = recent[key] ?: return null
		if (hasConversation || clock() - entry.created < 10.minutes.inWholeNanoseconds) return entry.mode
		recent.remove(key)
		return null
	}

	suspend fun resolve(uid: Long, conversation: String?, body: String, decide: suspend () -> String?): String {
		val id = conversation?.trim()?.takeIf { it.isNotEmpty() }
		val key = digest(uid, id, body)
		val own = CompletableDeferred<String?>()
		val existing = synchronized(recent) {
			lookup(key, id != null)?.let { return it }
			pending.putIfAbsent(key, own)
		}
		if (existing != null) return existing.await() ?: "fast"
		var mode: String? = null
		try {
			mode = decide()
			return mode ?: "fast"
		} finally {
			synchronized(recent) {
				pending.remove(key)
				if (mode != null) {
					recent[key] = Entry(mode, clock())
					if (recent.size > 4096) recent.remove(recent.keys.first())
				}
			}
			own.complete(mode)
		}
	}

	private fun digest(uid: Long, conversation: String?, body: String): String {
		val hash = MessageDigest.getInstance("SHA-256")
		val scope = if (conversation == null) "request" else "conversation"
		hash.update("$uid/$scope/".toByteArray())
		return HexFormat.of().formatHex(hash.digest((conversation ?: body).toByteArray()))
	}
}
