package org.qo.datas

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonSyntaxException
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import org.qo.utils.Logger
import org.qo.services.messageServices.Msg
import org.springframework.stereotype.Service
import java.io.FileReader
import java.io.IOException
import java.security.MessageDigest
import java.nio.charset.StandardCharsets
import java.net.URI

enum class AuthLevel {
    STANDARD,
    TA
}

data class Node(
    @SerializedName("name") val name: String,
    @SerializedName("id") val id: Int,
    @SerializedName("role") val role: Role,
    @SerializedName("token") val token: String,
    @SerializedName("level") val level: AuthLevel? = null,
) {
    fun effectiveLevel(): AuthLevel = level ?: if (role == Role.TA) AuthLevel.TA else AuthLevel.STANDARD

    fun validate(id: Int, token: String): Boolean {
        return id == this.id && MessageDigest.isEqual(
            this.token.toByteArray(StandardCharsets.UTF_8),
            token.toByteArray(StandardCharsets.UTF_8)
        )
    }
}

data class MessageIn(
    @SerializedName("id") val id: String? = null,
    @SerializedName("message") val message: String,
    @SerializedName("from") val from: Int,
    @SerializedName("token") val token: String,
    @SerializedName("type") val data: String,
    @SerializedName("time") val time: Long,
    @SerializedName("sender") val sender: String,
    @SerializedName("images") val images: List<String>? = emptyList(),
) {
    fun doHideToken() : JsonObject {
        return JsonObject().apply {
            id?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_MESSAGE_ID_LENGTH }
                ?.let { addProperty("id", it) }
            addProperty("message", message)
            addProperty("from", from)
            addProperty("sender", sender)
            addProperty("time", time)
            add("images", Gson().toJsonTree(normalizeImageUrls(images.orEmpty())))
        }
    }
}

internal fun normalizeImageUrls(urls: List<String>): List<String> =
    urls.asSequence()
        .map(String::trim)
        .filter { it.length in 1..MAX_IMAGE_URL_LENGTH }
        .filter(::isHttpUrl)
        .distinct()
        .take(MAX_IMAGES_PER_MESSAGE)
        .toList()

private fun isHttpUrl(value: String): Boolean =
    try {
        val uri = URI(value)
        (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)) &&
            !uri.host.isNullOrBlank()
    } catch (_: IllegalArgumentException) {
        false
    }

private const val MAX_IMAGES_PER_MESSAGE = 8
private const val MAX_IMAGE_URL_LENGTH = 2048
private const val MAX_MESSAGE_ID_LENGTH = 256

enum class Role {
    SERVER,
    ROOT_NODE,
    CHILD_NODE,
    TA
}
@Service
class Nodes {
    private val SERVER_NODES = "nodes.json"
    private val gson = Gson()
    var nodesData: List<Node> = try {
        val reader = FileReader(SERVER_NODES)
        val nodeListType = object : TypeToken<List<Node>>() {}.type
        gson.fromJson(reader, nodeListType)
    } catch (e: IOException) {
        Logger.log("No nodes data found.", Logger.LogLevel.ERROR)
        emptyList()
    }

    fun validate_message(input: String): Boolean {
        return try {
            val messageIn = gson.fromJson(input, MessageIn::class.java)
            nodesData.any { node ->
                if (node.effectiveLevel() == AuthLevel.STANDARD && node.validate(messageIn.from, messageIn.token)) {
                    Msg.put(messageIn.doHideToken())
                    true
                } else {
                    false
                }
            }
        } catch (e: JsonSyntaxException) {
            Logger.log("Invalid message format: ${e.message}", Logger.LogLevel.ERROR)
            false
        }
    }
    fun getServerFromToken(input: String): Int {
        return getServerFromToken(input, AuthLevel.STANDARD)
    }

    fun getServerFromToken(input: String, minLevel: AuthLevel): Int {
        val node = getNodeFromToken(input) ?: return -1
        return when (minLevel) {
            AuthLevel.STANDARD -> if (node.effectiveLevel() == AuthLevel.STANDARD) node.id else -1
            AuthLevel.TA -> node.id
        }
    }

    /**
     * Returns the server slot ID only when [input] belongs to a TA-level node.
     * Boxed return type prevents Mockito unstubbed mocks (defaulting to null) from colliding with slot 0.
     */
    fun getTaServerId(input: String): Int? {
        val node = getNodeFromToken(input) ?: return null
        return if (node.effectiveLevel() == AuthLevel.TA && node.id >= 0) node.id else null
    }

    fun isTaNodeToken(input: String?): Boolean {
        if (input.isNullOrBlank()) return false
        return getNodeFromToken(input)?.effectiveLevel() == AuthLevel.TA
    }

    fun getServerIdByName(name: String): Int? {
        return nodesData.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }?.id
    }

    fun getNodeFromToken(input: String): Node? {
        return nodesData.firstOrNull {
            MessageDigest.isEqual(
                it.token.toByteArray(StandardCharsets.UTF_8),
                input.toByteArray(StandardCharsets.UTF_8)
            )
        }
    }
}
