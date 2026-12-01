package dev.phoneagent.eval.judge

// Rejected: the pass-through policy named outside eval.remote, even without an import.
internal fun replay(policy: PassThroughPolicy) = policy.hashCode()
