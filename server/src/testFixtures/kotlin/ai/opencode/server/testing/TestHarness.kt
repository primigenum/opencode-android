package ai.opencode.server.testing

import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.model.OpenCodeSessionFamily
import org.junit.Assert.assertEquals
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

/** Asserts [operation] fails with [message]. */
suspend fun expectFailure(message: String, operation: suspend () -> OpenCodeSessionFamily) {
    try {
        operation()
        fail("Expected the client to fail: $message")
    } catch (error: OpenCodeClientError) {
        assertEquals(message, error.message)
    }
}
