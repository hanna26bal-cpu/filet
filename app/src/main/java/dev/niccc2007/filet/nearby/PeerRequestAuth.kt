package dev.niccc2007.filet.nearby

import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Request-bound proof for paired peers. The shared pairing token is never sent over the LAN. */
internal object PeerRequestAuth {
    fun proof(token: String, method: String, target: String, timestamp: Long, nonce: String): String {
        val payload = method.uppercase(Locale.ROOT) + "\n" + target + "\n" + timestamp + "\n" + nonce
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { java.lang.String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
    }
}
