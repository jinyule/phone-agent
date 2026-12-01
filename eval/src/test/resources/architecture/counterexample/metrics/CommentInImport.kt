@file:Suppress("ktlint:standard:comment-wrapping")

package dev.phoneagent.eval.metrics

import dev.phoneagent.eval./* boundary */device.Getprop

// Rejected: a comment inside an import does not hide the unit it names (Codex S1).
internal fun read() = Getprop
