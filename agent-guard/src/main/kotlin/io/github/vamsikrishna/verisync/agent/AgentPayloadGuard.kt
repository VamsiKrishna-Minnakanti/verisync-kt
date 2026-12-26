package io.github.vamsikrishna.verisync.agent

/**
 * Framework-agnostic outbound/inbound payload boundary that pairs [OnDevicePiiRedactor]
 * with a request-scoped [RedactionVault].
 *
 * Designed to drop directly into an Android OkHttp `Interceptor` or Ktor `HttpClient`
 * plugin without adding HTTP-client transitive dependencies to `:agent-guard`.
 */
public class AgentPayloadGuard(
    private val redactor: OnDevicePiiRedactor = OnDevicePiiRedactor(),
) {
    /**
     * Executes [networkCall] with a redacted outbound payload and optionally rehydrates
     * local placeholders in the returned string before immediately wiping the [RedactionVault].
     */
    public suspend fun executeProtected(
        rawOutboundPayload: String,
        rehydrateResponse: Boolean = true,
        networkCall: suspend (sanitizedOutboundPayload: String, redaction: RedactionResult) -> String,
    ): Pair<String, RedactionResult> {
        val vault = RedactionVault()
        return try {
            val redaction = redactor.redact(rawOutboundPayload, vault)
            val rawResponse = networkCall(redaction.sanitizedText, redaction)
            val finalResponse = if (rehydrateResponse) vault.rehydrate(rawResponse) else rawResponse
            finalResponse to redaction
        } finally {
            vault.clear()
        }
    }
}
