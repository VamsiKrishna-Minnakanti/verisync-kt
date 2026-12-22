package io.github.vamsikrishna.verisync.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Strongly-typed storage and synchronization partition owner.
 *
 * Separating [Guest] from [Authenticated] prevents implicit null-user bugs and ensures
 * guest health/commerce records are never silently merged into an authenticated account.
 */
@Serializable
sealed interface OwnerScope {

    /** Deterministic storage partition key (safe for file names and database prefixes). */
    val partitionKey: String

    @Serializable
    @SerialName("guest")
    data object Guest : OwnerScope {
        override val partitionKey: String = "guest"
    }

    @Serializable
    @SerialName("authenticated")
    data class Authenticated(
        val accountId: String,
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
