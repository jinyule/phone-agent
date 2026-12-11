package dev.phoneagent.app.server.http

import dev.phoneagent.core.protocol.http.TokenDigest

// Allowed: so are the subpackages of app.server.
internal fun allowedBelow() = TokenDigest
