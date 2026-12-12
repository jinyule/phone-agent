package dev.phoneagent.core.replay

/**
 * What the `phoneagent.session-replay` convention found with git about the build a live import ran,
 * given to the test JVM as [SnapshotMode.LIVE_COMMIT_PROPERTY],
 * [SnapshotMode.LIVE_CORE_CHANGES_PROPERTY] and [SnapshotMode.LIVE_OWNERS_CHANGES_PROPERTY]. The
 * test JVM runs no git; it only judges ([refusal]).
 *
 * @property commit the commit the convention read from `live.json`.
 * @property coreChanges how many files under `core/src/main` differ between [commit] and the
 *   checkout: changed since, committed or not, or new and not ignored by git; `null` when [commit]
 *   is not a commit of this clone (git resolves it to nothing, or to another object's commit).
 * @property ownersChanges how many of the files the app's own packages and labels come from differ
 *   the same way: the app's build file, the `values*` resources of its source sets, the code that
 *   picks its names and their languages (`productConfig` in `:app`), and the constants core's tests
 *   take for them ([dev.phoneagent.core.testing.PRODUCT_OWN_LABELS]); `null` when [coreChanges] is,
 *   or when one of those files is not in the checkout, so nothing tells the names the phone judged
 *   with.
 */
data class LiveBuild(
    val commit: String,
    val coreChanges: Int?,
    val ownersChanges: Int?,
) {
    init {
        require(coreChanges == null || coreChanges >= 0) { "coreChanges must be >= 0, got $coreChanges" }
        require(ownersChanges == null || ownersChanges >= 0) { "ownersChanges must be >= 0, got $ownersChanges" }
        require(coreChanges != null || ownersChanges == null) { "ownersChanges is unknown when coreChanges is" }
    }

    companion object {
        /**
         * Why a session whose `live.json` names [commit] is not imported with [build], what the
         * convention found, or `null` when `core/src/main` and the files the app's owners come
         * from are the same in [commit] as in the checkout: the phone's log holds no request, and
         * requests derived by another build may not be the ones the phone sent; nor does it say
         * the app's own packages and labels, which the import judges the screens nobody judged
         * with, taking this checkout's ([LiveAssembly]). `null` [build]: nothing was checked (a
         * run outside Gradle). A [build] of another commit is refused too: the convention reads
         * `live.json` by its line, the import decodes it.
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

                build.ownersChanges == null -> {
                    "the files the app's own packages and labels come from are not all in this checkout: the " +
                        "names the phone judged with cannot be compared with it"
                }

                build.ownersChanges > 0 -> {
                    "the app's own packages or labels may have changed since live.json's commit (changed files " +
                        "they come from: ${build.ownersChanges}): the screens nobody judged would be judged with " +
                        "this checkout's, not the phone's"
                }

                else -> {
                    null
                }
            }
    }
}
