package ai.opencode.server.testing

import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.model.OpenCodeSessionFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail

/** Runs [block] with [fixture], closing it afterwards. */
suspend fun <T> withFixture(fixture: WireFixture, block: suspend (WireFixture) -> T): T =
    try { block(fixture) } finally { fixture.close() }

/** Runs [block] with this fixture, closing it afterwards, suspended or not. */
inline fun <T> WireFixture.use(block: (WireFixture) -> T): T = try { block(this) } finally { close() }

/** The [OpenCodeClientError] [block] throws, failing the test with [message] when it returns. */
suspend fun expectClientError(
    message: String = "Expected an OpenCodeClientError",
    block: suspend () -> Unit,
): OpenCodeClientError {
    try {
        block()
    } catch (error: OpenCodeClientError) {
        return error
    }
    fail(message)
    throw AssertionError(message)
}

/** The error [block] throws, failing the test when it returns. */
suspend inline fun <reified T : Throwable> expectThrows(block: suspend () -> Unit): T {
    try {
        block()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    fail("Expected ${T::class.simpleName}")
    throw IllegalStateException()
}

/** Asserts [operation] fails with an [OpenCodeClientError] classified as [kind], [statusCode] and [waitFailure]. */
suspend fun expectFailure(
    kind: OpenCodeClientError.Kind,
    statusCode: Int? = null,
    waitFailure: OpenCodeClientError.WaitFailure? = null,
    operation: suspend () -> OpenCodeSessionFamily,
) {
    try {
        operation()
        fail("Expected the client to fail: ${kind.name}")
    } catch (error: OpenCodeClientError) {
        assertEquals(kind, error.kind)
        assertEquals(statusCode, error.statusCode)
        assertEquals(waitFailure, error.waitFailure)
        assertFalse(error.isLocationMissing)
    }
}
