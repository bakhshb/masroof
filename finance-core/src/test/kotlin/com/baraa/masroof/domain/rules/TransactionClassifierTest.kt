package com.baraa.masroof.domain.rules

import com.baraa.masroof.domain.model.BankNetworkType
import com.baraa.masroof.domain.model.CardType
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.PurchaseChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TransactionClassifierTest {

    private val ownedAccount = ResolvedContainerFacts(
        kind = ContainerKind.ACCOUNT,
        ownership = OwnershipStatus.OWNED,
    )
    private val externalAccount = ResolvedContainerFacts(
        kind = ContainerKind.ACCOUNT,
        ownership = OwnershipStatus.EXTERNAL,
    )
    private val ownedCreditCard = ResolvedContainerFacts(
        kind = ContainerKind.CARD,
        ownership = OwnershipStatus.OWNED,
        knownCardType = CardType.CREDIT,
    )
    private val ownedDebitCard = ResolvedContainerFacts(
        kind = ContainerKind.CARD,
        ownership = OwnershipStatus.OWNED,
        knownCardType = CardType.DEBIT,
    )
    private val unknownAccount = ResolvedContainerFacts(
        kind = ContainerKind.ACCOUNT,
        ownership = OwnershipStatus.UNKNOWN,
    )

    @Test
    fun ownedToOwned_sameBank_isSelfTransfer() {
        val result = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.TRANSFER_OUT,
                source = ownedAccount,
                destination = ownedAccount,
                bankNetworkType = BankNetworkType.INTRA_BANK,
            ),
        )

        val classified = result as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.SELF_TRANSFER, classified.transactionType)
    }

    @Test
    fun ownedToOwned_crossBank_isSelfTransfer() {
        val result = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.TRANSFER_OUT,
                source = ownedAccount,
                destination = ownedAccount,
                bankNetworkType = BankNetworkType.INTER_BANK,
            ),
        )

        val classified = result as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.SELF_TRANSFER, classified.transactionType)
    }

    @Test
    fun externalToOwned_intraBank_isNotSelfTransfer() {
        val result = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.TRANSFER_IN,
                source = externalAccount,
                destination = ownedAccount,
                bankNetworkType = BankNetworkType.INTRA_BANK,
            ),
        )

        val classified = result as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_IN, classified.transactionType)
    }

    @Test
    fun ownedToExternal_isExternalTransferOut() {
        val result = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.TRANSFER_OUT,
                source = ownedAccount,
                destination = externalAccount,
                bankNetworkType = BankNetworkType.INTRA_BANK,
            ),
        )

        val classified = result as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_OUT, classified.transactionType)
    }

    @Test
    fun billPayment_classifiesToBillPaymentType() {
        val result = TransactionClassifier.classify(
            ClassificationEvidence(messageFamily = MessageFamily.BILL_PAYMENT),
        )

        assertTrue(result is ClassificationResult.Classified)
        val classified = result as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.BILL_PAYMENT, classified.transactionType)
    }

    @Test
    fun debitOrCurrentPurchase_isExpense() {
        val debitResult = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.PURCHASE,
                instrument = ownedDebitCard,
                purchaseChannel = PurchaseChannel.POS,
            ),
        )
        val currentResult = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.PURCHASE,
                instrument = ownedAccount,
                purchaseChannel = PurchaseChannel.ONLINE,
            ),
        )

        val debit = debitResult as ClassificationResult.Classified
        val current = currentResult as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.EXPENSE, debit.transactionType)
        assertEquals(FinancialTransactionType.EXPENSE, current.transactionType)
    }

    @Test
    fun creditCardPurchase_isExpense() {
        val result = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.PURCHASE,
                instrument = ownedCreditCard,
                purchaseChannel = PurchaseChannel.ONLINE,
            ),
        )

        val classified = result as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.EXPENSE, classified.transactionType)
    }

    @Test
    fun creditCardPayment_classifiesToCreditCardPaymentType() {
        val fromFamily = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.CARD_PAYMENT,
                source = ownedAccount,
                destination = ownedCreditCard,
            ),
        )
        val fromTransferShape = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.TRANSFER_OUT,
                source = ownedAccount,
                destination = ownedCreditCard,
                bankNetworkType = BankNetworkType.INTRA_BANK,
            ),
        )

        val a = fromFamily as ClassificationResult.Classified
        val b = fromTransferShape as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.CREDIT_CARD_PAYMENT, a.transactionType)
        assertEquals(FinancialTransactionType.CREDIT_CARD_PAYMENT, b.transactionType)
    }

    @Test
    fun refund_classifiesToRefundType() {
        val result = TransactionClassifier.classify(
            ClassificationEvidence(messageFamily = MessageFamily.REFUND),
        )

        val classified = result as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.REFUND, classified.transactionType)
    }

    @Test
    fun cashWithdrawal_classifiesToCashWithdrawalType() {
        val result = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.WITHDRAWAL,
                instrument = ownedAccount,
            ),
        )

        val classified = result as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.CASH_WITHDRAWAL, classified.transactionType)
    }

    @Test
    fun fee_classifiesToFeeType() {
        val result = TransactionClassifier.classify(
            ClassificationEvidence(messageFamily = MessageFamily.FEE),
        )

        val classified = result as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.FEE, classified.transactionType)
    }

    @Test
    fun unknownOwnership_doesNotGuessSelfOrExternalTransfer() {
        val ownedToUnknown = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.TRANSFER_OUT,
                source = ownedAccount,
                destination = unknownAccount,
                bankNetworkType = BankNetworkType.INTRA_BANK,
            ),
        )
        val unknownToOwned = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.TRANSFER_IN,
                source = unknownAccount,
                destination = ownedAccount,
                bankNetworkType = BankNetworkType.INTER_BANK,
            ),
        )
        val unknownToUnknown = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.TRANSFER_OUT,
                source = unknownAccount,
                destination = unknownAccount,
            ),
        )

        listOf(ownedToUnknown, unknownToOwned, unknownToUnknown).forEach { result ->
            assertTrue(result is ClassificationResult.NeedsReview)
            val review = result as ClassificationResult.NeedsReview
            assertEquals(listOf("transfer_ownership_unknown_no_guess"), review.reasons)
            assertTrue(review.tentativeType != FinancialTransactionType.SELF_TRANSFER)
            assertTrue(review.tentativeType != FinancialTransactionType.EXTERNAL_TRANSFER_IN)
            assertTrue(review.tentativeType != FinancialTransactionType.EXTERNAL_TRANSFER_OUT)
        }
    }

    @Test
    fun cardPaymentEvidence_ownedAccountToOwnedCard_withoutInventedCardType() {
        val result = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.CARD_PAYMENT,
                source = ResolvedContainerFacts(
                    kind = ContainerKind.ACCOUNT,
                    ownership = OwnershipStatus.OWNED,
                ),
                destination = ResolvedContainerFacts(
                    kind = ContainerKind.CARD,
                    ownership = OwnershipStatus.OWNED,
                    knownCardType = null,
                ),
            ),
        )

        val classified = result as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.CREDIT_CARD_PAYMENT, classified.transactionType)
    }

    /** Paying another person's card, or into an account, is not a payment of the user's own card. */
    @Test
    fun cardPaymentEvidence_needsTheUsersOwnCardAsDestination() {
        val externalCard = ResolvedContainerFacts(kind = ContainerKind.CARD, ownership = OwnershipStatus.EXTERNAL)
        for (destination in listOf(externalCard, ownedAccount)) {
            val result = TransactionClassifier.classify(
                ClassificationEvidence(messageFamily = MessageFamily.CARD_PAYMENT, source = ownedAccount, destination = destination),
            )
            assertTrue(result is ClassificationResult.NeedsReview, "$destination: $result")
            assertEquals(listOf("card_payment_family_without_owned_account_to_credit_card_shape"), result.reasons)
        }
    }

    @Test
    fun transferFamily_requiresKnownCreditTypeForCardPaymentShape() {
        val withoutType = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.TRANSFER_OUT,
                source = ResolvedContainerFacts(
                    kind = ContainerKind.ACCOUNT,
                    ownership = OwnershipStatus.OWNED,
                ),
                destination = ResolvedContainerFacts(
                    kind = ContainerKind.CARD,
                    ownership = OwnershipStatus.OWNED,
                    knownCardType = null,
                ),
            ),
        ) as ClassificationResult.Classified
        // Without a genuine CardType.CREDIT, do not invent credit-card payment.
        assertEquals(FinancialTransactionType.SELF_TRANSFER, withoutType.transactionType)

        val withCredit = TransactionClassifier.classify(
            ClassificationEvidence(
                messageFamily = MessageFamily.TRANSFER_OUT,
                source = ResolvedContainerFacts(
                    kind = ContainerKind.ACCOUNT,
                    ownership = OwnershipStatus.OWNED,
                ),
                destination = ResolvedContainerFacts(
                    kind = ContainerKind.CARD,
                    ownership = OwnershipStatus.OWNED,
                    knownCardType = CardType.CREDIT,
                ),
            ),
        ) as ClassificationResult.Classified
        assertEquals(FinancialTransactionType.CREDIT_CARD_PAYMENT, withCredit.transactionType)
    }

    @Test
    fun networkIndependence_sameOwnership_sameClassification() {
        val networks = listOf(
            BankNetworkType.INTRA_BANK,
            BankNetworkType.INTER_BANK,
            BankNetworkType.UNKNOWN,
            null,
        )

        networks.forEach { network ->
            val ownedOwned = TransactionClassifier.classify(
                ClassificationEvidence(
                    messageFamily = MessageFamily.TRANSFER_OUT,
                    source = ownedAccount,
                    destination = ownedAccount,
                    bankNetworkType = network,
                ),
            ) as ClassificationResult.Classified
            assertEquals(FinancialTransactionType.SELF_TRANSFER, ownedOwned.transactionType)

            val externalOwned = TransactionClassifier.classify(
                ClassificationEvidence(
                    messageFamily = MessageFamily.TRANSFER_IN,
                    source = externalAccount,
                    destination = ownedAccount,
                    bankNetworkType = network,
                ),
            ) as ClassificationResult.Classified
            assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_IN, externalOwned.transactionType)
        }
    }
}
