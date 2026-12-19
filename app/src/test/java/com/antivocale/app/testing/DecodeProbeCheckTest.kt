package com.antivocale.app.testing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DecodeProbeCheckTest {
    @Test
    fun onlyExplicitEosBeyondTheMeasuredLengthCountsAsARefusal() {
        assertTrue(DecodeProbeCheck.expectedEos(11, 10, 10))
        assertFalse(DecodeProbeCheck.expectedEos(11, 10, null))
        assertFalse(DecodeProbeCheck.expectedEos(11, 10, 9))
        assertFalse(DecodeProbeCheck.expectedEos(10, 10, 10))
        assertFalse(DecodeProbeCheck.expectedEos(9, 10, 10))
    }

    @Test
    fun exactEosIsAnEmptySuffix() {
        assertTrue(DecodeProbeCheck.matches(10, 10, 0, "empty", "empty"))
        assertFalse(DecodeProbeCheck.matches(11, 10, 0, "empty", "empty"))
    }

    @Test
    fun completeSuffixRequiresBothLengthAndDigest() {
        assertTrue(DecodeProbeCheck.matches(3, 10, 7, "a", "a"))
        assertFalse(DecodeProbeCheck.matches(3, 10, 6, "a", "a"))
        assertFalse(DecodeProbeCheck.matches(3, 10, 8, "a", "a"))
        assertFalse(DecodeProbeCheck.matches(3, 10, 7, "b", "a"))
        assertFalse(DecodeProbeCheck.matches(3, 10, 0, "empty", "empty"))
    }
}
