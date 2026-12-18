package com.gggateway.gateway.extensions

import com.gggateway.gateway.ApiProtocol
import com.gggateway.gateway.ModelSpec
import kotlinx.serialization.json.JsonObject

/**
 * Per-request interceptor that transforms decoded upstream Gemini parts
 * before ResponseConversion formats them for the client.
 */
interface GatewayResponseInterceptor {
    /** Transform a batch of decoded upstream Gemini parts for the current chunk. */
    fun transformParts(parts: List<JsonObject>, stream: Boolean): List<JsonObject> = parts

    /** Flush any buffered trailing parts right before finishing the response. */
    fun flushTrailingParts(): List<JsonObject> = emptyList()

    /** Optional override of the OpenAI finish_reason (e.g. "stop" vs "tool_calls"). */
    fun overrideOpenAiFinishReason(defaultReason: String): String = defaultReason
}

/**
 * Per-request session opened by a GatewayPlugin when it chooses to participate
 * in an incoming gateway request.
 */
interface GatewayPluginSession {
    /** Rewrite the raw client request JSON before RequestConversion.gemini(). */
    fun rewriteClientRequest(
        protocol: ApiProtocol,
        request: JsonObject,
        spec: ModelSpec,
    ): JsonObject = request

    /** Rewrite or patch the converted Gemini JSON right before WireEncoder.encode(). */
    fun rewriteGeminiRequest(
        protocol: ApiProtocol,
        originalClientRequest: JsonObject,
        geminiBody: JsonObject,
        spec: ModelSpec,
    ): JsonObject = geminiBody

    /** Optional response interceptor for this request; null leaves response handling untouched. */
    fun responseInterceptor(): GatewayResponseInterceptor? = null
}

/**
 * Extensible plugin contract for GGGateway request/response middleware.
 * Future plugins (prompt injection, custom filters, client adapters, etc.) can implement
 * this interface and register into GatewayPluginRegistry without modifying gateway core.
 */
interface GatewayPlugin {
    val id: String
    val displayName: String

    /**
     * Open a per-request session if this plugin applies to the incoming request,
     * or return null to pass through with zero overhead.
     */
    fun openSession(protocol: ApiProtocol, request: JsonObject, spec: ModelSpec): GatewayPluginSession?
}

/**
 * Composes multiple GatewayResponseInterceptors in order.
 */
internal class CompositeResponseInterceptor(
    private val interceptors: List<GatewayResponseInterceptor>,
) : GatewayResponseInterceptor {
    override fun transformParts(parts: List<JsonObject>, stream: Boolean): List<JsonObject> {
        var current = parts
        for (interceptor in interceptors) {
            current = interceptor.transformParts(current, stream)
        }
        return current
    }

    override fun flushTrailingParts(): List<JsonObject> {
        val flushed = mutableListOf<JsonObject>()
        for (index in interceptors.indices) {
            var tail = interceptors[index].flushTrailingParts()
            for (next in (index + 1) until interceptors.size) {
                if (tail.isEmpty()) break
                tail = interceptors[next].transformParts(tail, stream = true)
            }
            flushed.addAll(tail)
        }
        return flushed
    }

    override fun overrideOpenAiFinishReason(defaultReason: String): String {
        var reason = defaultReason
        for (interceptor in interceptors) {
            reason = interceptor.overrideOpenAiFinishReason(reason)
        }
        return reason
    }
}

/**
 * Active pipeline built for a single gateway request from all participating plugins.
 */
class GatewayPluginPipeline(
    private val sessions: List<GatewayPluginSession>,
) {
    val isEmpty: Boolean get() = sessions.isEmpty()

    fun rewriteClientRequest(protocol: ApiProtocol, request: JsonObject, spec: ModelSpec): JsonObject {
        var current = request
        for (session in sessions) {
            current = session.rewriteClientRequest(protocol, current, spec)
        }
        return current
    }

    fun rewriteGeminiRequest(
        protocol: ApiProtocol,
        originalClientRequest: JsonObject,
        geminiBody: JsonObject,
        spec: ModelSpec,
    ): JsonObject {
        var current = geminiBody
        for (session in sessions) {
            current = session.rewriteGeminiRequest(protocol, originalClientRequest, current, spec)
        }
        return current
    }

    fun responseInterceptor(): GatewayResponseInterceptor? {
        val list = sessions.mapNotNull { it.responseInterceptor() }
        return when (list.size) {
            0 -> null
            1 -> list.first()
            else -> CompositeResponseInterceptor(list)
        }
    }

    companion object {
        val EMPTY = GatewayPluginPipeline(emptyList())
    }
}

/**
 * Registry holding all installed GatewayPlugins.
 */
class GatewayPluginRegistry(
    private val plugins: List<GatewayPlugin> = emptyList(),
) {
    fun openPipeline(protocol: ApiProtocol, request: JsonObject, spec: ModelSpec): GatewayPluginPipeline {
        if (plugins.isEmpty()) return GatewayPluginPipeline.EMPTY
        val sessions = plugins.mapNotNull { it.openSession(protocol, request, spec) }
        return if (sessions.isEmpty()) GatewayPluginPipeline.EMPTY else GatewayPluginPipeline(sessions)
    }

    companion object {
        val EMPTY = GatewayPluginRegistry(emptyList())
    }
}
