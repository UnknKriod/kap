package me.unknkriod.kapclient.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.unknkriod.kapclient.util.Base85
import me.unknkriod.kapclient.util.LinkParser
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.serialization.json.Json

class SubscriptionManager(private val context: Context) {
    private val db = KapDatabase.getDatabase(context)
    private val securityManager = SecurityManager(context)
    private val client = OkHttpClient()
    private val json = Json { 
        ignoreUnknownKeys = true 
        coerceInputValues = true
        isLenient = true
    }

    private fun ByteArray.trimTrailingZeros(): ByteArray {
        var end = size
        while (end > 0 && this[end - 1] == 0.toByte()) {
            end--
        }
        return if (end == size) this else copyOf(end)
    }

    private fun parseSubscriptionBody(body: String): SubscriptionResponse {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) {
            throw Exception("Subscription response is empty")
        }

        val candidates = mutableListOf<String>()

        // 1. If raw body looks like JSON, prioritize it
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            candidates.add(trimmed)
        }

        // 2. Base85 decode
        try {
            val b85Bytes = Base85.decode(trimmed)
            val cleanBytes = b85Bytes.trimTrailingZeros()
            if (cleanBytes.isNotEmpty()) {
                val str = String(cleanBytes, Charsets.UTF_8).trim()
                if (str.isNotEmpty()) candidates.add(str)
            }
        } catch (e: Exception) {
            Log.d("KAP_DEBUG", "Base85 decode candidate failed: ${e.message}")
        }

        // 3. Base64 decode
        try {
            val b64Bytes = android.util.Base64.decode(trimmed, android.util.Base64.DEFAULT or android.util.Base64.URL_SAFE)
            val str = String(b64Bytes, Charsets.UTF_8).trim()
            if (str.isNotEmpty()) candidates.add(str)
        } catch (e: Exception) {
            Log.d("KAP_DEBUG", "Base64 decode candidate failed: ${e.message}")
        }

        // 4. Raw trimmed body fallback
        if (!candidates.contains(trimmed)) {
            candidates.add(trimmed)
        }

        // Try parsing candidate strings
        for (candidate in candidates) {
            val cTrimmed = candidate.trim()

            if (cTrimmed.startsWith("{")) {
                try {
                    val sub = json.decodeFromString<SubscriptionResponse>(cTrimmed)
                    if (sub.servers.isNotEmpty() || sub.name.isNotEmpty()) {
                        return sub
                    }
                } catch (e: Exception) {
                    Log.w("KAP_DEBUG", "Failed to parse JSON candidate: ${e.message}")
                }
            }

            if (cTrimmed.contains("kap-proxy://") || cTrimmed.contains("cap-proxy://")) {
                val parsedSub = parseTextLinksToResponse(cTrimmed)
                if (parsedSub != null) return parsedSub
            }
        }

        throw Exception("Invalid subscription response. Please verify that the subscription link is active and valid.")
    }

    private fun parseTextLinksToResponse(text: String): SubscriptionResponse? {
        var subName = ""
        var uid = ""
        val servers = mutableListOf<ServerInfo>()

        text.lines().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.startsWith("#")) {
                val comment = line.removePrefix("#").trim()
                if (comment.startsWith("name:", ignoreCase = true)) {
                    subName = comment.substringAfter("name:").trim()
                } else if (comment.startsWith("uid:", ignoreCase = true)) {
                    uid = comment.substringAfter("uid:").trim()
                }
            } else if (line.startsWith("kap-proxy://") || line.startsWith("cap-proxy://")) {
                LinkParser.parse(line)?.let { result ->
                    val uri = android.net.Uri.parse(line)
                    val host = uri.host ?: ""
                    val port = if (uri.port != -1) uri.port else if (result.config.insecure) 80 else 443

                    servers.add(
                        ServerInfo(
                            id = (servers.size + 1).toLong(),
                            name = result.config.name,
                            host = host,
                            port = port,
                            tls = !result.config.insecure,
                            behindCdn = result.config.behindCdn,
                            uri = line,
                            cookieUplink = result.config.cookieUplink,
                            splitUplink = result.config.splitUplink
                        )
                    )
                    if (uid.isEmpty() && result.config.uid != null) {
                        uid = result.config.uid
                    }
                }
            }
        }

        if (servers.isEmpty()) return null

        val firstPsk = LinkParser.parse(servers.first().uri)?.psk ?: ""

        return SubscriptionResponse(
            v = 1,
            name = subName.ifBlank { "Subscription" },
            uid = uid,
            psk = firstPsk,
            servers = servers
        )
    }

    suspend fun updateSubscription(subscriptionId: Long): Result<Unit> = withContext(Dispatchers.IO) {
        val sub = db.subscriptionDao().getById(subscriptionId) ?: return@withContext Result.failure(Exception("Subscription not found"))

        try {
            val request = Request.Builder().url(sub.url).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.e("KAP_DEBUG", "Update failed: HTTP ${response.code} for ${sub.url}")
                    return@withContext Result.failure(Exception("HTTP error ${response.code}"))
                }

                val body = response.body?.string() ?: ""
                if (body.isBlank()) {
                    Log.e("KAP_DEBUG", "Update failed: Empty body for ${sub.url}")
                    return@withContext Result.failure(Exception("Empty response body"))
                }

                val subData = parseSubscriptionBody(body)

                db.vpnConfigDao().deleteBySubscriptionId(subscriptionId)

                var count = 0
                subData.servers.asReversed().forEach { server ->
                    Log.i("KAP_DEBUG", "Processing server: ${server.name} with URI: ${server.uri}")
                    LinkParser.parse(server.uri)?.let { result ->
                        count++
                        var configName = result.config.name
                        val subName = subData.name.trim()

                        if (subName.isNotEmpty() && configName.startsWith(subName, ignoreCase = true)) {
                            val remainder = configName.substring(subName.length).trimStart { it == ' ' || it == '-' || it == ':' || it == '|' || it == '_' }
                            if (remainder.isNotEmpty()) {
                                configName = remainder
                            }
                        }

                        val pskToSave = if (result.psk.isNotBlank()) result.psk else subData.psk
                        val uidToSave = result.config.uid ?: subData.uid.ifBlank { null }

                        val config = result.config.copy(
                            name = configName,
                            subscriptionId = subscriptionId,
                            uid = uidToSave,
                            behindCdn = server.behindCdn || result.config.behindCdn,
                            inPool = false,
                            trafficUsed = if (server.trafficUsed != 0L) server.trafficUsed else subData.trafficUsed,
                            trafficLimit = if (server.trafficLimit != 0L) server.trafficLimit else subData.trafficLimit,
                            trafficRemaining = if (server.trafficRemaining != -1L) server.trafficRemaining else subData.trafficRemaining,
                            cookieUplink = server.cookieUplink || result.config.cookieUplink,
                            splitUplink = server.splitUplink || result.config.splitUplink
                        )
                        val id = db.vpnConfigDao().insert(config)
                        securityManager.savePsk(id, pskToSave)
                    }
                }
                Log.i("KAP_DEBUG", "Updated subscription ${sub.id}: $count servers added")

                db.subscriptionDao().update(sub.copy(
                    name = subData.name.ifBlank { sub.name },
                    lastUpdated = System.currentTimeMillis(),
                    trafficUsed = subData.trafficUsed,
                    trafficLimit = subData.trafficLimit,
                    trafficRemaining = subData.trafficRemaining,
                    expiresAt = subData.expiresAt
                ))
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Log.e("KAP_DEBUG", "Update failed", e)
            Result.failure(e)
        }
    }

    suspend fun addSubscription(name: String, url: String): Result<Long> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(url).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.e("KAP_DEBUG", "Add failed: HTTP ${response.code} for $url")
                    return@withContext Result.failure(Exception("HTTP error ${response.code}"))
                }

                val body = response.body?.string() ?: ""
                if (body.isBlank()) {
                    Log.e("KAP_DEBUG", "Add failed: Empty body for $url")
                    return@withContext Result.failure(Exception("Empty response body"))
                }

                val subData = parseSubscriptionBody(body)

                val sub = Subscription(
                    name = name.ifBlank { subData.name.ifBlank { "Subscription" } },
                    url = url,
                    lastUpdated = System.currentTimeMillis(),
                    trafficUsed = subData.trafficUsed,
                    trafficLimit = subData.trafficLimit,
                    trafficRemaining = subData.trafficRemaining,
                    expiresAt = subData.expiresAt
                )
                val subscriptionId = db.subscriptionDao().insert(sub)

                var count = 0
                subData.servers.asReversed().forEach { server ->
                    Log.i("KAP_DEBUG", "Processing server: ${server.name} with URI: ${server.uri}")
                    LinkParser.parse(server.uri)?.let { result ->
                        count++
                        var configName = result.config.name
                        val subName = subData.name.trim()

                        if (subName.isNotEmpty() && configName.startsWith(subName, ignoreCase = true)) {
                            val remainder = configName.substring(subName.length).trimStart { it == ' ' || it == '-' || it == ':' || it == '|' || it == '_' }
                            if (remainder.isNotEmpty()) {
                                configName = remainder
                            }
                        }

                        val pskToSave = if (result.psk.isNotBlank()) result.psk else subData.psk
                        val uidToSave = result.config.uid ?: subData.uid.ifBlank { null }

                        val config = result.config.copy(
                            name = configName,
                            subscriptionId = subscriptionId,
                            uid = uidToSave,
                            behindCdn = server.behindCdn || result.config.behindCdn,
                            inPool = false,
                            trafficUsed = if (server.trafficUsed != 0L) server.trafficUsed else subData.trafficUsed,
                            trafficLimit = if (server.trafficLimit != 0L) server.trafficLimit else subData.trafficLimit,
                            trafficRemaining = if (server.trafficRemaining != -1L) server.trafficRemaining else subData.trafficRemaining,
                            cookieUplink = server.cookieUplink || result.config.cookieUplink,
                            splitUplink = server.splitUplink || result.config.splitUplink
                        )
                        val id = db.vpnConfigDao().insert(config)
                        securityManager.savePsk(id, pskToSave)
                    }
                }
                Log.i("KAP_DEBUG", "Added subscription $subscriptionId: $count servers added")
                Result.success(subscriptionId)
            }
        } catch (e: Exception) {
            Log.e("KAP_DEBUG", "Add failed", e)
            Result.failure(e)
        }
    }
}
