package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.tool.Tool

// Rejected: plan sign-in holds the plan's tokens and must never become a tool.
abstract class ImplementsTool : Tool
