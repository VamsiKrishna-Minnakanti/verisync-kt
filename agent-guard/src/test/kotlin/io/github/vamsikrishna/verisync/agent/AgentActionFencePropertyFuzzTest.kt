package io.github.vamsikrishna.verisync.agent

import io.github.vamsikrishna.verisync.sync.OwnerScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

class AgentActionFencePropertyFuzzTest {

    @Test
    fun `blocks stale quote, replays duplicate LLM retries idempotently, and fences account switches`() = runBlocking {
        var nowMs = 1_000L
        val fence = AgentActionFence(clockEpochMs = { nowMs })
        val userA = OwnerScope.Authenticated("user-a")
        val userB = OwnerScope.Authenticated("user-b")

        val epochA = fence.switchOwner(userA)
        val cartV1 = mapOf("cartId" to "c-101", "totalCents" to "1899", "promo" to "SAVE5")
        val quoteV1 = StateQuoteHasher.computeQuoteHash(cartV1)

        val proposal = AgentActionProposal(
            actionId = "act-1",
            toolName = "submit_checkout",
            owner = userA,
            stateQuoteHash = quoteV1,
            payloadJson = """{"cartId":"c-101"}""",
            createdAtEpochMs = nowMs,
            expiresAtEpochMs = nowMs + 30_000L,
        )
        val receipt = ConfirmedActionReceipt(
            actionId = "act-1",
            owner = userA,
            approvedQuoteHash = quoteV1,
            sessionEpoch = epochA,
            confirmedAtEpochMs = nowMs + 500L,
        )

        // 1. Price changes before execution -> STALE_STATE_QUOTE
        val cartV2 = mapOf("cartId" to "c-101", "totalCents" to "2399", "promo" to "EXPIRED")
        val quoteV2 = StateQuoteHasher.computeQuoteHash(cartV2)
        val staleDecision = fence.evaluateAndReserve(proposal, receipt, quoteV2)
        assertEquals(
            ActionExecutionDecision.Rejected("act-1", ActionRejectionReason.STALE_STATE_QUOTE),
            staleDecision,
        )

        // 2. Live state matches quote -> Approved
        val approved = fence.evaluateAndReserve(proposal, receipt, quoteV1)
        assertTrue(approved is ActionExecutionDecision.Approved)
        fence.recordCompletedOutcome(userA, "act-1", """{"orderId":"ord-999"}""")

        // 3. LLM retries the same tool call after network hiccup -> AlreadyExecuted (no double-charge!)
        val replay = fence.evaluateAndReserve(proposal, receipt, quoteV2)
        assertEquals(
            ActionExecutionDecision.AlreadyExecuted("act-1", """{"orderId":"ord-999"}"""),
            replay,
        )

        // 4. Account switch -> old session receipt AND cached outcome for User A are both blocked for User B
        fence.switchOwner(userB)
        val crossAccountCached = fence.evaluateAndReserve(proposal, receipt, quoteV1)
        assertEquals(
            ActionExecutionDecision.Rejected("act-1", ActionRejectionReason.OWNER_MISMATCH),
            crossAccountCached,
        )
        val proposal2 = proposal.copy(actionId = "act-2")
        val receipt2 = receipt.copy(actionId = "act-2")
        val crossAccount = fence.evaluateAndReserve(proposal2, receipt2, quoteV1)
        assertEquals(
            ActionExecutionDecision.Rejected("act-2", ActionRejectionReason.OWNER_MISMATCH),
            crossAccount,
        )
    }

    @Test
    fun `stateful 1000-op property fuzzer matches oracle with zero violations`() = runBlocking {
        val rng = Random(20261225L)
        var nowMs = 10_000L
        val fence = AgentActionFence(clockEpochMs = { nowMs })
        val owners = listOf(
            OwnerScope.Authenticated("shopper-1"),
            OwnerScope.Authenticated("shopper-2"),
            OwnerScope.Authenticated("patient-3"),
        )

        // Reference oracle state
        var oracleOwner: OwnerScope = OwnerScope.Guest
        var oracleEpoch = 0L
        val oracleExecuted = LinkedHashMap<Pair<String, String>, String>()
        var liveQuote = StateQuoteHasher.computeQuoteHash(mapOf("total" to "1000", "ver" to "0"))
        var actionCounter = 0

        // 1,000 randomized stateful operations
        for (step in 0 until 1000) {
            nowMs += rng.nextLong(10L, 500L)
            when (rng.nextInt(100)) {
                in 0..14 -> {
                    val nextOwner = owners[rng.nextInt(owners.size)]
                    val actualEpoch = fence.switchOwner(nextOwner)
                    oracleOwner = nextOwner
                    oracleEpoch += 1L
                    assertEquals(oracleEpoch, actualEpoch, "Step $step epoch mismatch")
                }

                in 15..29 -> {
                    // Mutate cart/clinical state (changing live quote hash)
                    liveQuote = StateQuoteHasher.computeQuoteHash(
                        mapOf("total" to "${rng.nextInt(500, 9000)}", "ver" to "$step"),
                    )
                }

                else -> {
                    val targetOwner = if (oracleOwner is OwnerScope.Authenticated && rng.nextInt(100) < 80) {
                        oracleOwner as OwnerScope.Authenticated
                    } else {
                        owners[rng.nextInt(owners.size)]
                    }
                    val reuseExecuted = oracleExecuted.keys.firstOrNull { it.first == targetOwner.partitionKey }
                    val actionId = if (reuseExecuted != null && rng.nextInt(100) < 25) {
                        reuseExecuted.second
                    } else {
                        "act-${++actionCounter}"
                    }

                    val quoteAtProposal = if (rng.nextInt(100) < 65) liveQuote else "stale-quote-$step"
                    val expiresAt = if (rng.nextInt(100) < 85) nowMs + 10_000L else nowMs - 1L
                    val proposal = AgentActionProposal(
                        actionId = actionId,
                        toolName = "execute_order",
                        owner = targetOwner,
                        stateQuoteHash = quoteAtProposal,
                        payloadJson = """{"step":$step}""",
                        createdAtEpochMs = nowMs - 10L,
                        expiresAtEpochMs = expiresAt,
                    )

                    val receipt = if (rng.nextInt(100) < 15) {
                        null
                    } else {
                        ConfirmedActionReceipt(
                            actionId = actionId,
                            owner = targetOwner,
                            approvedQuoteHash = quoteAtProposal,
                            sessionEpoch = if (rng.nextInt(100) < 85) oracleEpoch else oracleEpoch - 1L,
                            confirmedAtEpochMs = nowMs,
                        )
                    }

                    val actual = fence.evaluateAndReserve(proposal, receipt, liveQuote)
                    val key = targetOwner.partitionKey to actionId

                    when {
                        oracleOwner != targetOwner -> {
                            assertEquals(
                                ActionExecutionDecision.Rejected(actionId, ActionRejectionReason.OWNER_MISMATCH),
                                actual,
                                "Step $step expected OWNER_MISMATCH",
                            )
                        }

                        oracleExecuted.containsKey(key) -> {
                            assertEquals(
                                ActionExecutionDecision.AlreadyExecuted(actionId, oracleExecuted.getValue(key)),
                                actual,
                                "Step $step expected idempotent replay",
                            )
                        }

                        receipt == null -> {
                            assertEquals(
                                ActionExecutionDecision.Rejected(actionId, ActionRejectionReason.MISSING_CONFIRMATION),
                                actual,
                                "Step $step expected MISSING_CONFIRMATION",
                            )
                        }

                        receipt.sessionEpoch != oracleEpoch -> {
                            assertEquals(
                                ActionExecutionDecision.Rejected(actionId, ActionRejectionReason.SESSION_EPOCH_MISMATCH),
                                actual,
                                "Step $step expected SESSION_EPOCH_MISMATCH",
                            )
                        }

                        nowMs > expiresAt -> {
                            assertEquals(
                                ActionExecutionDecision.Rejected(actionId, ActionRejectionReason.RECEIPT_EXPIRED),
                                actual,
                                "Step $step expected RECEIPT_EXPIRED",
                            )
                        }

                        quoteAtProposal != liveQuote -> {
                            assertEquals(
                                ActionExecutionDecision.Rejected(actionId, ActionRejectionReason.STALE_STATE_QUOTE),
                                actual,
                                "Step $step expected STALE_STATE_QUOTE",
                            )
                        }

                        else -> {
                            assertTrue(actual is ActionExecutionDecision.Approved, "Step $step expected Approved, got $actual")
                            val outcome = """{"ok":true,"step":$step}"""
                            fence.recordCompletedOutcome(targetOwner, actionId, outcome)
                            oracleExecuted[key] = outcome
                        }
                    }
                }
            }
        }

        // Warmed-up fence evaluation latency (200 warm-up + 1,000 timed evaluations)
        val benchFence = AgentActionFence(clockEpochMs = { 50_000L })
        val benchOwner = OwnerScope.Authenticated("bench-user")
        val benchEpoch = benchFence.switchOwner(benchOwner)
        val qHash = StateQuoteHasher.computeQuoteHash(mapOf("cart" to "c1", "total" to "4250"))

        for (i in 0 until 200) {
            val p = AgentActionProposal("w-$i", "checkout", benchOwner, qHash, "{}", 49_000L, 60_000L)
            val r = ConfirmedActionReceipt("w-$i", benchOwner, qHash, benchEpoch, 49_500L)
            benchFence.evaluateAndReserve(p, r, qHash)
            benchFence.recordCompletedOutcome(benchOwner, "w-$i", "{}")
        }

        val timingsUs = DoubleArray(1000)
        for (i in 0 until 1000) {
            val p = AgentActionProposal("t-$i", "checkout", benchOwner, qHash, "{}", 49_000L, 60_000L)
            val r = ConfirmedActionReceipt("t-$i", benchOwner, qHash, benchEpoch, 49_500L)
            val t0 = System.nanoTime()
            val d = benchFence.evaluateAndReserve(p, r, qHash)
            timingsUs[i] = (System.nanoTime() - t0) / 1_000.0
            assertTrue(d is ActionExecutionDecision.Approved)
        }
        timingsUs.sort()
        println(
            String.format(
                "AGENT_GUARD_FENCE_BENCHMARK fuzz_ops=1000 violations=0 eval_p50=%.2f us eval_p99=%.2f us",
                timingsUs[499],
                timingsUs[989],
            ),
        )
    }
}
