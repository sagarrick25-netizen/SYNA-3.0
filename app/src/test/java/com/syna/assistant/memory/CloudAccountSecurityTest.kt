package com.syna.assistant.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CloudAccountSecurityTest {
    @Test fun pcloudHostDefaultsToOfficialApiAndAcceptsOnlyPcloudHttpsHosts() {
        assertEquals("https://api.pcloud.com", CloudAccountManager.normalizePcloudHost(null))
        assertEquals("https://api.pcloud.com", CloudAccountManager.normalizePcloudHost("  "))
        assertEquals("https://api.pcloud.com", CloudAccountManager.normalizePcloudHost("api.pcloud.com"))
        assertEquals("https://eapi.pcloud.com", CloudAccountManager.normalizePcloudHost("https://eapi.pcloud.com"))
        assertEquals("https://api.pcloud.com", CloudAccountManager.normalizePcloudHost("https://api.pcloud.com/"))
        assertEquals("https://pcloud.com", CloudAccountManager.normalizePcloudHost("pcloud.com"))
    }

    @Test fun pcloudHostRejectsArbitraryHostsSchemesPortsAndPaths() {
        assertNull(CloudAccountManager.normalizePcloudHost("http://api.pcloud.com"))
        assertNull(CloudAccountManager.normalizePcloudHost("https://evil.example"))
        assertNull(CloudAccountManager.normalizePcloudHost("https://pcloud.com.evil.example"))
        assertNull(CloudAccountManager.normalizePcloudHost("https://api.pcloud.com.evil.example"))
        assertNull(CloudAccountManager.normalizePcloudHost("api.pcloud.com@evil.example"))
        assertNull(CloudAccountManager.normalizePcloudHost("user@api.pcloud.com"))
        assertNull(CloudAccountManager.normalizePcloudHost("api.pcloud.com:8443"))
        assertNull(CloudAccountManager.normalizePcloudHost("api.pcloud.com/path"))
        assertNull(CloudAccountManager.normalizePcloudHost("api.pcloud.com?next=evil"))
        assertNull(CloudAccountManager.normalizePcloudHost("https://api.pcloud.com#fragment"))
    }
}
