package com.baraa.masroof.domain.matching

import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.BankNetworkType
import com.baraa.masroof.domain.model.Confidence
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.MoneyDirection
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.ParsedEvent
import java.time.Instant
import java.time.LocalDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A transfer from the user's AlJazira account to his own STC wallet: AlJazira names the beneficiary
 * ("الى: FIRST PERS**", or the full name in its newer wording) and an IBAN suffix at a bank it does not map,
 * the wallet names the sender ("From FIRST PERSON / From BJAZ"). Masked, fictional values shaped like his SMS.
 */
class SameHolderTransferMatcherTest {
    private val stc = Bank("BANK_STC")
    private val wallet = AccountReference(stc, "5555")

    @Test
    fun aMaskedBeneficiaryAndTheSameSenderAMinuteLaterAreOneMoveDespiteEachBanksOwnReference() {
        val out = outgoing("FIRST PERS**")
        val inn = incoming("FIRST PERSON", localTime = T.plusMinutes(1))
        assertTrue(TransactionMatcher.hasSameHolderBridge(out.event, inn.event))
        assertEquals(listOf(TransferMatchPair(out, inn)), TransactionMatcher.findMutuallyUniquePairs(listOf(out, inn)))
    }

    @Test
    fun theFullNameWordingPairsToo() {
        val out = outgoing(" first  person ", reference = "20260101000001")
        val inn = incoming("FIRST PERSON", reference = null)
        assertEquals(1, TransactionMatcher.findMutuallyUniquePairs(listOf(out, inn)).size)
    }

    @Test
    fun anotherPersonOrANameTooShortToTellNeverBridges() {
        val inn = incoming("FIRST PERSON")
        for (name in listOf("FIRSU PERS**", "SECOND PERSON", "FIRST PERSONS", "FIRST**", "FIRSTPERSON", null)) {
            assertFalse(TransactionMatcher.compatiblePair(outgoing(name), inn), "$name")
        }
        assertFalse(TransactionMatcher.compatiblePair(outgoing("FIRST PERS**"), incoming("FIRST PERS**")))
        assertFalse(TransactionMatcher.compatiblePair(outgoing("FIRST PERS**"), incoming(null)))
    }

    @Test
    fun theSameBankOrAnotherNamedBankNeverBridges() {
        val sameBank = incoming("FIRST PERSON", bank = Bank.BANK_ALJAZIRA, destination = AccountReference(Bank.BANK_ALJAZIRA, "3402"))
        assertFalse(TransactionMatcher.hasSameHolderBridge(outgoing("FIRST PERS**").event, sameBank.event))
        val toOtherBank = outgoing("FIRST PERS**", destination = AccountReference(Bank("BANK_SNB"), "0219"))
        assertFalse(TransactionMatcher.compatiblePair(toOtherBank, incoming("FIRST PERSON")))
        val fromOtherBank = incoming("FIRST PERSON", source = AccountReference(Bank("BANK_SNB"), "0219"))
        assertFalse(TransactionMatcher.compatiblePair(outgoing("FIRST PERS**"), fromOtherBank))
        assertFalse(TransactionMatcher.compatiblePair(outgoing("FIRST PERS**", network = BankNetworkType.INTRA_BANK), incoming("FIRST PERSON")))
    }

    @Test
    fun outsideTheWindowAnotherAmountOrAnUnownedSideStaysApart() {
        val out = outgoing("FIRST PERS**")
        assertFalse(TransactionMatcher.compatiblePair(out, incoming("FIRST PERSON", localTime = T.plusMinutes(31))))
        assertFalse(TransactionMatcher.compatiblePair(out, incoming("FIRST PERSON", amount = Money.of("101.00", com.baraa.masroof.core.money.Currency.SAR))))
        assertFalse(TransactionMatcher.compatiblePair(out.copy(sourceOwnership = OwnershipStatus.UNKNOWN), incoming("FIRST PERSON")))
        assertFalse(TransactionMatcher.compatiblePair(out, incoming("FIRST PERSON").copy(destinationOwnership = OwnershipStatus.EXTERNAL)))
    }

    @Test
    fun twoFittingSendersLeaveTheTransferUnpaired() {
        val out = outgoing("FIRST PERS**")
        val first = incoming("FIRST PERSON", id = "in-1", localTime = T.plusMinutes(1))
        val second = incoming("FIRST PERSON", id = "in-2", localTime = T.plusMinutes(2))
        assertTrue(TransactionMatcher.findMutuallyUniquePairs(listOf(out, first, second)).isEmpty())
    }

    @Test
    fun aShortOrWordCutMaskNeverBridges() {
        assertFalse(TransactionMatcher.compatiblePair(outgoing("SECONDNAME A**"), incoming("SECONDNAME AHMED")))
        assertFalse(TransactionMatcher.compatiblePair(outgoing("FIRST PERSON **"), incoming("FIRST PERSONA OTHER")))
        assertTrue(TransactionMatcher.compatiblePair(outgoing("FIRST PERSON **"), incoming("FIRST PERSON OTHER")))
        // Eight visible characters (seven letters and the space) are just enough.
        assertTrue(TransactionMatcher.compatiblePair(outgoing("SARA ALI**"), incoming("SARA ALIYAH")))
    }

    @Test
    fun anIncomingLegFromBeforeTheMoneyLeftOrFromInsideTheWalletBankNeverBridges() {
        val out = outgoing("FIRST PERS**")
        assertFalse(TransactionMatcher.compatiblePair(out, incoming("FIRST PERSON", localTime = T.minusMinutes(5))))
        assertTrue(TransactionMatcher.compatiblePair(out, incoming("FIRST PERSON", localTime = T.minusMinutes(1))))
        val intra = incoming("FIRST PERSON").let { it.copy(event = it.event.copy(bankNetworkType = BankNetworkType.INTRA_BANK)) }
        assertFalse(TransactionMatcher.compatiblePair(out, intra))
    }

    /** An account-suffix bridge outranks the name, even when only the named leg has the same minute. */
    @Test
    fun everyOtherBridgeWinsOverTheHoldersName() {
        val out = outgoing("FIRST PERS**", destination = AccountReference(Bank.UNKNOWN, "2002"))
        val suffix = incoming(null, id = "in-suffix", localTime = T.plusMinutes(3), reference = null, bank = Bank("D360"),
            destination = AccountReference(Bank("D360"), "2002"))
        val named = incoming("FIRST PERSON", id = "in-named")
        assertEquals(listOf(TransferMatchPair(out, suffix)), TransactionMatcher.findMutuallyUniquePairs(listOf(out, suffix, named)))
    }

    /** The second bank's message came 14 minutes later (owner, 2026-12-26): the holder or the exact account still proves the pair. */
    @Test
    fun aLateSecondMessagePairsUpToHalfAnHourOnlyOnTheStrongestEvidence() {
        val out = outgoing("FIRST PERS**")
        val toAccount = outgoing(null, reference = null, destination = AccountReference(Bank.UNKNOWN, "2002"))
        val d360 = AccountReference(Bank("D360"), "2002")
        fun atAccount(minutes: Long) = incoming(null, localTime = T.plusMinutes(minutes), reference = null, bank = Bank("D360"), destination = d360)
        for (minutes in listOf(14L, 30L)) {
            val named = incoming("FIRST PERSON", localTime = T.plusMinutes(minutes))
            assertEquals(listOf(TransferMatchPair(out, named)), TransactionMatcher.findMutuallyUniquePairs(listOf(out, named)))
            assertTrue(TransactionMatcher.compatiblePair(toAccount, atAccount(minutes)))
        }
        assertFalse(TransactionMatcher.compatiblePair(toAccount, atAccount(31)))
        // Money never arrives before it left, and a shared reference alone keeps the short window.
        assertFalse(TransactionMatcher.compatiblePair(toAccount, atAccount(-14)))
        assertFalse(TransactionMatcher.compatiblePair(outgoing(null, reference = "R1"),
            incoming(null, reference = "R1", localTime = T.plusMinutes(14))))
        // Inside one bank the short window stays, whatever the account says.
        assertFalse(TransactionMatcher.compatiblePair(toAccount,
            atAccount(14).let { it.copy(event = it.event.copy(bank = Bank.BANK_ALJAZIRA)) }))
        // Two late messages that both fit prove nothing; one inside the short window wins over a late one.
        val late = incoming("FIRST PERSON", id = "in-late", localTime = T.plusMinutes(14))
        assertTrue(TransactionMatcher.findMutuallyUniquePairs(
            listOf(out, late, incoming("FIRST PERSON", id = "in-later", localTime = T.plusMinutes(20)))).isEmpty())
        val near = incoming("FIRST PERSON", id = "in-near", localTime = T.plusMinutes(2))
        assertEquals(listOf(TransferMatchPair(out, near)), TransactionMatcher.findMutuallyUniquePairs(listOf(out, late, near)))
    }

    private fun outgoing(
        name: String?,
        reference: String? = "2BTMS00000000001",
        destination: AccountReference = AccountReference(Bank.UNKNOWN, "9999"),
        network: BankNetworkType = BankNetworkType.INTER_BANK,
    ) = candidate("out", Bank.BANK_ALJAZIRA, MessageFamily.TRANSFER_OUT, name, reference, T, AMOUNT,
        AccountReference(Bank.BANK_ALJAZIRA, "3401"), destination, network, OwnershipStatus.OWNED, OwnershipStatus.UNKNOWN)

    private fun incoming(
        name: String?,
        id: String = "in",
        localTime: LocalDateTime = T,
        reference: String? = "*AB1C",
        amount: Money = AMOUNT,
        bank: Bank = stc,
        source: AccountReference? = null,
        destination: AccountReference = wallet,
    ) = candidate(id, bank, MessageFamily.TRANSFER_IN, name, reference, localTime, amount, source, destination, null,
        OwnershipStatus.UNKNOWN, OwnershipStatus.OWNED)

    @Suppress("LongParameterList")
    private fun candidate(
        id: String, bank: Bank, family: MessageFamily, name: String?, reference: String?, localTime: LocalDateTime,
        amount: Money, source: AccountReference?, destination: AccountReference?, network: BankNetworkType?,
        sourceOwnership: OwnershipStatus, destinationOwnership: OwnershipStatus,
    ) = TransferMatchCandidate(
        event = ParsedEvent(
            id = id, rawSmsId = "raw-$id", bank = bank, messageFamily = family,
            direction = if (family == MessageFamily.TRANSFER_OUT) MoneyDirection.OUTGOING else MoneyDirection.INCOMING,
            amount = amount, purchaseChannel = null, sourceAccountRef = source, destinationAccountRef = destination,
            cardRef = null, merchant = null, counterparty = name, occurredAt = null, bankNetworkType = network,
            confidence = Confidence(1.0), parseStatus = ParseStatus.SUCCESS,
        ),
        transactionReference = reference,
        occurredAtLocal = localTime,
        receivedAt = Instant.parse("2026-06-30T16:46:00Z"),
        sourceOwnership = sourceOwnership,
        destinationOwnership = destinationOwnership,
    )

    private companion object {
        val T: LocalDateTime = LocalDateTime.parse("2026-06-30T19:46:00")
        val AMOUNT: Money = Money.of("200.00", com.baraa.masroof.core.money.Currency.SAR)
    }
}
