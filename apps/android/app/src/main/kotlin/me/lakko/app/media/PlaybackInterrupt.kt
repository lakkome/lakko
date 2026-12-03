// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.media

/**
 * A call taking the device's audio pauses every voice message and video note
 * that plays, on whatever screen it plays, so no message plays into the call.
 * Players register here; the call host calls [interrupt] once, when the call
 * starts holding the audio ([callStartsPlaybackInterrupt]). Paused, not
 * stopped: the person can resume after the call.
 */
public object PlaybackInterrupt {
    private val players = LinkedHashSet<() -> Unit>()

    /** Where a failing pause is reported; replaced by host tests, which have
     *  no `android.util.Log`. */
    internal var warn: (String, Throwable) -> Unit = { message, cause ->
        android.util.Log.w("PlaybackInterrupt", message, cause)
    }

    /** Register a pause for every call start. Returns the unregister. */
    @Synchronized
    public fun register(pause: () -> Unit): () -> Unit {
        players.add(pause)
        return { unregister(pause) }
    }

    @Synchronized
    private fun unregister(pause: () -> Unit) {
        players.remove(pause)
    }

    /** Pause everything registered; a failing player does not stop the rest. */
    public fun interrupt() {
        val now = synchronized(this) { players.toList() }
        for (pause in now) {
            runCatching { pause() }.onFailure { warn("could not pause for the call", it) }
        }
    }
}

/** Whether this reading of "the call holds the device's audio" starts a call:
 *  off (or no reading yet) to on. */
public fun callStartsPlaybackInterrupt(holds: Boolean, before: Boolean?): Boolean = holds && before != true
