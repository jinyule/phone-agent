package dev.phoneagent.core.replay

/**
 * What the `phoneagent.session-replay` convention found with git about the build a live import ran,
 * given to the test JVM as [SnapshotMode.LIVE_COMMIT_PROPERTY],
 * [SnapshotMode.LIVE_CORE_CHANGES_PROPERTY] and [SnapshotMode.LIVE_OWNERS_CHANGES_PROPERTY]. The
 * test JVM runs no git; it only judges ([refusals]).
 *
 * @property commit the commit the convention read from `live.json`.
 * @property coreChanges how many files under `core/src/main` differ between [commit] and the
 *   checkout: changed since, committed or not, or new and not ignored by git; `null` when [commit]
 *   is not a commit of this clone (git resolves it to nothing, or to another object's commit).
 * @property ownersChanges how many of the files the app's own packages and labels may come from
 *   differ the same way: the ones `LiveBuildSource.OWNERS` lists in build-logic, among them the
 *   constants core's tests take for them ([dev.phoneagent.core.testing.PRODUCT_OWN_LABELS]); `null`
 *   when [coreChanges] is, or when one of those files is not in the checkout, so nothing tells the
 *   names the phone judged with.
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
         * convention found: none when `core/src/main` and the files the app's owners come from are
         * the same in [commit] as in the checkout. The phone's log holds no request, and requests
         * derived by another build may not be the ones the phone sent; nor does it say the app's
         * own packages and labels, which the import judges the screens nobody judged with, taking
         * this checkout's ([LiveAssembly]). Both are given when both differ. `null` [build]:
         * nothing was checked (a run outside Gradle). A [build] of another commit is refused too:
         * the convention reads `live.json` by its line, the import decodes it. A difference in
         * either is mended by importing in a checkout of [commit].
         */
        fun refusals(
            commit: String,
            build: LiveBuild?,
        ): List<String> =
            when {
                build == null -> {
                    listOf(
                        "the phone's build is not checked: the phoneagent.session-replay convention compares " +
                            "live.json's commit with this checkout; import through Gradle",
                    )
                }

                build.commit != commit -> {
                    listOf("the convention checked another commit than live.json's")
                }

                build.coreChanges == null -> {
                    listOf(
                        "live.json's commit is not a commit of this clone: fetch it, so the phone's build can be " +
                            "compared with this checkout",
                    )
                }

                else -> {
                    listOfNotNull(core(build.coreChanges), owners(build.ownersChanges))
                }
            }

        private fun core(changes: Int): String? =
            if (changes > 0) {
                "the phone's build and this checkout differ in core/src/main (changed files: $changes): the " +
                    "requests derived from the log may not be the ones the phone sent: $ELSEWHERE"
            } else {
                null
            }

        private fun owners(changes: Int?): String? =
            when {
                changes == null -> {
                    "the files the app's own packages and labels come from are not all in this checkout: the " +
                        "names the phone judged with cannot be compared with it"
                }

                changes > 0 -> {
                    "the app's own packages or labels may have changed since live.json's commit (changed files " +
                        "they come from: $changes): the screens nobody judged would be judged with this " +
                        "checkout's, not the phone's: $ELSEWHERE"
                }

                else -> {
                    null
                }
            }

        /** What mends a difference between the phone's build and this checkout. */
        private const val ELSEWHERE = "import in a checkout of live.json's commit"
    }
}
