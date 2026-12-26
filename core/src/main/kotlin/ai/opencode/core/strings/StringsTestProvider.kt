package ai.opencode.core.strings

/** Test-fixture hook [StringsClient.testValue] uses to read the English XML without Android resources. */
interface StringsTestProvider {
    fun string(id: Int, args: Array<out Any>): String
    fun plural(id: Int, count: Int, args: Array<out Any>): String
}
