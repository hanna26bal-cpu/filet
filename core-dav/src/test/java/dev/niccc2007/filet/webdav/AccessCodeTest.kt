package dev.niccc2007.filet.webdav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class AccessCodeTest {
    @Test fun default_generated_code_has_sufficient_entropy_and_is_accepted() {
        val code = AccessCode.generate(AccessCode.DEFAULT_GENERATED_LENGTH, SecureRandom())
        assertEquals(16, code.length)
        assertTrue(AccessCode.acceptable(code))
    }
}
