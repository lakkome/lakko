// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.calls

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.lakko.app.account.AccountStoreGate

/**
 * The camera background a person chose (`docs/ux/call-backgrounds.md`,
 * ADR-0089): what the stored text means. The reading and writing of the
 * text is the Rust core's ([BackgroundChoiceCodec]); this client only
 * carries the result.
 */
internal sealed class BackgroundSelection {
    /** The camera as it is. */
    object None : BackgroundSelection()

    /** The room blurred ([strong]: so nothing in it can be told apart). */
    data class Blur(val strong: Boolean) : BackgroundSelection()

    /** One of the twelve picture presets that ship with the app (UX
     *  section 5); stored as `builtin:<id>`. */
    data class Preset(val id: String) : BackgroundSelection()

    /** One of the person's own photos ([BackgroundPhotoStore]). */
    data class Photo(val id: String) : BackgroundSelection()

    /** Whether the room is to be replaced: every choice but [None]. */
    val isBackground: Boolean get() = this !is None
}

/**
 * THE narrow / wide switch of the camera background
 * (`docs/ux/call-backgrounds.md` section 2.4, amended 2026-12-01): picture
 * backgrounds (presets and own photos) are offered only while the window is
 * wide by the one rule of `docs/ux/navigation.md` section 9.1
 * ([me.lakko.app.ui.shell.WindowLayout]): width class `MEDIUM` or
 * `EXPANDED` and height class not `COMPACT`. In a narrow window (a phone, a
 * folded foldable, a narrow multi-window pane) the `Background` section is
 * the one row `None`, `Blur`, `Strong blur`, and a stored picture choice
 * reads as `Blur`; the stored value is kept. Every narrow / wide decision of
 * the background goes through [backgroundPicturesAllowed]; nothing else asks.
 */
internal fun backgroundPicturesAllowed(wideWindow: Boolean): Boolean = wideWindow

/** [backgroundPicturesAllowed] for the activity's window now. */
internal fun backgroundPicturesAllowed(): Boolean =
    backgroundPicturesAllowed(me.lakko.app.ui.shell.WindowLayout.wide.value)

/** [selection] as this device may use it: a picture on a device that
 *  offers no pictures is the blur. */
internal fun BackgroundSelection.allowedOn(picturesAllowed: Boolean): BackgroundSelection =
    if (!picturesAllowed && (this is BackgroundSelection.Preset || this is BackgroundSelection.Photo)) {
        BackgroundSelection.Blur(strong = false)
    } else {
        this
    }

/**
 * What the compositor draws behind the person, decided at call time from a
 * [BackgroundSelection]: a selected photo that cannot be found turns into
 * the plain blur, never into the camera as it is (UX section 2.3, the
 * contract's "unreadable photo -> blur" rule).
 */
internal sealed class BackgroundLook {
    data class Blur(val strong: Boolean) : BackgroundLook()
    data class Preset(val id: String) : BackgroundLook()
    data class Photo(val id: String) : BackgroundLook()
}

/** [selection] as the compositor draws it; `null` for no background.
 *  [photoReadable] answers whether an own photo is there to read. */
internal fun backgroundLookFor(
    selection: BackgroundSelection,
    photoReadable: (id: String) -> Boolean,
): BackgroundLook? = when (selection) {
    BackgroundSelection.None -> null
    is BackgroundSelection.Blur -> BackgroundLook.Blur(selection.strong)
    is BackgroundSelection.Preset -> BackgroundLook.Preset(selection.id)
    is BackgroundSelection.Photo ->
        if (runCatching { photoReadable(selection.id) }.getOrDefault(false)) {
            BackgroundLook.Photo(selection.id)
        } else {
            BackgroundLook.Blur(strong = false)
        }
}

/**
 * The stored text <-> [BackgroundSelection], defined once in the Rust core
 * (`lakko-segment::Choice`, `backgroundChoiceFromStored` /
 * `backgroundChoiceToStored` on UniFFI): empty or `none` is no background,
 * any other text that cannot be read is the blur.
 */
internal interface BackgroundChoiceCodec {
    fun read(stored: String): BackgroundSelection
    fun write(selection: BackgroundSelection): String
}

/** The codec over the UniFFI bindings. */
internal object NativeBackgroundChoiceCodec : BackgroundChoiceCodec {
    override fun read(stored: String): BackgroundSelection = try {
        val choice = uniffi.lakko_ffi_uniffi.backgroundChoiceFromStored(stored)
        when (choice.kind) {
            uniffi.lakko_ffi_uniffi.BackgroundKind.NONE -> BackgroundSelection.None
            uniffi.lakko_ffi_uniffi.BackgroundKind.BLUR -> BackgroundSelection.Blur(strong = false)
            uniffi.lakko_ffi_uniffi.BackgroundKind.STRONG_BLUR -> BackgroundSelection.Blur(strong = true)
            uniffi.lakko_ffi_uniffi.BackgroundKind.PRESET -> BackgroundSelection.Preset(choice.id)
            uniffi.lakko_ffi_uniffi.BackgroundKind.PHOTO -> BackgroundSelection.Photo(choice.id)
        }
    } catch (_: Throwable) {
        // The rule could not be asked (no native library): hide the room
        // unless nothing was ever chosen.
        if (stored.isEmpty() || stored == "none") BackgroundSelection.None else BackgroundSelection.Blur(strong = false)
    }

    override fun write(selection: BackgroundSelection): String {
        val (kind, id) = when (selection) {
            BackgroundSelection.None -> uniffi.lakko_ffi_uniffi.BackgroundKind.NONE to ""
            is BackgroundSelection.Blur ->
                (if (selection.strong) uniffi.lakko_ffi_uniffi.BackgroundKind.STRONG_BLUR else uniffi.lakko_ffi_uniffi.BackgroundKind.BLUR) to ""
            is BackgroundSelection.Preset -> uniffi.lakko_ffi_uniffi.BackgroundKind.PRESET to selection.id
            is BackgroundSelection.Photo -> uniffi.lakko_ffi_uniffi.BackgroundKind.PHOTO to selection.id
        }
        return uniffi.lakko_ffi_uniffi.backgroundChoiceToStored(
            uniffi.lakko_ffi_uniffi.BackgroundChoice(kind = kind, id = id),
        )
    }
}

/**
 * Where one account's choice is kept on this device (UX section 8, since
 * 2026-12-01): filed under the signed-in account, wiped with it, never
 * synced and never sent. Per account because a `photo:` choice names one
 * account's photo.
 */
internal interface BackgroundChoiceStorage {
    /** The stored text; `null` when nothing was ever stored. Throws when
     *  the storage cannot be read. */
    fun read(): String?
    fun write(text: String)

    /** Forgets the stored text (the account wipe). */
    fun clear()
}

/** One account's choice in the preferences file [PREFS], under
 *  `background.<account folder name>`. A write goes through the account
 *  store gate (ADR-0077), so a signed-out account's choice is not written. */
internal class PrefsBackgroundChoiceStorage(
    private val prefs: SharedPreferences,
    private val accountIdB64: String,
) : BackgroundChoiceStorage {
    private val key = keyFor(accountIdB64)

    override fun read(): String? = prefs.getString(key, null)

    override fun write(text: String) {
        AccountStoreGate.write(accountIdB64) { prefs.edit().putString(key, text).apply() }
    }

    override fun clear() {
        prefs.edit().remove(key).apply()
    }

    companion object {
        const val PREFS = "lakko_call_video"

        /** The phone-wide key of the builds before 2026-12-01, removed on
         *  first use; nothing reads it. */
        const val LEGACY_KEY = "background"

        fun keyFor(accountIdB64: String): String =
            "background." + BackgroundPhotoStore.accountDirName(accountIdB64)
    }
}

/**
 * The stored choice of the signed-in account with what reads it. A storage
 * that cannot be read reads as the blur (fail toward hiding the room); a
 * choice made while the storage is broken still holds for this process.
 * When the signed-in account changes, the next read loads that account's
 * choice; with no account signed in the choice is no background.
 */
internal class BackgroundChoiceHolder(
    private val codec: BackgroundChoiceCodec,
    private val account: () -> String?,
    private val storage: (accountIdB64: String) -> BackgroundChoiceStorage?,
    /** [backgroundPicturesAllowed] now: in a narrow window a stored picture
     *  reads as the blur (the stored choice is kept). Asked again on every
     *  read, so a fold or a resize switches the camera at once. */
    private val picturesAllowed: () -> Boolean = { true },
) {
    /** The choice as the person made it (and as stored). */
    @Volatile private var chosen: BackgroundSelection = BackgroundSelection.None

    /** The choice as this window may use it ([allowedOn]). */
    private val state = MutableStateFlow<BackgroundSelection>(BackgroundSelection.None)
    @Volatile private var loaded = false
    @Volatile private var loadedFor: String? = null

    /**
     * Bumped on every choice made, including the same one again: a person
     * picking a background again restarts a failed processing (UX section 3).
     */
    @Volatile var generation: Long = 0L
        private set

    val selection: StateFlow<BackgroundSelection> = state.asStateFlow()

    /** The current choice as this window may use it, read from storage on
     *  first use and again when the signed-in account changed. */
    fun current(): BackgroundSelection {
        if (!loaded || loadedFor != account()) load()
        refresh()
        return state.value
    }

    /** The window became wide or narrow: a stored picture shows again, or
     *  reads as the blur. Changes nothing that is stored. */
    fun refresh() {
        val effective = chosen.allowedOn(picturesAllowed())
        if (state.value != effective) state.value = effective
    }

    @Synchronized
    fun load() {
        val acct = account()
        if (loaded && loadedFor == acct) return
        if (acct == null) {
            // Nobody signed in: no choice to read.
            chosen = BackgroundSelection.None
            state.value = BackgroundSelection.None
            loadedFor = null
            loaded = true
            return
        }
        // No storage yet (the preferences are opened by the first screen
        // that needs them): nothing read, asked again later.
        val store = storage(acct) ?: return
        val text = try {
            store.read()
        } catch (_: Throwable) {
            UNREADABLE
        }
        chosen = codec.read(text ?: "")
        state.value = chosen.allowedOn(picturesAllowed())
        loadedFor = acct
        loaded = true
    }

    /** The person chose [choice]. It is stored as chosen; in a narrow
     *  window a picture (a photo picked before the window narrowed) reads
     *  as the blur until the window is wide again (UX section 2.4). */
    @Synchronized
    fun select(choice: BackgroundSelection) {
        val acct = account()
        loaded = true
        loadedFor = acct
        chosen = choice
        state.value = choice.allowedOn(picturesAllowed())
        generation += 1
        if (acct == null) return
        try {
            storage(acct)?.write(codec.write(choice))
        } catch (_: Throwable) {
            // The choice still holds for this process.
        }
    }

    /** The account wipe: [accountIdB64]'s stored choice is forgotten, and
     *  when it is the one held, the held choice is no background. */
    @Synchronized
    fun forget(accountIdB64: String) {
        try {
            storage(accountIdB64)?.clear()
        } catch (_: Throwable) {
            // Nothing more to do: the wipe goes on.
        }
        if (loadedFor == accountIdB64) {
            chosen = BackgroundSelection.None
            state.value = BackgroundSelection.None
            loaded = false
            loadedFor = null
        }
    }

    private companion object {
        /** A text no codec reads as a choice: a storage that throws on
         *  read is judged as an unreadable choice, which is the blur. */
        const val UNREADABLE = "\u0000unreadable"
    }
}

/** The process-wide stored choice. */
internal object CameraBackgroundSetting {
    @Volatile private var prefs: SharedPreferences? = null

    val holder: BackgroundChoiceHolder = BackgroundChoiceHolder(
        codec = NativeBackgroundChoiceCodec,
        account = { me.lakko.app.contacts.AcceptedContactsStore.boundAccountB64 },
        storage = { account -> prefs?.let { PrefsBackgroundChoiceStorage(it, account) } },
        picturesAllowed = { backgroundPicturesAllowed() },
    )

    /** Opens the preferences file once; later calls are no-ops. */
    fun attach(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs != null) return
            prefs = try {
                context.applicationContext
                    .getSharedPreferences(PrefsBackgroundChoiceStorage.PREFS, Context.MODE_PRIVATE)
                    .also { it.edit().remove(PrefsBackgroundChoiceStorage.LEGACY_KEY).apply() }
            } catch (_: Throwable) {
                null
            }
        }
        holder.load()
    }
}
