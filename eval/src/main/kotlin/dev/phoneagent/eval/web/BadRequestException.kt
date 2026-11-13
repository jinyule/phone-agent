package dev.phoneagent.eval.web

/** Why a request was turned away; the server answers [status] with [message]. */
internal class BadRequestException(
    val status: Int,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
