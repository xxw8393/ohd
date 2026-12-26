package ohd.core

import ohd.platform.OhdPath
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OhosAgentTransportsTest {

    private class FakeTransport(
        override val name: String = "fake",
        override var isAlive: Boolean = true,
    ) : OhosAgentTransport {
        var closed = false
        override fun dumpLayout(bundle: String?, displayId: Int?, timeoutMs: Long): String? = null
        override fun close() {
            closed = true
            isAlive = false
        }
    }

    private fun hdc(key: String?, kind: DeviceKind = DeviceKind.OHOS): Hdc =
        Hdc(OhdPath.of("hdc"), connectKey = key, kind = kind)

    @AfterTest
    fun tearDown() {
        OhosAgentTransports.closeAll()
    }

    @Test
    fun registerGetUnregisterLifecycle() {
        val dev = hdc("dev-1")
        val t = FakeTransport("t1")

        assertNull(OhosAgentTransports.get(dev))
        OhosAgentTransports.register(dev, t)
        assertSame(t, OhosAgentTransports.get(dev))

        OhosAgentTransports.unregister(dev)
        assertTrue(t.closed)
        assertNull(OhosAgentTransports.get(dev))
    }

    @Test
    fun nonOhosDevicesAreIgnored() {
        val android = hdc("emu-5554", DeviceKind.ANDROID)
        val ios = hdc("udid-1", DeviceKind.IOS)
        val t = FakeTransport("t-non-ohos")

        OhosAgentTransports.register(android, t)
        OhosAgentTransports.register(ios, t)
        assertNull(OhosAgentTransports.get(android))
        assertNull(OhosAgentTransports.get(ios))
        assertEquals(false, t.closed)
    }

    @Test
    fun deadTransportIsAutoEvicted() {
        val dev = hdc("dev-dead")
        val t = FakeTransport("t-dead", isAlive = true)

        OhosAgentTransports.register(dev, t)
        assertSame(t, OhosAgentTransports.get(dev))

        t.isAlive = false
        assertNull(OhosAgentTransports.get(dev))
    }

    @Test
    fun replacingTransportClosesPrevious() {
        val dev = hdc("dev-replace")
        val t1 = FakeTransport("t1")
        val t2 = FakeTransport("t2")

        OhosAgentTransports.register(dev, t1)
        OhosAgentTransports.register(dev, t2)

        assertTrue(t1.closed)
        assertEquals(false, t2.closed)
        assertSame(t2, OhosAgentTransports.get(dev))
    }

    @Test
    fun closeAllClosesEveryRegisteredTransport() {
        val t1 = FakeTransport("t1")
        val t2 = FakeTransport("t2")
        OhosAgentTransports.register(hdc("dev-a"), t1)
        OhosAgentTransports.register(hdc("dev-b"), t2)

        OhosAgentTransports.closeAll()
        assertTrue(t1.closed)
        assertTrue(t2.closed)
        assertNull(OhosAgentTransports.get(hdc("dev-a")))
        assertNull(OhosAgentTransports.get(hdc("dev-b")))
    }
}
