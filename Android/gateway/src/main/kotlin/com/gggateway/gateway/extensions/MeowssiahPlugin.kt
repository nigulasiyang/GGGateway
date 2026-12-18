package com.gggateway.gateway.extensions

import com.gggateway.gateway.ApiProtocol
import com.gggateway.gateway.ModelSpec
import kotlinx.serialization.json.JsonObject

/**
 * GatewayPlugin implementation that integrates Meowssiah Protocol Proxy cleanly into GGGateway.
 * Active only when:
 *   1. The global Meowssiah toggle in MeowssiahStore is enabled.
 *   2. The incoming request uses the OpenAI Chat Completions protocol (/v1/chat/completions).
 * Native Gemini (/v1beta/...) endpoints always pass through untouched.
 */
class MeowssiahPlugin(
    private val store: MeowssiahStore,
) : GatewayPlugin {
    override val id: String = "meowssiah"
    override val displayName: String = "Meowssiah 协议层"

    override fun openSession(
        protocol: ApiProtocol,
        request: JsonObject,
        spec: ModelSpec,
    ): GatewayPluginSession? {
        if (!store.isEnabled) return null
        if (protocol != ApiProtocol.OPENAI) return null
        val profile = store.currentProfile()
        return MeowssiahSession(profile)
    }

    private class MeowssiahSession(
        private val profile: MeowssiahProfile,
    ) : GatewayPluginSession {
        private val engine = MeowssiahEngine(profile)
        private var built: MeowssiahBuilt? = null

        override fun rewriteClientRequest(
            protocol: ApiProtocol,
            request: JsonObject,
            spec: ModelSpec,
        ): JsonObject {
            val result = engine.build(request, resolvedModel = spec.model.name)
            built = result
            return result.openAiPayload
        }

        override fun rewriteGeminiRequest(
            protocol: ApiProtocol,
            originalClientRequest: JsonObject,
            geminiBody: JsonObject,
            spec: ModelSpec,
        ): JsonObject {
            val current = built ?: return geminiBody
            return engine.patchGeminiBody(geminiBody, spec, current)
        }

        override fun responseInterceptor(): GatewayResponseInterceptor? {
            val current = built ?: return null
            return MeowssiahResponseInterceptor(profile, current)
        }
    }
}
