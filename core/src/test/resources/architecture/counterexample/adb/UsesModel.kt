package dev.phoneagent.core.adb

import dev.phoneagent.core.model.Credential

// Rejected: what an isolated capability may use is listed per capability; `model` is not the adb client's.
class UsesModel(
    val credential: Credential,
)
