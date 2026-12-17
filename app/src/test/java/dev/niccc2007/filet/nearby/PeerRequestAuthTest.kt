package dev.niccc2007.filet.nearby

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class PeerRequestAuthTest {
    @Test fun proof_is_bound_to_method_target_timestamp_and_nonce() {
        val token = "pairing-secret-for-test"
        val nonce = "0123456789abcdef0123456789abcdef"
        val proof = PeerRequestAuth.proof(token, "GET", "/api/list", 1234L, nonce)
        assertNotNull(proof)
        assertEquals(64, proof.length)
        assertNotEquals(proof, PeerRequestAuth.proof(token, "POST", "/api/list", 1234L, nonce))
        assertNotEquals(proof, PeerRequestAuth.proof(token, "GET", "/api/other", 1234L, nonce))
        assertNotEquals(proof, PeerRequestAuth.proof(token, "GET", "/api/list", 1235L, nonce))
        assertNotEquals(proof, PeerRequestAuth.proof(token, "GET", "/api/list", 1234L, "fedcba9876543210fedcba9876543210"))
    }
}
