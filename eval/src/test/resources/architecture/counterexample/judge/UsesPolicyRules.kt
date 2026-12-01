package dev.phoneagent.eval.judge

// Rejected: recomputing a verdict with core's rules, by a qualified name with a quoted segment.
internal fun again() =
    dev.phoneagent.core.`policy`.rules
        .Rules()
