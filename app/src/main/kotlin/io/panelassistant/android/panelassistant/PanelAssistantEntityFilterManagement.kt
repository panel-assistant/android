package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.Config.Companion.CONFIG_LOCK
import io.panelassistant.android.LegacyEntityAddPolicy
import io.panelassistant.android.ServedEntityFilterResult
import io.panelassistant.android.ServedEntityFilterStatus
import io.panelassistant.android.canonicalHaOrigin
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboardEntityInstanceKey
import io.panelassistant.android.dashboardEntityInstanceOrigin
import io.panelassistant.android.dashboardEntityInstanceUuid
import io.panelassistant.android.dashboardEntityTargetKey
import io.panelassistant.android.haUrl
import io.panelassistant.android.util.DashboardPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal data class PanelAssistantEntityFilterBinding(val instanceKey: String, val origin: String)

/** Optional native-session operations. The production management facade does not install this handler. */
internal class PanelAssistantEntityFilterManagement(
    private val config: Config,
    private val manager: EntityLearningManager,
    private val blobs: PanelAssistantBlobs? = null,
    private val blobDirectory: File? = null,
    private val withConsumed: ((String, () -> ServedEntityFilterResult) -> ServedEntityFilterResult?)? = null,
) {
    /** Called once as the authenticated session opens, before any of its workers are queued. */
    fun captureSession(session: PanelAssistantSession): PanelAssistantEntityFilterBinding? = synchronized(CONFIG_LOCK) {
        val uuid = session.connection?.instanceId ?: return null
        if (uuid != config.dashboardEntityInstanceUuid ||
            EntityLearningProtocol.hash("ha-instance:${uuid.lowercase()}") != config.dashboardEntityInstanceKey ||
            canonicalHaOrigin(config.haUrl) != config.dashboardEntityInstanceOrigin) return null
        PanelAssistantEntityFilterBinding(config.dashboardEntityInstanceKey, config.dashboardEntityInstanceOrigin)
    }

    suspend fun request(
        op: String,
        args: JSONObject,
        binding: PanelAssistantEntityFilterBinding?,
        admit: () -> Boolean,
    ): PanelAssistantManageReply? {
        if (op != APPLY && op != RELEASE) return null
        if (!admit()) return refused(PanelAssistantCommandProcessor.CODE_EXPIRED)
        binding ?: return refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
        if (op == RELEASE) {
            if (args.length() != 0) return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            return answer(manager.releaseServedFilter(binding.instanceKey, expectedOrigin = binding.origin, admit = admit))
        }
        val hash = (args.opt("hash") as? String)?.takeIf(HASH::matches)
            ?: return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
        val firstSet = if (args.has(FIRST_SET_TARGET)) {
            val target = args.opt(FIRST_SET_TARGET) as? JSONObject
                ?: return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            if (target.length() != 3) return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            val instance = (target.opt("instance") as? String)?.takeIf(HASH::matches)
                ?: return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            val path = target.opt("path") as? String
                ?: return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            val custodyHash = (target.opt("custody_hash") as? String)?.takeIf(CUSTODY_HASH::matches)
                ?: return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            if (path.length > MAX_SCOPE_BYTES || (path != "/" && DashboardPath.root(path) != path)) {
                return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            }
            if (instance != binding.instanceKey) return refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
            FirstSet(dashboardEntityTargetKey(instance, path), custodyHash)
        } else {
            null
        }
        val consumption = if (args.has(CONSUMPTION)) {
            (args.opt(CONSUMPTION) as? String)?.takeIf {
                firstSet != null && CONSUMPTION_ID.matches(it)
            } ?: return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
        } else null
        val expectedPolicy = if (args.has(LEGACY_ADD_POLICY)) {
            val policy = args.opt(LEGACY_ADD_POLICY) as? JSONObject
                ?: return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            val static = policy.opt("auto_static") as? Boolean
            val runtime = policy.opt("auto_runtime") as? Boolean
            if (policy.length() != 2 || static == null || runtime == null) {
                return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            }
            LegacyEntityAddPolicy(static, runtime)
        } else null
        val keys = args.keys().asSequence().toSet() - setOf(FIRST_SET_TARGET, CONSUMPTION, LEGACY_ADD_POLICY)
        val ids = try {
            when (keys) {
                setOf("hash", "entity_ids") -> {
                    require(args.toString().toByteArray(Charsets.UTF_8).size <= INLINE_BYTES)
                    entityIds(requireNotNull(args.opt("entity_ids") as? JSONArray))
                }
                setOf("hash", "blob") -> {
                    val reference = PanelAssistantBlobs.reference(args.optJSONObject("blob"), MAX_BLOB_BYTES)
                        ?: return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
                    val carrier = blobs ?: return failed()
                    val file = File.createTempFile("served-filter-", ".json", blobDirectory)
                    try {
                        val fetched = carrier.download(reference, file)
                        if (!admit()) return refused(PanelAssistantCommandProcessor.CODE_EXPIRED)
                        when (fetched) {
                            PanelAssistantBlobs.Fetched.MISMATCH -> return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
                            PanelAssistantBlobs.Fetched.UNAVAILABLE, PanelAssistantBlobs.Fetched.DISK_FULL -> return failed()
                            PanelAssistantBlobs.Fetched.WRITTEN -> withContext(Dispatchers.IO) {
                                val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                                    .decode(ByteBuffer.wrap(file.readBytes())).toString()
                                validateArraySyntax(text)
                                entityIds(JSONArray(text))
                            }
                        }
                    } finally {
                        file.delete()
                    }
                }
                else -> return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            }
        } catch (_: IllegalArgumentException) {
            return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
        } catch (_: org.json.JSONException) {
            return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
        } catch (_: java.nio.charset.CharacterCodingException) {
            return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
        } catch (_: java.io.IOException) {
            return failed()
        }
        return answer(manager.applyServedFilter(
            binding.instanceKey, ids, hash, expectedOrigin = binding.origin,
            expectedFirstTarget = firstSet?.targetKey, expectedFirstCustodyHash = firstSet?.custodyHash,
            expectedLegacyAddPolicy = expectedPolicy, expectedConsumption = consumption, withConsumed = withConsumed, admit = admit,
        ))
    }

    private data class FirstSet(val targetKey: String, val custodyHash: String)

    private fun entityIds(array: JSONArray): List<String> {
        require(array.length() <= EntityFilterProtocol.MAX_ENTITY_IDS)
        val ids = (0 until array.length()).map { index ->
            val id = requireNotNull(array.opt(index) as? String)
            require(id.length <= 255 && EntityFilterProtocol.isEntityId(id))
            id
        }
        return EntityFilterProtocol.normalize(ids)
    }

    /** JSONTokener accepts extensions, so blob syntax is checked before it decodes string escapes. */
    private fun validateArraySyntax(text: String) {
        var at = 0
        fun whitespace() { while (at < text.length && text[at] in " \t\r\n") at++ }
        fun take(char: Char): Boolean = (text.getOrNull(at) == char).also { if (it) at++ }
        whitespace()
        require(take('['))
        whitespace()
        if (!take(']')) {
            do {
                whitespace()
                require(take('"'))
                while (!take('"')) {
                    require(at < text.length)
                    val char = text[at++]
                    require(char >= ' ')
                    if (char == '\\') {
                        require(at < text.length)
                        when (text[at++]) {
                            'u' -> repeat(4) { require(at < text.length && text[at++] in "0123456789abcdefABCDEF") }
                            '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                            else -> throw IllegalArgumentException("invalid escape")
                        }
                    }
                }
                whitespace()
            } while (take(','))
            require(take(']'))
        }
        whitespace()
        require(at == text.length)
    }

    private fun answer(result: ServedEntityFilterResult): PanelAssistantManageReply = when (result.status) {
        ServedEntityFilterStatus.APPLIED -> PanelAssistantManageReply(
            PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, JSONObject().put("pending", result.pending),
        )
        ServedEntityFilterStatus.EXPIRED -> refused(PanelAssistantCommandProcessor.CODE_EXPIRED)
        ServedEntityFilterStatus.INVALID_VALUE -> refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
        ServedEntityFilterStatus.NOT_COMMANDABLE, ServedEntityFilterStatus.STALE_INSTANCE ->
            refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
        ServedEntityFilterStatus.PERSIST_FAILED -> failed()
    }

    private fun refused(code: String) = PanelAssistantManageReply(PanelAssistantTransportProtocol.OUTCOME_REFUSED, code, null)
    private fun failed() = PanelAssistantManageReply(PanelAssistantTransportProtocol.OUTCOME_FAILED, PanelAssistantCommandProcessor.CODE_FAILED, null)

    companion object {
        const val CAPABILITY = "entity_filter"
        const val APPLY = "entity_filter.apply"
        const val RELEASE = "entity_filter.release"
        private const val FIRST_SET_TARGET = "first_set_target"
        private const val LEGACY_ADD_POLICY = "legacy_add_policy"
        private const val CONSUMPTION = "consumption"
        private val CONSUMPTION_ID = Regex("^[A-Za-z0-9_-]{1,128}$")
        private val HASH = Regex("^[0-9a-f]{16}$")
        private val CUSTODY_HASH = Regex("^[0-9a-f]{64}$")
        private const val MAX_SCOPE_BYTES = 4096
        private const val INLINE_BYTES = 256 * 1024
        // Fifty thousand maximum-length ids plus JSON quotes, commas and enclosing brackets.
        private const val MAX_BLOB_BYTES = 50_000L * 258L + 1L
    }
}
