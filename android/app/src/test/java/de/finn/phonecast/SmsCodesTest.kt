package de.finn.phonecast

import org.junit.Assert.assertEquals
import org.junit.Test

class SmsCodesTest {
    @Test fun loginTexts() {
        val examples = listOf(
            "Your verification code is 0312." to "0312",
            "Your login code: 59312. Do not share." to "59312",
            "Your access code is 89654321" to "89654321",
            "Your security code is 123 456." to "123456",
            "Your one-time password is 841-265" to "841265",
            "OTP: 790561. Valid for 5 minutes." to "790561",
            "Use 784561 as your verification code" to "784561",
            "758422 is your Orbit verification code." to "758422",
            "G-812945 is your Google verification code." to "812945",
            "G-420835" to "420835",
            "Sign-in code: A72B90" to "A72B90",
            "Your authentication code is 03bHt8." to "03bHt8",
            "[Maple] Your code is 963571." to "963571",
            "2FA code: H3L7" to "H3L7",
            "Your OTP is 7812309" to "7812309",
            "Dein Anmeldecode lautet 718932." to "718932",
            "Ihr Sicherheitscode ist 9301." to "9301",
            "Dein Bestätigungscode: 480 730" to "480730",
            "Dein Verifizierungscode ist 897-265" to "897265",
            "Ihr Einmalpasswort lautet: Z2M8B9" to "Z2M8B9",
            "471352 ist dein Login-Code." to "471352",
            "Dein Zugangscode ist 491582. Noch 10 Minuten gültig." to "491582",
            "Dein Nordlicht-Code ist 814561" to "814561",
            "SMS-Code: 003481" to "003481",
            "Ihr Einmalcode: 631582" to "631582",
            "Dein Code lautet 593218" to "593218",
            "G-319457 ist Ihr Google-Bestätigungscode." to "319457",
            "Your passcode is 096514." to "096514",
            "938271 is your code." to "938271",
            "Ihr Prüfcode ist 523417." to "523417"
        )
        assertEquals(emptyList<Int>(), examples.indices.filter { SmsCodes.extract(examples[it].first)?.first != examples[it].second })
        assertEquals("Maple", SmsCodes.extract("[Maple] Your code is 963571.")?.second)
        assertEquals("Orbit", SmsCodes.extract("Your Orbit login code is 573842")?.second)
        assertEquals("Sender", SmsCodes.extract("OTP: 747698", "Sender")?.second)
    }

    @Test fun unrelatedAndSensitiveTexts() {
        val examples = listOf(
            "Treffen wir uns um 18:30?", "Ich bin seit 2022 hier.", "See you at 1430 tomorrow!",
            "Total: 1234.99 USD", "Dein Code: 1599,00 €", "Login code: 1234.56",
            "Your code is 2026", "Dein Code: 1998", "Verification code: 2026-12-31",
            "Dein Code ist 24.12.2026", "Code: 18:45", "Your code: +49 123 456 789",
            "Code: 00491711234567", "Call 555-123-4567", "Code: 123-456-789",
            "Bestellnummer 893461", "Your order code is 821634", "Tracking code: AB123456",
            "Dein Paket-Code ist 754301", "Your delivery code is 885413",
            "IBAN: DE00 1234 5678 9012 3456 78", "Code: DE001234 5678 0000 0000 00",
            "Deine TAN für die Überweisung ist 723456", "Zahlung bestätigen. Dein Code: 805612",
            "Your OTP for a transfer is 145987", "Your OTP is 145987 for payment to Kiwi.",
            "Security code: 873123 to approve your purchase", "TAN: 671283. Auftrag bestätigen.",
            "Your discount code is SAVE20", "Postleitzahl: 54321", "123456", "Code: 123",
            "Your OTP is 123456789", "Dein Code ist MORGEN", "OTP: 123456 or OTP: 734521",
            "We wrote 7654 lines of code", "TAN: 184672. Dein Code ist 184672.",
            "My door code is 7481", "The code is 1234 lines long", "Your postal code is 73321",
            "Use code SAVE30 at checkout", "Your verification code is 123 456 789"
        )
        assertEquals(emptyList<Int>(), examples.indices.filter { SmsCodes.extract(examples[it]) != null })
    }

    @Test fun commonWordingAroundRealCodes() {
        for (t in listOf(
            "Your verification code is 482913. Use it to verify your phone number.",
            "Dein Code lautet 482913. Wir werden dich niemals per Telefon danach fragen.",
            "Your security code is 482913. We will never call you to ask for it.",
            "In order to sign in, enter this. Your login code: 482913",
        )) org.junit.Assert.assertEquals(t, "482913", SmsCodes.extract(t)?.first)
        for (t in listOf("Ruf mich an, Telefon 02924 482913", "Call 482913 for a taxi", "My phone is 482913", "Your order 482913 has shipped"))
            org.junit.Assert.assertNull(t, SmsCodes.extract(t))
    }
}
