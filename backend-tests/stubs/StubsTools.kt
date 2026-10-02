package com.aurora.agent.tools

import org.json.JSONObject

enum class Gate { ALLOW, ASK, BLOCK }
class GateDecision(val gate: Gate, val reason: String? = null)
class ToolError(message: String) : Exception(message)
fun prop(type: String, description: String): JSONObject = JSONObject().put("type", type).put("description", description)
