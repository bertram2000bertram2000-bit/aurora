package com.aurora.agent.model

fun newId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(10)
