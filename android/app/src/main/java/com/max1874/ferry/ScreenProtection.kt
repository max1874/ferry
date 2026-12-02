package com.max1874.ferry

/**
 * The one rule for hiding Ferry from the system, the same on every platform: only while a local app lock is set.
 * Then the window stays out of the app switcher (on Android the same flag also blocks screenshots and screen
 * recording) and leaving the app removes what it drew. With no local lock nothing is blocked, whatever is on
 * screen: Settings and the connect form included.
 *
 * [state] is null until the lock state has been read at startup: fail private until it is known.
 */
internal fun protectsScreen(state: FerryUiState?): Boolean = state == null || state.lockConfigured
