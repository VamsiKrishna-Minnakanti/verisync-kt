package io.github.vamsikrishna.verisync.sync

/**
 * Result of pushing a single revision-fenced [OutboxMutation] to a remote API.
 */
public sealed interface PushResult {
    /** Server committed the mutation and echoed back its exact [revision] token. */
    public data class Acknowledged(public val revision: String) : PushResult

    /** Server rejected the bearer token (HTTP 401); client must preserve outbox and re-auth. */
    public data object Unauthorized : PushResult

    /** Transient network timeout, offline state, or 5xx error; mutation remains queued with backoff. */
    public data class TransientFailure(public val reason: String) : PushResult

    /**
     * Non-retryable permanent rejection (e.g., HTTP 400/422 payload validation error).
     * Quarantined into `deadLetterOutbox` immediately to prevent head-of-line queue blocking.
     */
    public data class PermanentRejection(
        public val httpStatus: Int,
        public val reason: String,
    ) : PushResult
}

/**
 * Result of fetching an authoritative remote snapshot for an [OwnerScope.Authenticated].
 */
public sealed interface FetchResult<out T> {
    public data class Success<T>(public val records: Map<String, T>) : FetchResult<T>
    public data object Unauthorized : FetchResult<Nothing>
    public data class TransientFailure(public val reason: String) : FetchResult<Nothing>
}

/**
 * Network transport abstraction decoupled from Retrofit, Ktor, or Supabase SDKs.
 */
public interface SyncTransport<T> {
    public suspend fun pushMutation(
        owner: OwnerScope.Authenticated,
        mutation: OutboxMutation<T>,
    ): PushResult

    public suspend fun fetchRemoteSnapshot(
        owner: OwnerScope.Authenticated,
    ): FetchResult<T>
}
