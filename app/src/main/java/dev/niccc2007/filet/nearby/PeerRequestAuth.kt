package dev.niccc2007.filet.nearby

import java.nio.charset.StandardCharsets
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Request-bound proof for paired peers. The shared pairing token is never sent over the LAN. */
internal object PeerRequestAuth {
    fun proof(token: String, method: String, target: String, timestamp: Long, nonce: String): String {
        val payload = method.uppercase() + "\n" + target + "\n" + timestamp + "\n" + nonce
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
