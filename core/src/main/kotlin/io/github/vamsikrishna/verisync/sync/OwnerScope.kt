package io.github.vamsikrishna.verisync.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Strongly-typed storage and synchronization partition owner.
 */
@Serializable
public sealed interface OwnerScope {

    /** Deterministic storage partition key (safe for file names and database columns). */
    public val partitionKey: String

    @Serializable
    @SerialName("guest")
    public data object Guest : OwnerScope {
        override val partitionKey: String = "guest"
    }

    @Serializable
    @SerialName("authenticated")
    public data class Authenticated(
        public val accountId: String,
    ) : OwnerScope {
        init {
            require(accountId.isNotBlank()) { "accountId must not be blank" }
            require(accountId.none { it == '/' || it == '\\' || it.isWhitespace() }) {
                "accountId must not contain path separators or whitespace: '$accountId'"
            }
        }

        override val partitionKey: String = "account_$accountId"
    }
}
