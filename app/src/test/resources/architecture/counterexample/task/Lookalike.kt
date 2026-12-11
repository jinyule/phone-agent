package dev.phoneagent.app.task

import dev.phoneagent.core.protocolx.Other

// Allowed: a package whose name only starts with "protocol" is another package.
internal fun lookalike(other: Other) = other
