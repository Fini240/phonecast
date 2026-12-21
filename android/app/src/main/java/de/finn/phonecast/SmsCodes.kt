package de.finn.phonecast

/** Keep extraction independent of the provider and Android runtime. */
object SmsCodes {
    // Reject transaction context even when it follows the code.
    private val excluded = Regex(
        """(?i)(?:zahlung|überweis|ueberweis|transaktion|auftrag|abbuch|lastschrift|umsatz|bezahlen|kauf|betrag|empfänger|freigabe|""" +
        """bestell|sendung|paket|liefer|rechnung|gutschein|rabatt|postal|door|checkout|postleitzahl|tracking|shipment|delivery|""" +
        """parcel|(?<!in )\border\b|invoice|coupon|discount|promo|payment|paying|transfer|transaction|purchase|withdraw|debit|credit card|""" +
        """payee|amount|iban|\b(?:tan|mtan|pay|eur|usd|gbp|chf|euro|plz|zip)\b|""" +
        """[€£$]|\b[a-z]{2}\d{2}(?:\s?[a-z0-9]){11,30}\b)"""
    )
    private const val keyword = """(?:verification|security|log[ -]?in|sign[ -]?in|access|authentication|confirmation|one[ -]?time|pass|2fa|mfa|""" +
        """verifizierungs|bestätigungs|bestaetigungs|sicherheits|anmelde|zugangs|einmal|authentifizierungs|prüf|identitäts|sms)""" +
        """[ -]?(?:code|pin|password|passwort)|otp(?:[ -]?code)?|einmalkennwort"""
    private const val token = """(?<![\p{L}\d+/-])(?:G-\d{6}|\d{3}[ -]\d{3}|[A-Za-z0-9]{4,8})(?![\p{L}\d/-]|[.,:]\d|\s+\d)"""
    private val after = Regex("""(?i)\b(?:$keyword|(?:your|dein|ihr) (?:[\w.-]+[ -])?code|^code(?=\s*[:=]))\b\s*(?:(?:is|ist|lautet)\b\s*)?[:=#-]?\s*($token)""")
    private val before = Regex("""(?i)($token)\s+(?:(?:is|ist|as|als)\s+)?(?:(?:your|dein|ihr)\s+(?:[\w.-]+[ -])?(?:$keyword|code)|$keyword)\b""")
    private val brand = Regex("""^\[([\p{L}][\p{L}\d ._-]{1,29})]""")
    private val prefix = Regex("""(?i)^(?:your|dein|ihr) ([\w.-]{2,30})[ -](?:$keyword)\b""")
    private val google = Regex("""^G-\d{6}[.!]?$""")

    fun extract(body: String, sender: String = ""): Pair<String, String>? {
        if (body.length > 2048) return null
        val text = body.trim().replace('\u00a0', ' ')
        if (excluded.containsMatchIn(text)) return null
        val candidates = (after.findAll(text) + before.findAll(text)).map { it.groupValues[1] }
        val raw = if (google.matches(text)) text.take(8) else candidates
            .filter { s -> s.any { it in '0'..'9' } }.distinct().singleOrNull() ?: return null
        val code = raw.removePrefix("G-").removePrefix("g-").replace(" ", "").replace("-", "")
        if (code.length == 4 && (code.toIntOrNull() ?: 0) in 1900..2099) return null
        if (code.any { it !in '0'..'9' && it !in 'A'..'Z' && it !in 'a'..'z' }) return null
        val label = brand.find(text)?.groupValues?.get(1) ?: prefix.find(text)?.groupValues?.get(1)
            ?: (if (raw.startsWith("G-")) "Google" else null)
            ?: sender.take(40).ifBlank { "SMS" }
        return code to label
    }
}

/** One worker per service lifetime. All cursor and registration state belongs to it. */
class SmsCodeObserver(private val hub: HubService) {
    private val thread = android.os.HandlerThread("sms-codes")
    private lateinit var worker: android.os.Handler
    private val inbox = android.provider.Telephony.Sms.Inbox.CONTENT_URI
    private var registered = false
    private var newest: Long? = null
    @Volatile private var stopped = false
    private val scan = Runnable { checkInbox() }
    private val observer by lazy {
        object : android.database.ContentObserver(worker) {
            override fun onChange(selfChange: Boolean) {
                worker.removeCallbacks(scan)
                worker.postDelayed(scan, 300)
            }
        }
    }

    fun start() {
        thread.start()
        worker = android.os.Handler(thread.looper)
        worker.post(scan)
    }

    fun stop() {
        stopped = true
        if (!::worker.isInitialized) return
        worker.post {
            unregister()
            thread.quit()
        }
    }

    private fun unregister() {
        if (registered) {
            try {
                hub.contentResolver.unregisterContentObserver(observer)
                registered = false
            } catch (_: Exception) { /* Provider unavailable. */ }
        }
    }

    private fun checkInbox() {
        if (stopped) return
        try {
            if (hub.checkSelfPermission(android.Manifest.permission.READ_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                unregister()
                newest = null
                worker.postDelayed(scan, 60_000)   // granted later: picked up within a minute
                return
            }
            val resolver = hub.contentResolver
            if (!registered) {
                resolver.registerContentObserver(android.provider.Telephony.Sms.CONTENT_URI, true, observer)
                registered = true
            }
            val last = newest
            if (last == null || !hub.connected || !Prefs.smsCodes(hub)) {
                resolver.query(inbox, arrayOf("_id"), null, null, "_id DESC")!!.use {
                    newest = maxOf(last ?: 0L, if (it.moveToFirst()) it.getLong(0) else 0L)
                }
                return
            }
            resolver.query(inbox, arrayOf("_id", "date", "body", "address"),
                "_id > ?", arrayOf(last.toString()), "_id ASC")!!.use { rows ->
                while (!stopped && rows.moveToNext()) {
                    val id = rows.getLong(0)
                    newest = id
                    // Provider visibility can lag receipt by hours. Never use observation time as receipt time.
                    if (System.currentTimeMillis() - rows.getLong(1) !in -10_000L..120_000L) continue
                    val (code, from) = SmsCodes.extract(rows.getString(2) ?: continue, rows.getString(3).orEmpty()) ?: continue
                    if (!stopped && hub.connected && Prefs.smsCodes(hub)) {
                        hub.sendJson(HubProto.EVENT, org.json.JSONObject().put("e", "code")
                            .put("code", code).put("from", from).put("id", id))
                    }
                }
            }
        } catch (_: Exception) {
            // Access can change between the permission check and any cursor read. Never log SMS data.
            worker.postDelayed(scan, 5000)
        }
    }
}
