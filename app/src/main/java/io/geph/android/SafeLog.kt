package io.geph.android

/** Defense in depth for native stderr and diagnostics from older installations. */
internal object SafeLog {
    private val accountCode = Regex("(?<![0-9])[0-9]{16,}(?![0-9])")
    private val sensitiveLine = Regex("(?i)(credentials|secret|password|authorization|bearer|token|starting with|daemon rpc|going to pay invoice)")
    private val url = Regex("""https?://[^\s"<>]+""", RegexOption.IGNORE_CASE)
    private fun emit(priority: Int, tag: String, message: String, error: Throwable? = null): Int =
        android.util.Log.println(priority, tag, redact(message) + (error?.let { " [${it.javaClass.simpleName}]" } ?: ""))
    fun d(tag: String, message: String, error: Throwable? = null) = emit(android.util.Log.DEBUG, tag, message, error)
    fun i(tag: String, message: String, error: Throwable? = null) = emit(android.util.Log.INFO, tag, message, error)
    fun w(tag: String, message: String, error: Throwable? = null) = emit(android.util.Log.WARN, tag, message, error)
    fun e(tag: String, message: String, error: Throwable? = null) = emit(android.util.Log.ERROR, tag, message, error)
    fun redact(value: String): String {
        if (sensitiveLine.containsMatchIn(value)) return "[sensitive diagnostic omitted]"
        return accountCode.replace(url.replace(value, "[URL omitted]"), "[account code omitted]")
    }
}
