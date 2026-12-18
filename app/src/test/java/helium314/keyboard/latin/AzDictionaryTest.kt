// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import kotlin.test.Test
import helium314.keyboard.latin.makedict.DictIO
import java.io.File
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AzDictionaryTest {
    @Test fun azerbaijaniWordlistLoads() {
        val dict = DictIO.readCombinedDictionary("../dictionaries/az.combined")
        assertTrue(dict.count() > 150000)
        assertTrue(dict.any { it.mWord == "kitab" })
        assertTrue(dict.any { it.mWord == "məktəb" })
    }

    @Test fun bundledAzDictionaryDecodes() {
        val b64 = File("src/main/assets/dicts/main_az.dict.b64").readText()
        val bytes = Base64.getMimeDecoder().decode(b64)
        assertTrue(bytes.size > 1000000)
        // AOSP binary dictionary magic + header contains main:az
        assertTrue(String(bytes, 0, 200, Charsets.ISO_8859_1).contains("main:az"))
        assertEquals(0x9b.toByte(), bytes[0])
    }
}
