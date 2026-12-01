package dev.phoneagent.eval.judge

import okhttp3.OkHttpClient

// Rejected: the judge is pure; it reads what the harness collected and calls nothing.
internal val client = OkHttpClient()
