package dev.phoneagent.app.ui

import dev.phoneagent.core.protocol.http.TokenDigest

// Rejected: the HTTP layer is part of core.protocol.
internal fun importsHttp() = TokenDigest
