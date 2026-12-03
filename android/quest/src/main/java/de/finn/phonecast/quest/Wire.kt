package de.finn.phonecast.quest

import android.content.Context
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The phone's two protocols, seen from a client (same as the Mac and Windows apps):
 *  - the mirror (port 27183): phone -> client [u8 type][u32 len][payload], client -> phone [u8 type][u16 len][payload]
 *  - the hub / link (TLS, port 27185): [u8 type][u32 len][payload] both ways
 * Constants are copied from the phone app (Proto.kt / Hub.kt), like Link.cs / Hub.cs on Windows.
 */
object Mirror {
    const val PORT = 27183
    const val SERVICE = "_phonecast._tcp"
    // phone -> client
    const val FORMAT = 0; const val CONFIG = 1; const val FRAME = 2; const val AUDIO = 3
    const val HELLO_OK = 4; const val HELLO_BAD = 5; const val CONTROL = 6; const val PONG = 7
    const val STATS = 14; const val STOPPED = 19; const val NONCE = 23
    // client -> phone
    const val HELLO = 9; const val TOUCH = 10; const val GLOBAL = 11; const val TEXT = 12; const val KEY = 13
    const val KEYFRAME = 15; const val PING = 16; const val SETTINGS = 17

    const val DOWN = 0; const val MOVE = 1; const val UP = 2; const val CANCEL_ALL = 3

    const val BACK = 1; const val HOME = 2; const val RECENTS = 3; const val NOTIFICATIONS = 4; const val QUICK_SETTINGS = 5
    const val POWER = 6; const val LOCK = 7; const val SCREENSHOT = 8; const val SPLIT = 9
    const val VOL_UP = 10; const val VOL_DOWN = 11; const val MUTE = 12; const val TORCH = 13

    const val KEY_BACKSPACE = 1; const val KEY_ENTER = 2
}

object HubP {
    const val PORT = 27185
    const val SERVICE = "_phonecasthub._tcp"
    const val HELLO = 1; const val HELLO_OK = 2; const val HELLO_BAD = 3; const val PING = 4; const val PONG = 5
    const val STATUS = 6; const val NONCE = 7
    const val NOTIF = 10; const val NOTIF_GONE = 11; const val NOTIF_ACTION = 12
    const val FILE_BEGIN = 20; const val FILE_DATA = 21; const val FILE_END = 22; const val FILE_CANCEL = 23
    const val CLIP = 30
    const val CAST_READY = 40; const val CAST_STOPPED = 41; const val CAST_REQUEST = 42
    // a computer's screen, passed through the phone (Quest -> phone: first payload byte 0 = Mac, 1 = PC)
    const val SCREEN_START = 50; const val SCREEN_STOP = 51
    const val SCREEN_FORMAT = 52; const val SCREEN_CONFIG = 53; const val SCREEN_FRAME = 54
    const val SCREEN_KEY = 55; const val SCREEN_DENIED = 56
    // we draw the computer's pointer ourselves (SCREEN_START flag 1): where it is and what it looks like
    const val SCREEN_CURSOR = 57; const val SCREEN_CURSOR_IMG = 58
    const val START_OWN_CURSOR = 1
    // this headset's view on a computer (to the phone: first byte 0 = Mac, 1 = PC)
    const val VIEW_START = 90; const val VIEW_STOP = 91; const val VIEW_FORMAT = 92; const val VIEW_CONFIG = 93
    const val VIEW_FRAME = 94; const val VIEW_KEY = 95
    const val INPUT = 60; const val MAC_ACTION = 61
    const val REQ = 70; const val RESP = 71; const val EVENT = 72

    const val IN_MOVE = 0; const val IN_DOWN = 1; const val IN_UP = 2; const val IN_SCROLL = 3
    const val IN_TEXT = 4; const val IN_KEY = 5
    const val MOD_CMD = 1; const val MOD_OPT = 2; const val MOD_CTRL = 4; const val MOD_SHIFT = 8
}

object Crypto {
    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        for (p in parts) m.update(p)
        return m.doFinal()
    }
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun sha256Hex(b: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(b)).uppercase()
    /** The mirror login with the key the phone handed over on the link (phone: Auth.hmacHex). */
    fun mirrorProof(key: String, nonce: ByteArray) = hex(hmac(key.toByteArray(), nonce, "phonecast-mirror".toByteArray()))
}

/** What this headset remembers (one phone). */
object Store {
    private fun p(c: Context) = c.getSharedPreferences("phonecast-quest", Context.MODE_PRIVATE)
    fun str(c: Context, k: String): String? = p(c).getString(k, null)
    fun set(c: Context, k: String, v: String?) = p(c).edit().apply { if (v == null) remove(k) else putString(k, v) }.apply()
    fun bool(c: Context, k: String, def: Boolean) = p(c).getBoolean(k, def)
    fun setBool(c: Context, k: String, v: Boolean) = p(c).edit().putBoolean(k, v).apply()
    fun int(c: Context, k: String, def: Int) = p(c).getInt(k, def)
    fun setInt(c: Context, k: String, v: Int) = p(c).edit().putInt(k, v).apply()

    /** Paired = we know the phone's certificate and its PIN. */
    fun paired(c: Context) = str(c, "phoneKey") != null && !str(c, "pin").isNullOrEmpty()
    fun forget(c: Context) { for (k in listOf("phoneKey", "pin", "mirrorKey", "host", "phoneName")) set(c, k, null) }
}
