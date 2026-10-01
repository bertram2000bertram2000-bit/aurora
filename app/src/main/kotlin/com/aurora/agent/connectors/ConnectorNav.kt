package com.aurora.agent.connectors

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Asks the app to show the Connectors screen: an instance id opens that connector's page, ""
 * the list. Set by tool cards ("Set up GitHub"); the app root consumes it and resets it to null.
 */
object ConnectorNav {
    val open = MutableStateFlow<String?>(null)
}
