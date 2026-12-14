package com.udnahc.opentasks.data.auth

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

const val MAX_FIREBASE_CONFIG_BYTES = 256 * 1024
internal val firebaseProjectIdPattern = Regex("[a-z][a-z0-9-]{4,28}[a-z0-9]")
private val firebaseApiKeyPattern = Regex("[A-Za-z0-9_-]{1,256}")
internal val pocketBaseIdPattern = Regex("[A-Za-z0-9_-]{1,128}")

/** Only client settings. A PocketBase destination includes the instance observed during setup. */
@Serializable
sealed interface BackendConfig {
    val mode: CacheMode
    val canonicalEndpoint: String
    val serverInstanceId: String
    val capabilityVersion: Int get() = 1

    @Serializable
    @SerialName("firebase")
    data class Firebase(val projectId: String, val apiKey: String, val storageBucket: String) : BackendConfig {
        init {
            require(projectId.matches(firebaseProjectIdPattern))
            require(apiKey.matches(firebaseApiKeyPattern))
            require(storageBucket == "$projectId.appspot.com" || storageBucket == "$projectId.firebasestorage.app")
        }

        override val mode get() = CacheMode.FIREBASE
        override val canonicalEndpoint get() = projectId
        override val serverInstanceId get() = projectId

        override fun toString() = "Firebase(projectId=$projectId, storageBucket=$storageBucket)"
    }

    @Serializable
    @SerialName("pocketbase-v1")
    data class PocketBase(val origin: String, val instanceId: String) : BackendConfig {
        init {
            require(origin == canonicalPocketBaseOrigin(origin))
            require(instanceId.matches(pocketBaseIdPattern))
        }

        override val mode get() = CacheMode.POCKETBASE_V1
        override val canonicalEndpoint get() = origin
        override val serverInstanceId get() = instanceId
    }

    fun binding(accountId: String, epoch: Long): CacheBinding =
        CacheBinding(canonicalEndpoint, serverInstanceId, accountId, capabilityVersion, epoch, mode)
            .also { require(it.isValidRemoteBinding()) }

    fun matches(binding: CacheBinding): Boolean =
        binding.isValidRemoteBinding() && binding.mode == mode && binding.canonicalEndpoint == canonicalEndpoint &&
            binding.serverInstanceId == serverInstanceId && binding.capabilityVersion == capabilityVersion

    // A binding predates saved buckets. Once stored, even the other valid suffix is a destination change.
    fun sameDestination(other: BackendConfig): Boolean = when (this) {
        is Firebase -> other is Firebase && projectId == other.projectId && storageBucket == other.storageBucket
        is PocketBase -> this == other
    }
}

@Serializable
data class BackendSettings(
    val active: BackendConfig? = null,
    val pending: BackendConfig? = null,
    val remembered: BackendConfig? = null,
    val rejectedBinding: CacheBinding? = null,
    val rejectedSequence: Long = 0L,
    val verifiedImportId: String? = null,
)

fun canonicalPocketBaseOrigin(input: String): String {
    val text = input.trim()
    require(text.length <= 270 && text.all { it.code in 33..126 })
    val http = text.startsWith("http://", ignoreCase = true)
    require(http || text.startsWith("https://", ignoreCase = true))
    val defaultPort = if (http) 80 else 443
    val authority = text.substringAfter("://").removeSuffix("/")
    val rawHost = if (authority.startsWith('[')) {
        authority.substringBefore(']') + "]"
    } else authority.substringBefore(':')
    require(authority.startsWith(rawHost))
    val suffix = authority.removePrefix(rawHost)
    val port = if (suffix.isEmpty()) defaultPort else {
        require(suffix.matches(portSuffix))
        suffix.drop(1).toInt().also { require(it in 1..65535) }
    }
    // HTTP must never depend on a DNS answer, even for the loopback alias.
    val host = if (http && rawHost.equals("localhost", ignoreCase = true)) "127.0.0.1" else rawHost.lowercase()
    val canonical = if (host.startsWith('[')) {
        val address = canonicalIpv6(host.drop(1).dropLast(1))
        if (http) require(address == "0:0:0:0:0:0:0:1" || address.substringBefore(':').toInt(16) in 0xfc00..0xfdff)
        "[$address]"
    } else {
        val labels = host.split('.')
        require(host.length <= 253 && labels.all { it.matches(hostLabel) })
        // Reject shorthand, octal and hex addresses that engines can interpret differently.
        if (http || labels.last().matches(numericLabel)) {
            require(labels.size == 4 && labels.all { label ->
                val value = label.toIntOrNull()
                value != null && value in 0..255 && value.toString() == label
            })
            if (http) require(when (labels.first()) {
                "10", "127" -> true
                "172" -> labels[1].toInt() in 16..31
                "192" -> labels[1] == "168"
                else -> false
            })
        }
        host
    }
    val scheme = if (http) "http" else "https"
    return "$scheme://$canonical" + if (port == defaultPort) "" else ":$port"
}

private val hostLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val numericLabel = Regex("[0-9]+|0x[0-9a-f]+")
private val portSuffix = Regex(":[0-9]{1,5}")
private val ipv6Group = Regex("[a-f0-9]{1,4}")

private fun canonicalIpv6(address: String): String {
    val parts = address.split("::")
    require(parts.size <= 2)
    fun groups(part: String) = if (part.isEmpty()) emptyList() else part.split(':').map {
        require(it.matches(ipv6Group))
        it.toInt(16).toString(16)
    }
    val left = groups(parts.first())
    val right = if (parts.size == 2) groups(parts.last()) else emptyList()
    val gap = 8 - left.size - right.size
    require(if (parts.size == 2) gap > 0 else gap == 0)
    return (left + List(gap) { "0" } + right).joinToString(":")
}

fun parseFirebaseJson(bytes: ByteArray): BackendConfig.Firebase {
    if (bytes.size > MAX_FIREBASE_CONFIG_BYTES) accountFailure(AccountFailure.TOO_LARGE)
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: Exception) {
        invalidFile()
    }
    return parseClientSettings(text.removePrefix("\uFEFF"))
}

fun parseFirebaseJson(content: String): BackendConfig.Firebase {
    if (content.length > MAX_FIREBASE_CONFIG_BYTES || content.encodeToByteArray().size > MAX_FIREBASE_CONFIG_BYTES) {
        accountFailure(AccountFailure.TOO_LARGE)
    }
    return parseClientSettings(content.removePrefix("\uFEFF"))
}

private fun parseClientSettings(text: String): BackendConfig.Firebase {
    return try {
        val members = text.memberCount()
        val root = Json.parseToJsonElement(text) as? JsonObject ?: invalidFile()
        // JsonObject keeps only the last duplicate. Reject ambiguous fields, including escaped aliases.
        require(root.checkedMemberCount() == members)
        if (root.keys == setOf("projectId", "apiKey", "storageBucket")) {
            BackendConfig.Firebase(root.string("projectId"), root.string("apiKey"), root.string("storageBucket"))
        } else {
            require(root.keys.all { it == "project_info" || it == "client" || it == "configuration_version" })
            val project = root["project_info"] as? JsonObject ?: invalidFile()
            val clients = root["client"] as? JsonArray ?: invalidFile()
            val keys = clients.flatMap { client ->
                val entries = (client as? JsonObject)?.get("api_key") as? JsonArray ?: invalidFile()
                require(entries.isNotEmpty())
                entries.map { (it as? JsonObject)?.string("current_key") ?: invalidFile() }
            }
            val key = keys.distinct().singleOrNull() ?: invalidFile()
            BackendConfig.Firebase(project.string("project_id"), key, project.string("storage_bucket"))
        }
    } catch (_: Exception) {
        invalidFile()
    }
}

private fun invalidFile(): Nothing = accountFailure(AccountFailure.INVALID_FILE)

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalidFile()

private val privilegedFields = setOf(
    "privatekey", "privatekeyid", "clientemail", "clientsecret", "serviceaccount", "refreshtoken", "password",
)
private val jsonInteger = Regex("-?(0|[1-9][0-9]*)")

private fun JsonElement.checkedMemberCount(): Int {
    return when (this) {
        is JsonObject -> {
            require(keys.none { it.lowercase().replace("_", "") in privilegedFields })
            size + values.sumOf { it.checkedMemberCount() }
        }
        is JsonArray -> sumOf { it.checkedMemberCount() }
        is JsonPrimitive -> {
            require(this == JsonNull || isString || booleanOrNull != null || content.matches(jsonInteger))
            require(content != "service_account" && "PRIVATE KEY-----" !in content)
            0
        }
    }
}

private fun String.memberCount(): Int {
    var quoted = false
    var escaped = false
    var count = 0
    var depth = 0
    for (char in this) {
        when {
            escaped -> escaped = false
            quoted && char == '\\' -> escaped = true
            char == '"' -> quoted = !quoted
            !quoted && char == ':' -> count++
            !quoted && (char == '[' || char == '{') -> require(++depth <= 24)
            !quoted && (char == ']' || char == '}') -> require(--depth >= 0)
            quoted && char.code < 32 -> invalidFile()
        }
    }
    return count
}
