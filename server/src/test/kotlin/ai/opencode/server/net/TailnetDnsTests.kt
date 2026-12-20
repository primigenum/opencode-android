package ai.opencode.server.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Caching, fallback and timeout of [TailnetDns], with the clock and both resolvers faked. */
class TailnetDnsTests {
    private var now = 0L
    private val tailnetCalls = AtomicInteger(0)
    private val systemCalls = AtomicInteger(0)

    private val tailnetAddress: InetAddress = InetAddress.getByAddress(byteArrayOf(100, 100, 1, 2))
    private val lanAddress: InetAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 5))

    private fun dns(
        tailnet: (String) -> List<InetAddress> = { throw UnknownHostException(it) },
        system: (String) -> List<InetAddress> = { throw UnknownHostException(it) },
    ): TailnetDns = TailnetDns(
        tailnet = TailnetDns.Resolver { hostname ->
            tailnetCalls.incrementAndGet()
            tailnet(hostname)
        },
        system = TailnetDns.Resolver { hostname ->
            systemCalls.incrementAndGet()
            system(hostname)
        },
        clockMillis = { now },
    )

    private fun failed(block: () -> Unit): UnknownHostException? = try {
        block()
        null
    } catch (error: UnknownHostException) {
        error
    }

    @Test fun aPositiveAnswerIsCached() {
        val dns = dns(tailnet = { listOf(tailnetAddress) })
        assertEquals(listOf(tailnetAddress), dns.lookup("fedora.tail53af1a.ts.net"))
        assertEquals(listOf(tailnetAddress), dns.lookup("fedora.tail53af1a.ts.net"))
        assertEquals(1, tailnetCalls.get())
    }

    @Test fun theCacheExpiresAfterTheTtl() {
        val dns = dns(tailnet = { listOf(tailnetAddress) })
        dns.lookup("fedora.tail53af1a.ts.net")
        now = 29_999
        dns.lookup("fedora.tail53af1a.ts.net")
        assertEquals(1, tailnetCalls.get())
        now = 30_000
        dns.lookup("fedora.tail53af1a.ts.net")
        assertEquals(2, tailnetCalls.get())
    }

    @Test fun aFailureIsNotCached() {
        var failing = true
        val dns = dns(tailnet = { if (failing) throw UnknownHostException(it) else listOf(tailnetAddress) })
        assertNotNull(failed { dns.lookup("fedora.tail53af1a.ts.net") })
        failing = false
        assertEquals(listOf(tailnetAddress), dns.lookup("fedora.tail53af1a.ts.net"))
        assertEquals(2, tailnetCalls.get())
    }

    @Test fun theTailnetResolverWinsOverTheSystemOne() {
        val dns = dns(tailnet = { listOf(tailnetAddress) }, system = { listOf(lanAddress) })
        assertEquals(listOf(tailnetAddress), dns.lookup("fedora.tail53af1a.ts.net"))
        assertEquals(0, systemCalls.get())
    }

    @Test fun theSystemResolverIsUsedWhenTheTailnetOneFails() {
        val dns = dns(tailnet = { throw UnknownHostException(it) }, system = { listOf(lanAddress) })
        assertEquals(listOf(lanAddress), dns.lookup("example.com"))
        assertEquals(1, systemCalls.get())
    }

    @Test fun aTsNetHostFallsBackToTheLastGoodTailnetAddress() {
        var failing = false
        val dns = dns(tailnet = { if (failing) throw UnknownHostException(it) else listOf(tailnetAddress) })
        dns.lookup("fedora.tail53af1a.ts.net")
        now = 30_000
        failing = true
        assertEquals(listOf(tailnetAddress), dns.lookup("fedora.tail53af1a.ts.net"))
    }

    @Test fun theFallbackKeepsOnlyTailnetAddresses() {
        var failing = false
        val dns = dns(tailnet = { if (failing) throw UnknownHostException(it) else listOf(tailnetAddress, lanAddress) })
        dns.lookup("fedora.tail53af1a.ts.net")
        now = 30_000
        failing = true
        assertEquals(listOf(tailnetAddress), dns.lookup("fedora.tail53af1a.ts.net"))
    }

    @Test fun noFallbackForAHostOutsideTheTailnet() {
        var failing = false
        val dns = dns(tailnet = { if (failing) throw UnknownHostException(it) else listOf(tailnetAddress) })
        dns.lookup("example.com")
        now = 30_000
        failing = true
        assertNotNull(failed { dns.lookup("example.com") })
    }

    @Test fun noFallbackToAnAddressOutsideTheTailnetRange() {
        var failing = false
        val dns = dns(tailnet = { if (failing) throw UnknownHostException(it) else listOf(lanAddress) })
        dns.lookup("fedora.tail53af1a.ts.net")
        now = 30_000
        failing = true
        assertNotNull(failed { dns.lookup("fedora.tail53af1a.ts.net") })
    }

    @Test fun aBlockedBoundedLookupTimesOutWithATimeoutCause() {
        val executor = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            val resolver = TailnetDns.bounded(timeoutMillis = 100, on = executor) {
                release.await()
                listOf(tailnetAddress)
            }
            val started = System.nanoTime()
            val error = failed { resolver.lookup("slow.invalid") }
            assertNotNull(error)
            assertTrue(error!!.cause is TimeoutException)
            assertTrue("Gave up at the bound, not at the blocked lookup", System.nanoTime() - started < 2_000_000_000L)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun aBlockedSystemResolverStillFallsBackToTheLastGoodTailnetAddress() {
        val executor = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            var tailnetFailing = false
            val dns = TailnetDns(
                tailnet = TailnetDns.Resolver { hostname ->
                    tailnetCalls.incrementAndGet()
                    if (tailnetFailing) throw UnknownHostException(hostname)
                    listOf(tailnetAddress)
                },
                system = TailnetDns.bounded(timeoutMillis = 100, on = executor) { hostname ->
                    systemCalls.incrementAndGet()
                    release.await()
                    throw UnknownHostException(hostname)
                },
                clockMillis = { now },
            )
            dns.lookup("fedora.tail53af1a.ts.net")
            now = 30_000
            tailnetFailing = true
            val started = System.nanoTime()
            assertEquals(listOf(tailnetAddress), dns.lookup("fedora.tail53af1a.ts.net"))
            assertTrue("Fell back without waiting on the blocked system resolver", System.nanoTime() - started < 2_000_000_000L)
            assertEquals(1, systemCalls.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun aSlowResolutionTimesOut() {
        val executor = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            val started = System.nanoTime()
            val error = failed {
                resolveWithin(executor, timeoutMillis = 100, hostname = "slow.invalid") {
                    release.await()
                    listOf(tailnetAddress)
                }
            }
            assertNotNull(error)
            assertTrue(error!!.cause is TimeoutException)
            assertTrue("Given up at its deadline, not at the task's", System.nanoTime() - started < 2_000_000_000L)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
}
