package dev.phoneagent.buildlogic

import org.gradle.api.InvalidUserDataException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency

/**
 * Module boundaries between projects (phase1 §2.1): nothing depends on [EVAL_PATH], the PC
 * evaluation harness. It drives devices over adb and carries a pass-through policy, so neither may
 * reach core, the app or the helper. A project dependency on it, in any configuration, fails while
 * the build is configured, naming the project and the configuration. [EVAL_PATH] itself is exempt:
 * Kover makes every module depend on itself. Applied with the quality conventions, so every module
 * has it.
 */
class ModuleBoundariesPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit =
        with(target) {
            val from = path
            if (from == EVAL_PATH) return
            configurations.configureEach {
                val configuration = name
                dependencies.configureEach {
                    if (this is ProjectDependency && path == EVAL_PATH) {
                        throw InvalidUserDataException(
                            "$from depends on $EVAL_PATH through '$configuration': nothing may depend on " +
                                "$EVAL_PATH (it drives devices and carries a pass-through policy, phase1 §2.1)",
                        )
                    }
                }
            }
        }
}

/** The evaluation module's project path. */
internal const val EVAL_PATH = ":eval"
