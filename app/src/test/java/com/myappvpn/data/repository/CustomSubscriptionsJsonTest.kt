package com.myappvpn.data.repository

import com.myappvpn.data.model.SubscriptionSource
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** The DataStore JSON of custom subscriptions must stay compatible with pre-2.4.0 data and apps. */
class CustomSubscriptionsJsonTest {

    @Test
    fun legacyJson_withoutUaFields_decodes() {
        val legacy = """[{"name":"My","url":"https://a.example/sub","enabled":false},{"url":"https://b.example/s"}]"""
        val list = SubscriptionRepository.decodeCustom(legacy)
        assertEquals(2, list.size)
        assertEquals("My", list[0].name)
        assertFalse(list[0].enabled)
        assertNull(list[0].userAgent)
        assertNull(list[0].workingUserAgent)
        assertEquals("b.example", list[1].name)
    }

    @Test
    fun roundTrip_keepsUaFields() {
        val src = listOf(
            SubscriptionSource("https://a/x", "A", listOf("https://a/x"), true, false, "clash-verge/2.0", "Happ/3.0.0"),
            SubscriptionSource("https://b/x", "B", listOf("https://b/x"), true, false),
        )
        assertEquals(src, SubscriptionRepository.decodeCustom(SubscriptionRepository.encodeCustom(src)))
    }

    @Test
    fun encoded_keepsLegacyKeys_andOmitsEmptyUa() {
        val json = SubscriptionRepository.encodeCustom(
            listOf(SubscriptionSource("https://b/x", "B", listOf("https://b/x"), true, false))
        )
        val o = JSONArray(json).getJSONObject(0)
        assertEquals("B", o.getString("name"))
        assertEquals("https://b/x", o.getString("url"))
        assertEquals(true, o.getBoolean("enabled"))
        assertFalse(o.has("userAgent"))
        assertFalse(o.has("workingUa"))
    }

    @Test
    fun garbage_decodesToEmpty() {
        assertEquals(emptyList<SubscriptionSource>(), SubscriptionRepository.decodeCustom("not json"))
    }
}
