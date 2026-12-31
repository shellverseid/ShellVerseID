package com.jarves.mh.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ApiKeyVault(context: Context) {
    private val preferences = context.getSharedPreferences("pocket_secrets", Context.MODE_PRIVATE)
    private val alias = "pocket-provider-key"

    @Synchronized
    fun put(providerId: String, secret: String) {
        if (secret.isBlank()) {
            // Saving an empty secret clears the saved key instead of keeping it.
            remove(providerId)
            return
        }
        val entries = ensurePool(providerId)
        val active = entries.firstOrNull { it.id == activeId(providerId) } ?: entries.firstOrNull()
        if (active == null) {
            add(providerId, "Primary", secret)
        } else {
            putEncrypted(secretKey(providerId, active.id), secret)
        }
    }

    @Synchronized
    fun add(providerId: String, name: String, secret: String): ApiKeyInfo {
        require(secret.isNotBlank()) { "API key cannot be empty" }
        val entries = ensurePool(providerId).toMutableList()
        val entry = ApiKeyInfo(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "API key ${entries.size + 1}" }.take(60),
            isActive = entries.isEmpty(),
        )
        putEncrypted(secretKey(providerId, entry.id), secret)
        entries += entry.copy(isActive = false)
        savePool(providerId, entries)
        if (entries.size == 1) setActiveId(providerId, entry.id)
        return entry.copy(isActive = entries.size == 1)
    }

    @Synchronized
    fun list(providerId: String): List<ApiKeyInfo> {
        val entries = ensurePool(providerId)
        val active = activeId(providerId) ?: entries.firstOrNull()?.id
        return entries.map { it.copy(isActive = it.id == active) }
    }

    @Synchronized
    fun credentials(providerId: String): List<ApiKeyCredential> = list(providerId).mapNotNull { info ->
        getEncrypted(secretKey(providerId, info.id))?.let { secret ->
            ApiKeyCredential(info.id, info.name, secret, info.isActive)
        }
    }.sortedByDescending(ApiKeyCredential::isActive)

    @Synchronized
    fun activate(providerId: String, keyId: String): Boolean {
        if (ensurePool(providerId).none { it.id == keyId }) return false
        setActiveId(providerId, keyId)
        return true
    }

    @Synchronized
    fun remove(providerId: String, keyId: String) {
        val remaining = ensurePool(providerId).filterNot { it.id == keyId }
        removeEncrypted(secretKey(providerId, keyId))
        savePool(providerId, remaining)
        if (activeId(providerId) == keyId) {
            preferences.edit().remove(activeKey(providerId)).apply()
            remaining.firstOrNull()?.let { setActiveId(providerId, it.id) }
        }
    }

    /** Decrypted copy of every saved key, grouped by provider, for password-protected backups. */
    @Synchronized
    fun exportAll(): JSONObject {
        val all = preferences.all.keys
        val providers = all.filter { it.endsWith(".pool") }.map { it.removeSuffix(".pool") } +
            all.filter { it.endsWith(".value") && ".pool." !in it }.map { it.removeSuffix(".value") }
        val result = JSONObject()
        providers.distinct().forEach { providerId ->
            val keys = JSONArray()
            credentials(providerId).forEach { credential ->
                keys.put(
                    JSONObject()
                        .put("id", credential.id)
                        .put("name", credential.name)
                        .put("secret", credential.secret)
                        .put("active", credential.isActive),
                )
            }
            if (keys.length() > 0) result.put(providerId, keys)
        }
        return result
    }

    /**
     * Replaces every saved key with [backup], re-encrypting each with this device's Keystore key.
     * The backup is fully parsed and encrypted before anything is touched, and the
     * replacement lands in a single commit, so a damaged backup cannot delete the
     * keys already on this phone.
     */
    @Synchronized
    fun importAll(backup: JSONObject) {
        val parsed = parseApiKeyBackup(backup)
        val editor = preferences.edit().clear()
        parsed.forEach { (providerId, entries) ->
            entries.forEach { entry ->
                val (iv, value) = encrypt(entry.secret)
                val storageId = secretKey(providerId, entry.id)
                editor.putString("$storageId.iv", iv)
                editor.putString("$storageId.value", value)
            }
            val pool = JSONArray()
            entries.forEach { pool.put(JSONObject().put("id", it.id).put("name", it.name)) }
            editor.putString(poolKey(providerId), pool.toString())
            editor.putString(activeKey(providerId), entries.first { it.isActive }.id)
        }
        check(editor.commit()) { "Could not save imported API keys" }
    }

    private fun encrypt(secret: String): Pair<String, String> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(cleanSecret(secret).toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) to
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    private fun putEncrypted(storageId: String, secret: String) {
        val (iv, value) = encrypt(secret)
        preferences.edit()
            .putString("$storageId.iv", iv)
            .putString("$storageId.value", value)
            .apply()
    }

    fun contains(providerId: String): Boolean = get(providerId) != null

    @Synchronized
    fun remove(providerId: String) {
        ensurePool(providerId).forEach { removeEncrypted(secretKey(providerId, it.id)) }
        preferences.edit()
            .remove("$providerId.iv")
            .remove("$providerId.value")
            .remove(poolKey(providerId))
            .remove(activeKey(providerId))
            .apply()
    }

    @Synchronized
    fun get(providerId: String): String? {
        val active = list(providerId).firstOrNull { it.isActive } ?: return null
        return getEncrypted(secretKey(providerId, active.id))
    }

    private fun getEncrypted(storageId: String): String? = runCatching {
        val iv = Base64.decode(preferences.getString("$storageId.iv", null), Base64.NO_WRAP)
        val encrypted = Base64.decode(preferences.getString("$storageId.value", null), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        // Also clean on read so keys saved before this fix (e.g. a token wrapped across lines) still work.
        cleanSecret(cipher.doFinal(encrypted).toString(Charsets.UTF_8))
    }.getOrNull()

    /**
     * API keys and OAuth tokens never contain whitespace. Terminals often wrap long tokens such as
     * `claude setup-token` output, so pasted secrets can include line breaks or a "Bearer " prefix.
     */
    private fun cleanSecret(secret: String): String =
        secret.trim()
            .replace(Regex("(?i)^bearer\\s+"), "")
            .filterNot { it == '\n' || it == '\r' || it == '\t' }
            .trim()

    private fun removeEncrypted(storageId: String) {
        preferences.edit().remove("$storageId.iv").remove("$storageId.value").apply()
    }

    private fun ensurePool(providerId: String): List<ApiKeyInfo> {
        readPool(providerId).takeIf(List<ApiKeyInfo>::isNotEmpty)?.let { return it }
        if (!preferences.contains("$providerId.value")) return emptyList()
        val legacySecret = getEncrypted(providerId) ?: return emptyList()
        val legacy = ApiKeyInfo("legacy", "Primary", true)
        // A Keystore failure here runs during app start-up; never let it crash the app (#85).
        runCatching { putEncrypted(secretKey(providerId, legacy.id), legacySecret) }
            .onFailure { return emptyList() }
        savePool(providerId, listOf(legacy))
        setActiveId(providerId, legacy.id)
        return listOf(legacy)
    }

    private fun readPool(providerId: String): List<ApiKeyInfo> = runCatching {
        val array = JSONArray(preferences.getString(poolKey(providerId), "[]"))
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { item ->
                val id = item.optString("id")
                if (id.isBlank()) null else ApiKeyInfo(id, item.optString("name").ifBlank { "API key" })
            }
        }
    }.getOrDefault(emptyList())

    private fun savePool(providerId: String, entries: List<ApiKeyInfo>) {
        val array = JSONArray()
        entries.forEach { array.put(JSONObject().put("id", it.id).put("name", it.name)) }
        preferences.edit().putString(poolKey(providerId), array.toString()).apply()
    }

    private fun activeId(providerId: String): String? = preferences.getString(activeKey(providerId), null)
    private fun setActiveId(providerId: String, id: String) = preferences.edit().putString(activeKey(providerId), id).apply()
    private fun poolKey(providerId: String) = "$providerId.pool"
    private fun activeKey(providerId: String) = "$providerId.active"
    private fun secretKey(providerId: String, id: String) = "$providerId.pool.$id"

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }
}

data class ApiKeyInfo(val id: String, val name: String, val isActive: Boolean = false)

data class ApiKeyCredential(val id: String, val name: String, val secret: String, val isActive: Boolean)

internal data class ParsedApiKey(val id: String, val name: String, val secret: String, val isActive: Boolean)

/**
 * Validates a secrets backup without touching stored keys. Throws when the
 * backup names providers but contains no usable key, so callers keep the
 * existing keys instead of replacing them with nothing. An empty object is
 * a valid "no keys" backup.
 */
internal fun parseApiKeyBackup(backup: JSONObject): Map<String, List<ParsedApiKey>> {
    val result = linkedMapOf<String, List<ParsedApiKey>>()
    backup.keys().forEach { providerId ->
        val keys = backup.optJSONArray(providerId)
            ?: throw IllegalArgumentException("Damaged API key backup")
        val entries = mutableListOf<ParsedApiKey>()
        val seenIds = mutableSetOf<String>()
        var activeId: String? = null
        for (index in 0 until keys.length()) {
            val item = keys.optJSONObject(index) ?: throw IllegalArgumentException("Damaged API key backup")
            val secret = item.optString("secret")
            if (secret.isBlank()) continue
            var id = item.optString("id").ifBlank { UUID.randomUUID().toString() }
            while (!seenIds.add(id)) id = UUID.randomUUID().toString()
            entries += ParsedApiKey(id, item.optString("name").ifBlank { "API key" }, secret, false)
            if (item.optBoolean("active")) activeId = id
        }
        if (entries.isNotEmpty()) {
            val chosen = activeId ?: entries.first().id
            result[providerId] = entries.map { it.copy(isActive = it.id == chosen) }
        }
    }
    require(backup.length() == 0 || result.isNotEmpty()) { "Damaged API key backup" }
    return result
}
