package dev.phoneagent.core.replay

/**
 * What the `phoneagent.session-replay` convention found with git about the build a live import
 * ran (WP11 design §7.2), given to the test JVM as [SnapshotMode.LIVE_COMMIT_PROPERTY] and
 * [SnapshotMode.LIVE_CORE_CHANGES_PROPERTY]. The test JVM runs no git; it only judges ([refusal]).
 *
 * @property commit the commit the convention read from `live.json`.
 * @property coreChanges how many files under `core/src/main` differ between [commit] and the
 *   checkout: changed since, committed or not, or new and not ignored by git; `null` when [commit]
 *   is not a commit of this clone (git resolves it to nothing, or to another object's commit).
 */
data class LiveBuild(
    val commit: String,
    val coreChanges: Int?,
) {
    init {
        require(coreChanges == null || coreChanges >= 0) { "coreChanges must be >= 0, got $coreChanges" }
    }

    companion object {
        /**
         * Why a session whose `live.json` names [commit] is not imported with [build], what the
         * convention found, or `null` when `core/src/main` is the same in [commit] as in the
         * checkout: the phone's log holds no request, and requests derived by another build may
         * not be the ones the phone sent. `null` [build]: nothing was checked (a run outside
         * Gradle). A [build] of another commit is refused too: the convention reads `live.json`
         * by its line, the import decodes it.
         */
        fun refusal(
            commit: String,
            build: LiveBuild?,
        ): String? =
            when {
                build == null -> {
                    "the phone's build is not checked: the phoneagent.session-replay convention compares " +
                        "live.json's commit with this checkout; import through Gradle"
                }

                build.commit != commit -> {
                    "the convention checked another commit than live.json's"
                }

                build.coreChanges == null -> {
                    "live.json's commit is not a commit of this clone: fetch it, so the phone's build can be " +
                        "compared with this checkout"
                }

                build.coreChanges > 0 -> {
                    "the phone's build and this checkout differ in core/src/main " +
                        "(changed files: ${build.coreChanges}): the requests derived from the log may not be " +
                        "the ones the phone sent"
                }

                else -> {
                    null
                }
            }
    }
}
