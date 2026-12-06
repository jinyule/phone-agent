package dev.phoneagent.app.ui.chat

/**
 * What the chat's line about sound says ([MutedApps]): [names], the apps that may still be muted,
 * and whether this phone does not let the helper mute apps at all ([unavailable]).
 */
internal data class MuteHint(
    val names: List<String> = emptyList(),
    val unavailable: Boolean = false,
)
