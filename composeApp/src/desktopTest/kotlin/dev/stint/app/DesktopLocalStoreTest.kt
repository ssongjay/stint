package dev.stint.app

import dev.stint.shared.ConnectionSettings
import dev.stint.shared.AppBackground
import dev.stint.shared.TimerClockStyle
import java.nio.file.Files
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DesktopLocalStoreTest {
    @Test
    fun `background persists independently and unknown values fall back to cream`() {
        val node = Preferences.userRoot().node("dev/stint/test/${UUID.randomUUID()}")
        val directory = Files.createTempDirectory("stint-store-test-")
        val secrets = FailingSecretStore("token")
        try {
            val store = DesktopLocalStore(node, secrets, directory)
            assertEquals(AppBackground.CREAM, store.loadBackground())

            store.saveBackground(AppBackground.WHITE)

            assertEquals(AppBackground.WHITE, DesktopLocalStore(node, secrets, directory).loadBackground())
            assertEquals("WHITE", node.get("background", ""))
            node.put("background", "UNKNOWN")
            node.flush()
            assertEquals(AppBackground.CREAM, DesktopLocalStore(node, secrets, directory).loadBackground())
        } finally {
            node.removeNode()
            Files.deleteIfExists(directory)
        }
    }

    @Test
    fun `clock style persists independently from the connection secret`() {
        val node = Preferences.userRoot().node("dev/stint/test/${UUID.randomUUID()}")
        val directory = Files.createTempDirectory("stint-store-test-")
        val secrets = FailingSecretStore("token")
        try {
            val store = DesktopLocalStore(node, secrets, directory)
            assertEquals(TimerClockStyle.ORBIT, store.loadClockStyle())

            store.saveClockStyle(TimerClockStyle.HOURGLASS)

            assertEquals(TimerClockStyle.HOURGLASS, DesktopLocalStore(node, secrets, directory).loadClockStyle())
            assertEquals("HOURGLASS", node.get("clockStyle", ""))
        } finally {
            node.removeNode()
            Files.deleteIfExists(directory)
        }
    }

    @Test
    fun `keychain failure leaves the previous server pointer intact`() {
        val node = Preferences.userRoot().node("dev/stint/test/${UUID.randomUUID()}")
        val directory = Files.createTempDirectory("stint-store-test-")
        val secrets = FailingSecretStore("old-token")
        try {
            node.put("baseUrl", "https://old.example")
            node.put("deviceId", "device")
            node.put("deviceName", "Mac")
            node.flush()
            val store = DesktopLocalStore(node, secrets, directory)
            assertEquals("old-token", store.loadSettings().token)

            assertFailsWith<IllegalStateException> {
                store.saveSettings(
                    ConnectionSettings(
                        baseUrl = "https://new.example",
                        token = "new-token",
                        deviceId = "device",
                        deviceName = "Mac",
                    ),
                )
            }

            assertEquals("https://old.example", node.get("baseUrl", ""))
            assertEquals("old-token", store.loadSettings().token)
        } finally {
            node.removeNode()
            Files.deleteIfExists(directory)
        }
    }

    private class FailingSecretStore(private val oldToken: String) : DesktopSecretStore {
        override fun read(account: String): String = oldToken
        override fun write(account: String, token: String) {
            throw IllegalStateException("injected failure")
        }
    }
}
