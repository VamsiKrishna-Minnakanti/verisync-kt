package io.github.vamsikrishna.verisync.sync

/**
 * Result of pushing a single revision-fenced [OutboxMutation] to a remote API
 * (e.g., `POST /api/mobile/v1/meals/mutations`).
 */
sealed interface PushResult {
    /** Server committed the mutation and echoed back its exact [revision] token. */
    data class Acknowledged(val revision: String) : PushResult

    /** Server rejected the bearer token (HTTP 401); client must preserve outbox and re-auth. */
    data object Unauthorized : PushResult

    /** Transient network timeout, offline state, or 5xx error; mutation remains queued. */
    data class TransientFailure(val reason: String) : PushResult
}

/**
 * Result of fetching an authoritative remote snapshot for an [OwnerScope.Authenticated].
 */
sealed interface FetchResult<out T> {
    data class Success<T>(val records: Map<String, T>) : FetchResult<T>
    data object Unauthorized : FetchResult<Nothing>
    data class TransientFailure(val reason: String) : FetchResult<Nothing>
}

/**
 * Network transport abstraction decoupled from Retrofit, Ktor, or Supabase SDKs.
 */
interface SyncTransport<T> {
    suspend fun pushMutation(
        owner: OwnerScope.Authenticated,
        mutation: OutboxMutation<T>,
    ): PushResult

    suspend fun fetchRemoteSnapshot(
        owner: OwnerScope.Authenticated,
    ): FetchResult<T>
}
