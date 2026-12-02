// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.lakko.app.auth.AuthRepository
import me.lakko.app.auth.AuthState
import me.lakko.app.auth.PhraseRevealGate
import me.lakko.app.auth.attemptsRetryAfterSecs
import me.lakko.app.auth.formatCountdown
import me.lakko.app.auth.phraseRevealGate
import me.lakko.app.auth.threeWordsSettingsLine
import me.lakko.app.l10n.UiText
import me.lakko.app.l10n.t
import me.lakko.app.l10n.text
import me.lakko.app.R
import me.lakko.app.ui.components.LkIcon
import me.lakko.app.ui.components.LkIconSize

/** What "Show recovery phrase" is doing. */
private sealed interface PhraseReveal {
    data object Hidden : PhraseReveal

    /** No screen lock on this device: the account's password is asked. */
    data class AskPassword(val password: String = "", val busy: Boolean = false, val error: UiText? = null) :
        PhraseReveal

    /** The publish of a reset's new keys is owed: the words are withheld. */
    data class PublishPending(
        val busy: Boolean = false,
        val error: UiText? = null,
        val waitUntilMs: Long? = null,
    ) : PhraseReveal

    data class Shown(val words: List<String>) : PhraseReveal
    data class Failed(val message: UiText) : PhraseReveal
}

/**
 * The recovery-phrase row: what the phrase is for, whether it is saved on
 * this device, and "Show recovery phrase". Showing it needs the device to
 * authenticate its owner first (fingerprint, face or the screen lock). On a
 * device with no screen lock the account's password is asked instead; an
 * account without a password (a guest) on such a device has nothing to be
 * asked, and the phrase is shown after the warning line.
 */
@Composable
internal fun RecoveryPhraseRow(
    authRepository: AuthRepository,
    phraseOnDevice: Boolean?,
    hasUsername: Boolean,
) {
    val scope = rememberCoroutineScope()
    var reveal: PhraseReveal by remember { mutableStateOf(PhraseReveal.Hidden) }

    // The gate ([phraseRevealGate]): while the publish of a reset is owed
    // the words are withheld, before and after the device's own
    // authentication; they are read only once nothing is owed.
    fun show() {
        scope.launch {
            val owed = withContext(Dispatchers.IO) { authRepository.publishOwed() }
            val phrase = if (owed) null else withContext(Dispatchers.IO) { authRepository.devicePhrase() }
            reveal = when (phraseRevealGate(publishOwed = owed, phraseOnDevice = phrase != null)) {
                PhraseRevealGate.PublishPending -> PhraseReveal.PublishPending()
                PhraseRevealGate.NotSaved -> PhraseReveal.Failed(UiText("settings.recovery.phrase.not_saved_here"))
                PhraseRevealGate.Show -> PhraseReveal.Shown(me.lakko.app.ui.auth.phraseWords(phrase.orEmpty()))
            }
        }
    }

    // A publish that settles (or comes to be owed) while this row is open.
    val publishRevision by authRepository.publishOwedRevision.collectAsStateWithLifecycle()
    LaunchedEffect(publishRevision) {
        val owed = withContext(Dispatchers.IO) { authRepository.publishOwed() }
        if (owed && reveal is PhraseReveal.Shown) reveal = PhraseReveal.PublishPending()
        if (!owed && reveal is PhraseReveal.PublishPending) reveal = PhraseReveal.Hidden
    }

    val authenticateDevice = rememberDeviceAuthenticator(title = t("settings.recovery.phrase.show")) { result ->
        when (result) {
            DeviceAuthResult.Authenticated -> show()
            DeviceAuthResult.NotAuthenticated -> Unit
            DeviceAuthResult.NoDeviceLock -> if (hasUsername) reveal = PhraseReveal.AskPassword() else show()
        }
    }

    // "Show recovery phrase": nothing is asked of the person while the words
    // would be withheld anyway.
    val authenticate: () -> Unit = {
        scope.launch {
            val owed = withContext(Dispatchers.IO) { authRepository.publishOwed() }
            if (owed) reveal = PhraseReveal.PublishPending() else authenticateDevice()
        }
    }

    ListItem(
        headlineContent = { Text(t("recovery.method.phrase.title")) },
        supportingContent = {
            Column {
                Text(t("settings.recovery.phrase.sub"))
                Text(
                    when (phraseOnDevice) {
                        null -> t("common.checking")
                        true -> t("settings.recovery.phrase.saved_here")
                        false -> t("settings.recovery.phrase.not_saved_here")
                    },
                )
            }
        },
        leadingContent = { LkIcon(R.drawable.ic_lk_key, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = LkIconSize.Row) },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
    )
    if (phraseOnDevice != true) return
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (val r = reveal) {
            PhraseReveal.Hidden -> Button(onClick = authenticate) { Text(t("settings.recovery.phrase.show")) }
            is PhraseReveal.AskPassword -> {
                Text(t("settings.recovery.phrase.password_prompt"), style = MaterialTheme.typography.bodyMedium)
                me.lakko.app.ui.auth.PasswordField(
                    value = r.password,
                    onValueChange = { reveal = r.copy(password = it, error = null) },
                    label = t("auth.password.label"),
                    enabled = !r.busy,
                    imeAction = ImeAction.Done,
                )
                r.error?.let {
                    Text(it.text(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    enabled = !r.busy && r.password.isNotEmpty(),
                    onClick = {
                        reveal = r.copy(busy = true, error = null)
                        scope.launch {
                            val bytes = r.password.toByteArray(Charsets.UTF_8)
                            try {
                                if (authRepository.verifyPassword(bytes)) {
                                    show()
                                } else {
                                    reveal = r.copy(
                                        busy = false,
                                        error = UiText("settings.recovery.phrase.wrong_password"),
                                    )
                                }
                            } catch (cause: Throwable) {
                                if (cause is kotlinx.coroutines.CancellationException) throw cause
                                reveal = r.copy(
                                    busy = false,
                                    error = enrollFailure(cause, UiText("settings.recovery.phrase.error.generic")),
                                )
                            } finally {
                                bytes.fill(0)
                            }
                        }
                    },
                ) { Text(if (r.busy) t("common.checking") else t("settings.recovery.phrase.show")) }
            }
            is PhraseReveal.PublishPending -> {
                // The directory's cool-down (UX 15.4): the minutes left, no
                // "Try again", and a retry by itself when the time is up.
                val owedReason by authRepository.freshPublishOwed.collectAsStateWithLifecycle()
                // An account with no saved phrase is told nothing about words.
                val wordless = remember { !authRepository.showsNewWordsHere() }
                val autoRetryAtMs = owedReason?.let {
                    me.lakko.app.auth.publishOwedScreenModel(it, wordless, nowMs = System.currentTimeMillis()).autoRetryAtMs
                }
                val autoRetryLeft = me.lakko.app.ui.auth.rememberRemainingMs(autoRetryAtMs)
                val waiting = owedReason?.let { reason ->
                    val nowMs = autoRetryAtMs?.let { it - autoRetryLeft } ?: System.currentTimeMillis()
                    me.lakko.app.auth.publishOwedScreenModel(reason, wordless, nowMs = nowMs)
                }
                LaunchedEffect(owedReason, autoRetryAtMs) {
                    val at = autoRetryAtMs ?: return@LaunchedEffect
                    kotlinx.coroutines.delay((at - System.currentTimeMillis()).coerceAtLeast(0L))
                    try {
                        authRepository.retryOwedPublish()
                    } catch (cause: Throwable) {
                        if (cause is kotlinx.coroutines.CancellationException) throw cause
                        android.util.Log.w("lakko-auth", "automatic publish retry did not finish: ${cause.javaClass.simpleName}")
                    }
                }
                val waitingKey = waiting?.waitingKey
                val waitingMinutes = waiting?.waitingMinutes
                if (waitingKey != null && waitingMinutes != null) {
                    Text(
                        t(waitingKey, emptyMap(), mapOf("minutes" to waitingMinutes.toULong())),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    return@Column
                }
                Text(t("recovery_phrase.fresh.publish_owed"), style = MaterialTheme.typography.bodyMedium)
                val waitLeft = me.lakko.app.ui.auth.rememberRemainingMs(r.waitUntilMs)
                val problem = if (waitLeft > 0L) {
                    t("recovery.error.rate_limited", mapOf("time" to formatCountdown(waitLeft)))
                } else {
                    r.error?.text()
                }
                problem?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    enabled = !r.busy && waitLeft <= 0L,
                    onClick = {
                        reveal = r.copy(busy = true, error = null)
                        scope.launch {
                            try {
                                // The publish steps that did not land, awaited;
                                // never a second reset.
                                authRepository.retryOwedPublish()
                                // Nothing is owed any more: back to the
                                // button, which asks the device to
                                // authenticate before the words appear.
                                reveal = PhraseReveal.Hidden
                            } catch (cause: Throwable) {
                                if (cause is kotlinx.coroutines.CancellationException) throw cause
                                val secs = attemptsRetryAfterSecs(cause)
                                reveal = if (secs != null) {
                                    r.copy(busy = false, waitUntilMs = System.currentTimeMillis() + secs * 1000L)
                                } else {
                                    r.copy(busy = false, error = me.lakko.app.ui.auth.freshPublishFailure(cause))
                                }
                            }
                        }
                    },
                ) { Text(if (r.busy) t("common.checking") else t("common.try_again")) }
            }
            is PhraseReveal.Shown -> {
                Text(
                    t("settings.recovery.phrase.confirm_show"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                me.lakko.app.ui.auth.RecoveryPhraseGrid(r.words)
                Button(onClick = { reveal = PhraseReveal.Hidden }) { Text(t("settings.recovery.phrase.hide")) }
            }
            is PhraseReveal.Failed -> Text(
                r.message.text(),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/**
 * Settings > Security > Password: choose a new password. This device already
 * holds the account's keys, so only the new password is typed. Not offered
 * to an account without a username (it has no password).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun PasswordScreen(
    authRepository: AuthRepository,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var saved by remember { mutableStateOf(false) }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(t("settings.password.title")) },
                navigationIcon = {
                    me.lakko.app.ui.shell.LakkoBackButton(onClick = onBack, contentDescription = t("common.back"))
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text(
                t("settings.password.lede"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 16.dp))
            if (saved) {
                Text(
                    t("recovery.new_password.saved"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            } else {
                me.lakko.app.ui.auth.NewPasswordForm(
                    repository = authRepository,
                    onSaved = { saved = true },
                )
            }
        }
    }
}

// ---- Authenticator app - UX 19.1b ---------------------------------

/**
 * Security > Protect your account > Authenticator app (`docs/ux/settings.md`
 * section 5): "On" for an account that has one, else "Set up
 * authenticator", which opens the one setup screen (the same as on the
 * sign-up step) in the app's own full-screen dialog. The screen needs the
 * 17.1 proof and draws its block itself.
 */
@Composable
internal fun AuthenticatorRow(authRepository: AuthRepository, enabled: Boolean) {
    var setupOpen by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(t("settings.recovery.totp.title")) },
        supportingContent = { Text(t("recovery.method.totp.sub")) },
        leadingContent = {
            LkIcon(R.drawable.ic_lk_lock_rotation, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = LkIconSize.Row)
        },
        trailingContent = if (enabled) {
            { Text(t("settings.recovery.totp.on"), fontWeight = FontWeight.SemiBold) }
        } else {
            null
        },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
    )
    if (!enabled) {
        androidx.compose.material3.TextButton(
            onClick = { setupOpen = true },
            modifier = Modifier.padding(horizontal = 16.dp),
        ) { Text(t("settings.recovery.totp.set_up")) }
    }
    if (setupOpen) {
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { setupOpen = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        ) {
            me.lakko.app.ui.shell.PhoneFormDialogContent {
            androidx.compose.material3.Surface(modifier = Modifier.fillMaxSize()) {
                me.lakko.app.ui.auth.AuthenticatorSetupScreen(
                    repository = authRepository,
                    onDone = { setupOpen = false },
                    onBack = { setupOpen = false },
                    showDoneLine = true,
                )
            }
            }
        }
    }
}

/**
 * What an enrolment failure reads as (ADR-0061: from its kind, never from
 * server prose): a limit says when to try again, a network failure says so,
 * anything else is the flow's generic sentence.
 */
private fun enrollFailure(err: Throwable, generic: UiText): UiText = when (err) {
    is me.lakko.app.auth.AuthHttpError -> me.lakko.app.auth.authLimitText(err) ?: generic
    is me.lakko.app.auth.AuthNetworkError -> UiText("common.error.offline")
    else -> generic
}
