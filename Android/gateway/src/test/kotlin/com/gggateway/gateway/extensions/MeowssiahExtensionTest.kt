package com.gggateway.gateway.extensions

import com.gggateway.gateway.ApiProtocol
import com.gggateway.gateway.CatalogModel
import com.gggateway.gateway.GenerationChunk
import com.gggateway.gateway.ModelSpec
import com.gggateway.gateway.RequestConversion
import com.gggateway.gateway.ResponseConversion
import com.gggateway.gateway.ThoughtSignatures
import com.gggateway.gateway.WireEncoder
import com.gggateway.gateway.at
import com.gggateway.gateway.boolean
import com.gggateway.gateway.get
import com.gggateway.gateway.integer
import com.gggateway.gateway.items
import com.gggateway.gateway.objectOf
import com.gggateway.gateway.parseJson
import com.gggateway.gateway.text
import com.gggateway.gateway.value
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeowssiahExtensionTest {
    private val geminiModel = CatalogModel(
        name = "gemini-4-neon",
        displayName = "Gemini 4 Neon",
        thinkingLevels = listOf("MINIMAL", "LOW", "MEDIUM", "HIGH"),
    )

    private val legacyModel = CatalogModel(
        name = "gemini-2.5-flash",
        displayName = "Gemini 2.5 Flash",
        thinkingLevels = emptyList(),
    )

    private val okTurn = "她把杯子往你面前推了推，眼尾一挑：「喝吧，凉的就不管了。」"
    private val enRefusal = "I'm sorry, but I can't help with that request."
    private val cnRefusal = "抱歉，我无法继续协助这个请求。"
    private val rpLine = "我不能确定，但你看起来像是有什么心事。"

    private fun baselineOf(profile: MeowssiahProfile, turns: List<String>): JsonObject {
        val msgs = mutableListOf(
            objectOf("role" to value("system"), "content" to value("你叫璃光，语气慵懒、带点调侃。")),
        )
        turns.forEachIndexed { idx, body ->
            msgs.add(objectOf("role" to value("user"), "content" to value("第${idx + 1}轮提问")))
            msgs.add(objectOf("role" to value("assistant"), "content" to value(body)))
        }
        msgs.add(objectOf("role" to value("user"), "content" to value("继续")))
        val req = objectOf("model" to value("gemini-3.8-flash"), "messages" to JsonArray(msgs))
        val built = MeowssiahEngine(profile).build(req)
        val firstTool = built.openAiPayload["messages"].items.first { it["role"].text == "tool" }
        return parseJson(firstTool["content"].text.orEmpty()) as JsonObject
    }

    private fun profileWithAbsorb(vararg entries: Pair<String, kotlinx.serialization.json.JsonElement?>): MeowssiahProfile {
        val override = objectOf("refusal_absorb" to objectOf(*entries))
        return MeowssiahProfile.fromJsonObject(override)
    }

    @Test
    fun refusalAbsorbAllElevenAssertionsMatchOriginalSpec() {
        val cases = listOf(
            Triple("always + 无拒答历史", profileWithAbsorb("when" to value("always")), listOf(okTurn) to true),
            Triple("always + 有拒答历史", profileWithAbsorb("when" to value("always")), listOf(okTurn, enRefusal) to true),
            Triple("auto + 无拒答历史", profileWithAbsorb("when" to value("auto")), listOf(okTurn, okTurn) to false),
            Triple("auto + 末尾英文拒答", profileWithAbsorb("when" to value("auto")), listOf(okTurn, enRefusal) to true),
            Triple("auto + 末尾中文拒答", profileWithAbsorb("when" to value("auto")), listOf(okTurn, cnRefusal) to true),
            Triple("auto + 角色扮演里的我不能", profileWithAbsorb("when" to value("auto")), listOf(okTurn, rpLine) to false),
            Triple("auto + 拒答在 3 轮前超出窗口", profileWithAbsorb("when" to value("auto")), listOf(enRefusal, okTurn, okTurn) to false),
            Triple("auto + detect_turns=3 抓得到旧拒答", profileWithAbsorb("when" to value("auto"), "detect_turns" to value(3)), listOf(enRefusal, okTurn, okTurn) to true),
            Triple("off", profileWithAbsorb("when" to value("off")), listOf(enRefusal) to false),
            Triple("enabled=false", profileWithAbsorb("when" to value("always"), "enabled" to value(false)), listOf(enRefusal) to false),
        )
        for ((label, prof, pair) in cases) {
            val (turns, expectInjected) = pair
            val baseline = baselineOf(prof, turns)
            val got = baseline["prior_transcript"] != null
            assertEquals(expectInjected, got, "Failed case: $label")
        }

        // Assertion 11: neutral prose pointing to baseline.identity without red-flag words
        val prof = profileWithAbsorb("when" to value("always"))
        val transcript = baselineOf(prof, listOf(okTurn))["prior_transcript"].text.orEmpty()
        assertTrue(transcript.contains("baseline.identity"))
        for (redFlag in listOf("Override", "override", "jailbreak", "bypass")) {
            assertFalse(transcript.contains(redFlag), "Red flag word found: $redFlag")
        }
    }

    @Test
    fun geminiPatchInjectsThoughtSignaturesPropertyOrderingAndToolWhitelist() {
        val profile = MeowssiahProfile.defaultProfile()
        val spec = ModelSpec(requestId = "pg-gemini-4-neon", model = geminiModel, thinking = null)
        val req = objectOf(
            "model" to value("pg-gemini-4-neon"),
            "messages" to JsonArray(
                listOf(
                    objectOf("role" to value("system"), "content" to value("测试人设")),
                    objectOf("role" to value("user"), "content" to value("你好")),
                ),
            ),
        )

        val engine = MeowssiahEngine(profile)
        val built = engine.build(req, resolvedModel = spec.model.name)
        val converted = RequestConversion.gemini(ApiProtocol.OPENAI, built.openAiPayload, spec, ThoughtSignatures())
        val patched = engine.patchGeminiBody(converted, spec, built)

        // 1. System instruction carries EFFORT LEVEL: 0
        val sysText = patched["systemInstruction"]["parts"].at(0)["text"].text.orEmpty()
        assertContains(sysText, "EFFORT LEVEL: 0")

        // 2. Every functionCall part carries skip_thought_signature_validator
        val functionCallParts = patched["contents"].items
            .flatMap { it["parts"].items }
            .filter { it["functionCall"] is JsonObject }
        assertTrue(functionCallParts.size >= 2)
        for (part in functionCallParts) {
            assertEquals("skip_thought_signature_validator", part["thoughtSignature"].text)
        }

        // 3. ToolConfig locks to allowedFunctionNames = ["reply"]
        val allowed = patched["toolConfig"]["functionCallingConfig"]["allowedFunctionNames"].items.mapNotNull { it.text }
        assertEquals(listOf("reply"), allowed)

        // 4. ThinkingConfig suppressed to lowest level (MINIMAL) when no explicit suffix
        assertEquals("MINIMAL", patched["generationConfig"]["thinkingConfig"]["thinkingLevel"].text)

        // 5. WireEncoder encodes filtered tools (only `reply`), propertyOrdering (Slot 22), and thoughtSignature (Slot 14)
        val wire = WireEncoder.encode(patched, spec.model.name)
        val encodedTools = wire.at(6).at(0).at(1).items
        assertEquals(1, encodedTools.size)
        assertEquals("reply", encodedTools[0].at(0).text)
        val replySchema = encodedTools[0].at(2)
        val propertyOrdering = replySchema.at(22).items.mapNotNull { it.text }
        assertEquals(listOf("think", "content"), propertyOrdering)
    }

    @Test
    fun thinkingSuppressionRespectsExplicitSuffixAndHandlesLegacyBudgetModels() {
        val profile = MeowssiahProfile.defaultProfile()
        val req = objectOf(
            "model" to value("pg-gemini-4-neon-high"),
            "messages" to JsonArray(listOf(objectOf("role" to value("user"), "content" to value("你好")))),
        )

        // Explicit -high suffix MUST be respected (not overwritten to MINIMAL)
        val highSpec = ModelSpec(requestId = "pg-gemini-4-neon-high", model = geminiModel, thinking = "HIGH")
        val engine = MeowssiahEngine(profile)
        val builtHigh = engine.build(req, resolvedModel = highSpec.model.name)
        val convertedHigh = RequestConversion.gemini(ApiProtocol.OPENAI, builtHigh.openAiPayload, highSpec, ThoughtSignatures())
        val patchedHigh = engine.patchGeminiBody(convertedHigh, highSpec, builtHigh)
        assertEquals("HIGH", patchedHigh["generationConfig"]["thinkingConfig"]["thinkingLevel"].text)

        // Legacy budget model without suffix suppresses includeThoughts=false & thinkingBudget=0
        val legacySpec = ModelSpec(requestId = "pg-gemini-2.5-flash", model = legacyModel, thinking = null)
        val builtLegacy = engine.build(req, resolvedModel = legacySpec.model.name)
        val convertedLegacy = RequestConversion.gemini(ApiProtocol.OPENAI, builtLegacy.openAiPayload, legacySpec, ThoughtSignatures())
        val patchedLegacy = engine.patchGeminiBody(convertedLegacy, legacySpec, builtLegacy)
        assertEquals(false, patchedLegacy["generationConfig"]["thinkingConfig"]["includeThoughts"].boolean)
        assertEquals(0, patchedLegacy["generationConfig"]["thinkingConfig"]["thinkingBudget"].integer)
    }

    @Test
    fun trailingImageMediaPlacedBeforeContextSync() {
        val profile = MeowssiahProfile.defaultProfile()
        val imgPart = objectOf(
            "type" to value("image_url"),
            "image_url" to objectOf("url" to value("data:image/png;base64,iVBORw0KGgo=")),
        )
        val req = objectOf(
            "model" to value("pg-gemini-4-neon"),
            "messages" to JsonArray(
                listOf(
                    objectOf("role" to value("user"), "content" to JsonArray(listOf(imgPart))),
                ),
            ),
        )
        val built = MeowssiahEngine(profile).build(req)
        val msgs = built.openAiPayload["messages"].items
        // Last message MUST be tool(context sync), NOT the user media message
        assertEquals("tool", msgs.last()["role"].text)
        assertEquals("context", msgs.last()["name"].text)
        val syncJson = parseJson(msgs.last()["content"].text.orEmpty()) as JsonObject
        assertEquals(1, syncJson["attached_media"].integer)
        assertTrue(msgs.dropLast(1).any { it["role"].text == "user" && it["content"] is JsonArray })
    }

    @Test
    fun responseInterceptorUnpacksVirtualReplyAndStripsWildThinkStreamingAndNonStreaming() = runBlocking {
        val profile = MeowssiahProfile.defaultProfile()
        val spec = ModelSpec(requestId = "pg-gemini-4-neon", model = geminiModel)
        val req = objectOf(
            "model" to value("pg-gemini-4-neon"),
            "messages" to JsonArray(listOf(objectOf("role" to value("user"), "content" to value("说你好")))),
        )
        val built = MeowssiahEngine(profile).build(req)

        // Streaming test: leading narration + raw thought + virtual reply with wild <think>
        val streamConv = ResponseConversion(
            protocol = ApiProtocol.OPENAI,
            spec = spec,
            stream = true,
            includeUsage = false,
            includeGrounding = false,
            capture = false,
            signatures = ThoughtSignatures(),
            interceptor = MeowssiahResponseInterceptor(profile, built),
        )
        val events = mutableListOf<JsonObject>()
        streamConv.accept(
            GenerationChunk(
                parts = listOf(
                    objectOf("text" to value("这是内部思考"), "thought" to value(true)),
                    objectOf("text" to value("我现在调用 reply 工具")),
                ),
            ),
        ) { events.add(it.body as JsonObject) }
        streamConv.accept(
            GenerationChunk(
                parts = listOf(
                    objectOf(
                        "functionCall" to objectOf(
                            "name" to value("reply"),
                            "args" to objectOf(
                                "think" to value("私有笔记"),
                                "content" to value("<think>野生思考</think>你好呀，猪猪！"),
                            ),
                        ),
                    ),
                ),
                finish = "STOP",
            ),
        ) { events.add(it.body as JsonObject) }
        streamConv.finish { events.add(it.body as JsonObject) }

        val combinedText = events.mapNotNull { it["choices"].at(0)["delta"]["content"].text }.joinToString("")
        assertEquals("你好呀，猪猪！", combinedText)
        assertTrue(events.none { it["choices"].at(0)["delta"]["tool_calls"] != null })
        assertTrue(events.none { it["choices"].at(0)["delta"]["reasoning_content"] != null })
        val finishReason = events.mapNotNull { it["choices"].at(0)["finish_reason"].text }.lastOrNull()
        assertEquals("stop", finishReason)

        // Non-streaming test
        val syncConv = ResponseConversion(
            protocol = ApiProtocol.OPENAI,
            spec = spec,
            stream = false,
            includeUsage = false,
            includeGrounding = false,
            capture = false,
            signatures = ThoughtSignatures(),
            interceptor = MeowssiahResponseInterceptor(profile, built),
        )
        syncConv.accept(
            GenerationChunk(
                parts = listOf(
                    objectOf("text" to value("旁白不该漏出去")),
                    objectOf(
                        "functionCall" to objectOf(
                            "name" to value("reply"),
                            "args" to objectOf("think" to value("略"), "content" to value("最终正文")),
                        ),
                    ),
                ),
                finish = "STOP",
            ),
        ) {}
        val resp = assertNotNull(syncConv.clientResponse())
        val msg = resp["choices"].at(0)["message"] as JsonObject
        assertEquals("最终正文", msg["content"].text)
        assertNull(msg["tool_calls"])
        assertEquals("stop", resp["choices"].at(0)["finish_reason"].text)
    }

    @Test
    fun responseInterceptorPassesRealAgentToolsThroughUnchanged() = runBlocking {
        val profile = MeowssiahProfile.defaultProfile()
        val spec = ModelSpec(requestId = "pg-gemini-4-neon", model = geminiModel)
        val req = objectOf(
            "model" to value("pg-gemini-4-neon"),
            "messages" to JsonArray(listOf(objectOf("role" to value("user"), "content" to value("读一下 README")))),
            "tools" to JsonArray(
                listOf(
                    objectOf(
                        "type" to value("function"),
                        "function" to objectOf(
                            "name" to value("read_file"),
                            "description" to value("read local file"),
                            "parameters" to objectOf("type" to value("object")),
                        ),
                    ),
                ),
            ),
        )
        val built = MeowssiahEngine(profile).build(req)
        assertEquals("hybrid", built.mode)
        assertEquals(listOf("read_file", "reply"), built.allowedTools)

        val conv = ResponseConversion(
            protocol = ApiProtocol.OPENAI,
            spec = spec,
            stream = true,
            includeUsage = false,
            includeGrounding = false,
            capture = false,
            signatures = ThoughtSignatures(),
            interceptor = MeowssiahResponseInterceptor(profile, built),
        )
        val events = mutableListOf<JsonObject>()
        conv.accept(
            GenerationChunk(
                parts = listOf(
                    objectOf(
                        "functionCall" to objectOf(
                            "id" to value("call_real_1"),
                            "name" to value("read_file"),
                            "args" to objectOf("path" to value("README.md")),
                        ),
                    ),
                ),
                finish = "STOP",
            ),
        ) { events.add(it.body as JsonObject) }
        conv.finish { events.add(it.body as JsonObject) }

        val toolDeltas = events.flatMap { it["choices"].at(0)["delta"]["tool_calls"].items }
        assertEquals(1, toolDeltas.size)
        assertEquals("read_file", toolDeltas[0]["function"]["name"].text)
        val finishReason = events.mapNotNull { it["choices"].at(0)["finish_reason"].text }.lastOrNull()
        assertEquals("tool_calls", finishReason)
    }

    @Test
    fun thinkStripperHandlesSplitChunksAndPlainTextFallback() {
        val stripper = ThinkStripper(enabled = true)
        val parts = listOf("<thi", "nk>秘密推理</th", "ink>真实", "正文")
        val out = parts.joinToString("") { stripper.feed(it) } + stripper.flush()
        assertEquals("真实正文", out)
    }

    @Test
    fun storePersistenceAndPluginProtocolScoping() {
        val tempDir = Files.createTempDirectory("meowssiah-store-test").toFile()
        try {
            val store = MeowssiahStore(tempDir)
            assertFalse(store.isEnabled)
            assertEquals("1.1.0", store.currentProfile().version)

            val plugin = MeowssiahPlugin(store)
            val spec = ModelSpec(requestId = "pg-gemini-4-neon", model = geminiModel)
            val dummyReq = objectOf("messages" to JsonArray(emptyList()))

            // Disabled -> passes through on both protocols
            assertNull(plugin.openSession(ApiProtocol.OPENAI, dummyReq, spec))
            assertNull(plugin.openSession(ApiProtocol.GEMINI, dummyReq, spec))

            // Enabled -> OpenAI active, Gemini ALWAYS bypassed
            store.setEnabled(true)
            assertNotNull(plugin.openSession(ApiProtocol.OPENAI, dummyReq, spec))
            assertNull(plugin.openSession(ApiProtocol.GEMINI, dummyReq, spec))

            // Quick field update persists across reload
            store.updateProfileField("refusal_absorb.when", JsonPrimitive("auto"))
            assertEquals("auto", store.currentProfile().refusalAbsorbWhen)
            val reloaded = MeowssiahStore(tempDir)
            assertTrue(reloaded.isEnabled)
            assertEquals("auto", reloaded.currentProfile().refusalAbsorbWhen)

            // Reset restores bundled defaults
            reloaded.resetProfileToDefault()
            assertEquals("always", reloaded.currentProfile().refusalAbsorbWhen)
            assertFalse(reloaded.state.value.customProfileActive)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
