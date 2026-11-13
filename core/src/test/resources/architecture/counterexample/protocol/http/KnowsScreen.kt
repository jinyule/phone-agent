package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.screen.ScreenFormatter

// Rejected: the HTTP layer belongs to the protocol capability, which uses no other capability.
class KnowsScreen(
    val formatter: ScreenFormatter,
)
