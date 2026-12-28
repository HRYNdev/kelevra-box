package io.nekohasekai.sfa.bg

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/** «Дома» — только по подменным адресам домашнего шлюза, а не чужого телефона с раздачей. */
class DomaPoAdresuTest {
    private fun doma(ip: String) = AutoMode.adresDomashnegoShlyuza(InetAddress.getByName(ip).address)

    @Test
    fun `adresa domashnego shlyuza - doma`() {
        assertTrue(doma("198.18.0.1"))
        assertTrue(doma("198.18.3.9"))
        assertTrue(doma("198.18.255.255"))
    }

    @Test
    fun `razdacha s telefona s Kelevroy - ne doma`() {
        assertFalse(doma("198.19.128.1"))
        assertFalse(doma("198.19.255.254"))
    }

    @Test
    fun `nastoyaschie adresa - ne doma`() {
        assertFalse(doma("142.250.74.78"))
        assertFalse(doma("198.17.255.255"))
        assertFalse(doma("::1"))
    }
}
