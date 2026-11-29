package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** До разблокировки (до первого PIN) дело не стартует и базу не трогает; после — ровно один раз. */
class RazblokirovkaTest {

    @Test
    fun doRazblokirovkiDeloNeZapuskaetsya() {
        var razblok = false
        var zapuskov = 0
        val z = RazovyyZapusk({ razblok }) { zapuskov++ }
        assertFalse(z.poprobovat())
        assertFalse(z.poprobovat())
        assertEquals(0, zapuskov)
    }

    @Test
    fun poslePinDeloIdetOdinRaz() {
        var razblok = false
        var zapuskov = 0
        val z = RazovyyZapusk({ razblok }) { zapuskov++ }
        assertFalse(z.poprobovat())
        razblok = true
        assertTrue(z.poprobovat())
        assertTrue(z.poprobovat())
        assertEquals(1, zapuskov)
    }

    @Test
    fun uzheRazblokirovanoNaStarte() {
        var zapuskov = 0
        val z = RazovyyZapusk({ true }) { zapuskov++ }
        assertTrue(z.poprobovat())
        assertEquals(1, zapuskov)
    }
}
