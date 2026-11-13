package dev.phoneagent.eval.metrics

import dev.phoneagent.eval.harness.Batch

// Rejected: metrics are pure and know nothing of how runs were made.
internal fun count(batch: Batch) = batch.hashCode()
