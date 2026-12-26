package com.baraa.masroof.testsupport

/** SMS bodies shared by capture, processing and scan tests. */
internal object TestSmsBodies {
    const val OTP_CODE = "482913"

    val PURCHASE_BODY = """
        شراء عبر الانترنت
        بطاقة: 7384
        لدى: Keeta
        بمبلغ: 46.85 SAR
        في: 14:47 03-08-2026
    """.trimIndent()

    const val OTP_BODY =
        "رمز التحقق لعملية شراء عبر الانترنت: $OTP_CODE\nبمبلغ: 250.00 SAR\nلدى: TEST_STORE\nلا تشارك الرمز مع أحد"

    /** Incoming and outgoing transfer wording in one SMS: competing families stay UNKNOWN. */
    val COLLIDING_TRANSFER_BODY = """
        حوالة واردة
        حوالة صادرة
        مبلغ: SAR 50.00
        في: 2026-08-05 11:00
    """.trimIndent()

    const val VOUCHER_CODE = "60718293041526374"

    /** Barq's marketplace purchase as it arrives, its lines ending in spaces; every value invented. */
    const val BARQ_MARKETPLACE_PURCHASE = "عملية شراء من خلال منصة التسوق\nلـ SAMPLE GAMES . \nبمبلغ: 47.5 \n2026-10-06 11:25\n" +
        "رمز التفعيل: \n\n$VOUCHER_CODE\n\nSerial: 102938475610\nExpiration Date: 2029-01-15."
}
