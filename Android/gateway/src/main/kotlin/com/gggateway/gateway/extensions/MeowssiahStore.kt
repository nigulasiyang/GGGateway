package com.gggateway.gateway.extensions

import com.gggateway.gateway.parseJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class MeowssiahSettings(
    val enabled: Boolean = false,
)

data class MeowssiahUiState(
    val enabled: Boolean = false,
    val customProfileActive: Boolean = false,
    val profileVersion: String = "1.1.0",
    val profileName: String = "Meowssiah Protocol Profile",
    val replyToolName: String = "reply",
    val stateToolName: String = "context",
    val refusalAbsorbWhen: String = "always",
    val effortLevelZero: Boolean = true,
    val rawProfileJson: String = "",
)

/**
 * Isolated persistence for Meowssiah settings and custom profile.json.
 * Stored under its own directory (e.g. noBackupFilesDir/extensions) so upstream
 * changes to GatewayState / GatewayPreferences never conflict with Meowssiah data.
 */
class MeowssiahStore(
    private val directory: File,
) {
    private val lock = Any()
    private val settingsFile = File(directory, "meowssiah-settings.json")
    private val profileFile = File(directory, "meowssiah-profile.json")
    private val prettyJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    @Volatile
    private var settings: MeowssiahSettings = loadSettings()

    @Volatile
    private var profileMtime: Long = -1L

    @Volatile
    private var cachedProfile: MeowssiahProfile = loadProfileLocked()

    @Volatile
    private var cachedRawProfile: String = loadRawProfileLocked()

    private val stateFlow = MutableStateFlow(buildUiState())
    val state: StateFlow<MeowssiahUiState> = stateFlow.asStateFlow()

    val isEnabled: Boolean get() = settings.enabled

    fun currentProfile(): MeowssiahProfile {
        val mtime = if (profileFile.isFile) profileFile.lastModified() else -1L
        if (mtime != profileMtime) {
            synchronized(lock) {
                val latest = if (profileFile.isFile) profileFile.lastModified() else -1L
                if (latest != profileMtime) {
                    cachedProfile = loadProfileLocked()
                    cachedRawProfile = loadRawProfileLocked()
                    stateFlow.value = buildUiState()
                }
            }
        }
        return cachedProfile
    }

    fun setEnabled(enabled: Boolean) {
        synchronized(lock) {
            val next = settings.copy(enabled = enabled)
            writeAtomic(settingsFile, prettyJson.encodeToString(next))
            settings = next
            stateFlow.value = buildUiState()
        }
    }

    fun saveCustomProfile(rawJson: String): MeowssiahProfile {
        val parsed = parseJson(rawJson) as? JsonObject
            ?: throw IllegalArgumentException("profile.json 顶层必须是 JSON 对象")
        val merged = MeowssiahProfile.fromJsonObject(parsed)
        val formatted = prettyJson.encodeToString(JsonElement.serializer(), parsed)
        synchronized(lock) {
            writeAtomic(profileFile, formatted)
            profileMtime = profileFile.lastModified()
            cachedProfile = merged
            cachedRawProfile = formatted
            stateFlow.value = buildUiState()
        }
        return merged
    }

    fun updateProfileField(dotted: String, newValue: JsonElement): MeowssiahProfile {
        synchronized(lock) {
            val base = runCatching { parseJson(cachedRawProfile) as? JsonObject }.getOrNull()
                ?: MeowssiahProfile.bundledDefaults
            val updated = MeowssiahProfile.withNestedValue(base, dotted, newValue)
            val merged = MeowssiahProfile.fromJsonObject(updated)
            val formatted = prettyJson.encodeToString(JsonElement.serializer(), updated)
            writeAtomic(profileFile, formatted)
            profileMtime = profileFile.lastModified()
            cachedProfile = merged
            cachedRawProfile = formatted
            stateFlow.value = buildUiState()
            return merged
        }
    }

    fun resetProfileToDefault(): MeowssiahProfile {
        synchronized(lock) {
            if (profileFile.exists()) {
                profileFile.delete()
            }
            profileMtime = -1L
            cachedProfile = MeowssiahProfile.defaultProfile()
            cachedRawProfile = MeowssiahProfile.bundledRawJson
            stateFlow.value = buildUiState()
            return cachedProfile
        }
    }

    private fun loadSettings(): MeowssiahSettings {
        if (!settingsFile.isFile) return MeowssiahSettings()
        return runCatching {
            prettyJson.decodeFromString<MeowssiahSettings>(settingsFile.readText(Charsets.UTF_8))
        }.getOrElse { MeowssiahSettings() }
    }

    private fun loadRawProfileLocked(): String {
        if (!profileFile.isFile) return MeowssiahProfile.bundledRawJson
        return runCatching { profileFile.readText(Charsets.UTF_8) }
            .getOrElse { MeowssiahProfile.bundledRawJson }
    }

    private fun loadProfileLocked(): MeowssiahProfile {
        if (!profileFile.isFile) {
            profileMtime = -1L
            return MeowssiahProfile.defaultProfile()
        }
        val mtime = profileFile.lastModified()
        val loaded = runCatching {
            MeowssiahProfile.fromRawJson(profileFile.readText(Charsets.UTF_8))
        }.getOrElse {
            MeowssiahProfile.defaultProfile()
        }
        profileMtime = mtime
        return loaded
    }

    private fun buildUiState(): MeowssiahUiState {
        val prof = cachedProfile
        return MeowssiahUiState(
            enabled = settings.enabled,
            customProfileActive = profileFile.isFile,
            profileVersion = prof.version,
            profileName = prof.name,
            replyToolName = prof.replyName,
            stateToolName = prof.stateName,
            refusalAbsorbWhen = prof.refusalAbsorbWhen,
            effortLevelZero = prof.effortLevelZeroEnabled,
            rawProfileJson = cachedRawProfile,
        )
    }

    private fun writeAtomic(target: File, content: String) {
        directory.mkdirs()
        val temp = File(directory, "${target.name}.tmp")
        temp.writeText(content, Charsets.UTF_8)
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
