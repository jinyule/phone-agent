package dev.phoneagent.eval.mcp

/**
 * A credential the harness holds in memory only: the gateway key, the MCP token.
 * [toString] is `***`, so it prints as nothing in a log, an exception or a string template; only
 * [reveal] gives the text, for the one header or stdin that needs it.
 */
@JvmInline
internal value class Secret(
    private val value: String,
) {
    init {
        require(value.isNotBlank()) { "a secret is not blank" }
    }

    /** The text, for the request or stdin that carries it; never for a log or a file. */
    fun reveal(): String = value

    override fun toString(): String = "***"
}
