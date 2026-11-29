// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.auth

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.lakko.app.BindingEpoch
import me.lakko.app.launchBound
import me.lakko.app.backup.DevicePhrase
import me.lakko.app.discovery.DiscoveryClient
import me.lakko.app.push.PushSubscriber
import me.lakko.app.webauthn.PasskeyKeysChoiceResult
import me.lakko.app.webauthn.PasskeyKeysOutcome
import me.lakko.app.webauthn.PasskeyLoginResult
import me.lakko.app.webauthn.PasskeyPhraseNotThisAccount
import me.lakko.app.webauthn.PasskeyVaultUnusable
import me.lakko.app.webauthn.WebauthnClient
import me.lakko.app.webauthn.WebauthnHttpError
import me.lakko.app.webauthn.WebauthnUserCancelledError
import uniffi.lakko_ffi_uniffi.FfiException
import uniffi.lakko_ffi_uniffi.Identity
import uniffi.lakko_ffi_uniffi.RecoveryMnemonic
import uniffi.lakko_ffi_uniffi.passkeyVaultOpen
import uniffi.lakko_ffi_uniffi.passkeyVaultSeal
import uniffi.lakko_ffi_uniffi.phraseCheckWords
import uniffi.lakko_ffi_uniffi.signLeafGenesis
import uniffi.lakko_ffi_uniffi.transparencyAccountKey
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

/**
 * Single source of truth for "is the user authenticated on this
 * device?". Mirror of `apps/web/src/auth/AuthContext.tsx`.
 *
 * Owns:
 *
 *   * an [AuthClient] (Ktor HTTP),
 *   * a [SessionStore] (SharedPreferences-backed `(accountId,
 *     username)` marker),
 *   * implicit access to [DeviceKeyStore] (Keystore-wrapped
 *     device root key on disk).
 *
 * Exposes a [StateFlow] of [AuthState] for the UI to
 * `collectAsStateWithLifecycle` against. Three states:
 *
 *   * [AuthState.Loading] — initial value before the constructor
 *     finishes rehydrating from disk. Practically invisible to
 *     the user because rehydration is synchronous SharedPreferences
 *     + a file `exists()` check; we keep the state for symmetry
 *     with `apps/web` where the IndexedDB lookup is genuinely
 *     async.
 *   * [AuthState.Anon] — no on-device session. Optionally carries
 *     the cached username so the Login form can pre-fill it
 *     ("welcome back, @alice — re-enter password").
 *   * [AuthState.Session] — fully restored or freshly authenticated.
 *
 * ## Recovery model
 *
 * Keys come back on a new device from another device, from a passkey that
 * carries them, or from the whole 12-word phrase; a device that still holds
 * the keys can sign in again with a passkey, three words of the phrase
 * (checked locally) or an authenticator code, and is then offered a new
 * password. Every device that holds the keys also holds the phrase
 * ([DevicePhrase]); every landing path that gives the device keys writes it.
 *
 * ## Discovery
 *
 * Like the web `AuthContext`, signup claims the `@username` (the login handle at
 * auth first, then discovery: [claimUsernameAtSignup]), login and recovery name
 * the account by its login handle with no lookup before a session
 * ([signInByName], ADR-0054 S5), and every landing that
 * holds the phrase seed publishes the identity bundle
 * ([identityPublicationFor]). KeyPackage upload and MLS state live in
 * `ChatRepository`, not here.
 */
public class AuthRepository(
    private val applicationContext: Context,
    private val sessionStore: SessionStore = SessionStore(applicationContext),
    private val deviceKeyStore: DeviceKeyStore = DeviceKeyStore,
    /** Lazy because constructing a Ktor [AuthClient] eagerly costs
     *  ~50 ms (OkHttp engine + thread pool). The login / signup
     *  screens only need it on submit, not on first paint. */
    private val authClientFactory: () -> AuthClient = { AuthClient() },
    /** G-4 (ADR-0016) — factory for the [DiscoveryClient] used to
     *  re-publish the identity bundle (+ supersession proof) on
     *  recover. Lazy for the same reason as [authClientFactory].
     *  Overridable so tests can supply a stub. */
    private val discoveryClientFactory: () -> DiscoveryClient = { DiscoveryClient() },
    /** ADR-0054 S5 - username to login handle (the native core). */
    private val loginHandleSource: LoginHandleSource = UniffiLoginHandleSource,
    /** ADR-0074 - this device's id for an account (its conversation leaf
     *  signature key); the native core derives it from the device seed. */
    private val deviceIds: DeviceIdSource = OnDeviceIdSource(applicationContext),
    /** The guest-account marker (`GuestAccount.kt`): plain preferences. */
    private val guestMarkers: MarkerStorage =
        SharedPrefsMarkerStorage(applicationContext, GUEST_ACCOUNT_PREFS),
) {
    /** 1.20d — dedicated scope for fire-and-forget push
     *  subscribe / unsubscribe coroutines. `SupervisorJob` so
     *  one failed leg doesn't tear down the others; bound to
     *  `Dispatchers.IO` because both legs are network-heavy. The
     *  scope's lifetime is the process — `AuthRepository` is a
     *  process-singleton in `LakkoApp.kt`. */
    private val pushScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** `@username` register (signup), over short-lived discovery clients.
     *  Nothing here looks a name up: sign-in and recovery go by login handle. */
    private val accountDirectory: AccountDirectory =
        DiscoveryAccountDirectory(discoveryClientFactory)

    /** ADR-0054 S5 - `PUT` / `DELETE /auth/login-handle`. */
    private val loginHandleBinder: LoginHandleBinder =
        AuthClientLoginHandleBinder(authClientFactory)

    /** ADR-0054 S5 - re-bind the login handle once per (session, username)
     *  per process, whichever path landed the session. */
    private val loginHandleRebinder: LoginHandleSessionRebinder =
        LoginHandleSessionRebinder(
            source = loginHandleSource,
            binder = loginHandleBinder,
            launch = { block -> pushScope.launch { block() } },
            log = { message -> Log.w("lakko-auth", message) },
            // ADR-0076 - a confirmed handle may let this device seed the
            // own-username register: the rule is evaluated again.
            onConfirmed = {
                pushScope.launch {
                    try {
                        onOwnUsernameState()
                    } catch (cause: Throwable) {
                        if (cause is kotlinx.coroutines.CancellationException) throw cause
                        Log.w("lakko-auth", "own username not applied: ${cause.javaClass.simpleName}")
                    }
                }
            },
        )

    /**
     * A session that landed with no username (a passkey sign-in on a new
     * device, `UsernamePrompt.kt`): the backup's name is adopted when auth
     * confirms it, else the prompt asks for it.
     */
    private val usernamePromptController: UsernamePromptController =
        UsernamePromptController(
            ports = object : UsernamePromptPorts {
                override fun session(): UsernamePromptSession? {
                    val session = mutableState.value as? AuthState.Session ?: return null
                    val accountIdB64 = session.account.accountIdB64
                    if (!secretsAreFor(accountIdB64)) return null
                    // A guest account has no username and no other device.
                    if (guestSessionOf(session, mutableGuest.value) != null) return null
                    if (guestAccountState(guestMarkers, accountIdB64) != null) return null
                    return UsernamePromptSession(accountIdB64, session.account.username)
                }

                override fun backupCandidates(accountIdB64: String): List<String> {
                    val accountId = mutableIdentitySecrets.value?.accountId ?: return emptyList()
                    val fromProfile = me.lakko.app.profile.OwnProfileStore.load(applicationContext, accountId)?.username
                    val live = ownUsernamePort?.state()?.takeIf { it.ready }?.username
                    val stored = me.lakko.app.devices.sync.DeviceGroupSyncRepository
                        .storedOwnUsername(applicationContext, accountIdB64)
                    return listOfNotNull(fromProfile, live, stored)
                }

                override fun handleFor(username: String): NamedHandle =
                    namedHandleOrRefuse(loginHandleSource, username)

                override suspend fun check(handle: ByteArray): LoginHandleState {
                    val token = sessionTokenProvider.current() ?: throw AuthClientArgError("not signed in")
                    return authClientFactory().use { it.checkLoginHandle(token, handle) }
                }

                override fun adopt(accountIdB64: String, username: String) {
                    adoptUsername(accountIdB64, username, renamedElsewhere = true)
                }
            },
            log = { message -> Log.i("lakko-auth", message) },
        )

    /** The username prompt (`UsernamePrompt.kt`), or `null` when closed. */
    public val usernamePrompt: StateFlow<UsernamePromptState?> get() = usernamePromptController.state

    /** The prompt's "Continue". */
    public suspend fun submitUsernamePrompt(typed: String) {
        usernamePromptController.submit(typed)
    }

    /** The prompt's "I don't remember". */
    public suspend fun forgotUsernamePrompt() {
        usernamePromptController.forgot()
    }

    /** The prompt's note was read. */
    public fun closeUsernamePromptNote() {
        usernamePromptController.closeNote()
    }

    /** Look at the session's username again (a session landed, a restore or
     *  the own-username register gave this device something). */
    private fun scheduleUsernamePrompt() {
        pushScope.launch {
            try {
                usernamePromptController.evaluate()
            } catch (cause: Throwable) {
                if (cause is kotlinx.coroutines.CancellationException) throw cause
                Log.w("lakko-auth", "username prompt not evaluated: ${cause.javaClass.simpleName}")
            }
        }
    }

    private val mutableState: MutableStateFlow<AuthState> =
        MutableStateFlow(AuthState.Loading)

    public val state: StateFlow<AuthState> = mutableState.asStateFlow()

    /**
     * The binding of this device to the account it is signed in to (a full
     * session, or parked after ACCESS on the phrase screens). It ends at
     * sign-out, at forget device and when another account lands; signing the
     * SAME account in again is a new binding.
     *
     * The flows below await the network and then land a session, write the
     * account's stores or wipe the device. A flow started under one binding
     * asks it after its awaits, so one that outlives a sign-out stands down
     * instead of signing the account back in, and background work launched
     * for an account ([launchBound]) stops with it.
     */
    private val accountBinding = BindingEpoch()
    private val boundAccountLock = Any()
    private var boundAccountIdB64: String? = null

    /**
     * The binding current now, for work outside this class that is started
     * for the signed-in account and must stand down when it leaves.
     */
    internal fun captureAccountBinding(): me.lakko.app.Binding = accountBinding.capture()

    /**
     * A sign-in whose round trip started under a binding that has since ended
     * does not land: the person signed out meanwhile, or another sign-in
     * (another account, a guest made for a call link) landed first. It ends
     * as a stale binding, which is a cancellation: no error is shown for a
     * request nobody is waiting for, and the session that IS on the device
     * stays. Password and passkey login, recover, the TOTP and contact
     * recoveries and the device restore ask this after their round trip and
     * before they write anything.
     *
     * A sign-in started signed out asks with [me.lakko.app.Binding.takeOver]:
     * the one that passes ends the binding it started under in the same step,
     * so of two sign-ins that are both out at once exactly one lands. Nothing
     * suspends between this and the landing. One started for an account that
     * is already on the device (a guest being kept, a parked account being
     * restored) only asks: it lands that same account, and the work bound to
     * it goes on.
     *
     * Signup and guest signup do NOT ask it after their commit point: the
     * account exists on the server by then, and abandoning the landing would
     * burn the username or leave an account whose phrase was never shown.
     */
    private fun SignInStart.standDownIfOvertaken() {
        if (startedSignedIn) bound.ensureCurrent() else bound.takeOver()
    }

    /** Where a sign-in started: the binding, whether an account was on the
     *  device (signed in or parked) at that moment, and the wipes so far, which
     *  gate the route's key writes ([SignInKeyWrites]). */
    private class SignInStart(
        val bound: me.lakko.app.Binding,
        val startedSignedIn: Boolean,
        val wipes: me.lakko.app.account.AccountStoreGate.WipeMark,
    )

    private fun signInStart(): SignInStart =
        SignInStart(
            bound = accountBinding.capture(),
            startedSignedIn = signedInAccountIdB64() != null,
            wipes = me.lakko.app.account.AccountStoreGate.wipeMark(),
        )

    /**
     * A sign-in for [accountIdB64] has passed its checks and is about to
     * write and land: its stores are written again. Before the landing
     * itself, because a sign-in writes on the way (a backup restored on the
     * phrase route, the join state of a device restore) and the account may
     * still be sealed from its last sign-out in this process.
     */
    private fun openStoresFor(accountIdB64: String) {
        me.lakko.app.account.AccountStoreGate.open(accountIdB64)
        // The token pool keeps its own "forgotten" marks, under its own lock.
        me.lakko.app.anon.AnonTokens.accountLanded(accountIdB64)
    }

    /** Record which account is bound; a change ends the previous binding. */
    private fun rebindAccount(accountIdB64: String?) {
        // Its stores are written again from here: a sign-out or a forget
        // sealed them ([me.lakko.app.account.AccountStoreGate]), and every
        // landing passes through this function.
        accountIdB64?.let(me.lakko.app.account.AccountStoreGate::open)
        accountIdB64?.let(me.lakko.app.anon.AnonTokens::accountLanded)
        val replaced = synchronized(boundAccountLock) {
            if (boundAccountIdB64 == accountIdB64) return
            boundAccountIdB64.also { boundAccountIdB64 = accountIdB64 }
        }
        // The account that was on the device is not any more: no write of
        // its session starts from here on.
        replaced?.let(me.lakko.app.account.AccountStoreGate::seal)
        accountBinding.advance()
    }

    /** Every write of [state] goes through here, so the binding can never
     *  name another account than the state does. */
    private var landedState: AuthState
        get() = mutableState.value
        set(value) {
            rebindAccount(
                when (value) {
                    is AuthState.Session -> value.account.accountIdB64
                    is AuthState.NeedsRecoveryPhrase -> value.account.accountIdB64
                    is AuthState.NeedsEarlierKeys -> value.account.accountIdB64
                    is AuthState.SaveFreshPhrase -> value.account.accountIdB64
                    AuthState.Loading, is AuthState.Anon -> null
                },
            )
            mutableState.value = value
        }

    /**
     * ADR-0073 section 3.5 / 4.2 — non-null once this device learned that its
     * keys are not the account's keys any more: a `401
     * key-generation-superseded` from the refresh or a bearer route (the
     * account was reset elsewhere), or a landing that found the directory
     * serving other keys. The app root shows the signed-out screen instead
     * of the app and runs the wipe ([wipeAfterKeyReset]); nothing dismisses
     * it but its one button, which goes to the sign-in screen.
     */
    private val mutableKeyResetSignOut: MutableStateFlow<KeyResetSignOut?> =
        MutableStateFlow(null)

    public val keyResetSignOut: StateFlow<KeyResetSignOut?> = mutableKeyResetSignOut.asStateFlow()

    private val recallStore: RecallRecordStore by lazy { RecallRecordStore.onDevice(applicationContext) }

    /**
     * Non-null while this device holds a recall record: the account's keys
     * were reset elsewhere, the account's data is already deleted here, and
     * the app root shows "Was it you?" (UX 18.4) instead of the app, in
     * every auth state and after a restart (it is loaded from the record at
     * launch, [rehydrate]).
     */
    private val mutableRecall: MutableStateFlow<RecallUi?> = MutableStateFlow(null)

    public val recall: StateFlow<RecallUi?> = mutableRecall.asStateFlow()

    /** `true` for the rest of the session that took the account back: one
     *  line at the top of the chat list (`devices.recall.done`). Memory only. */
    private val mutableRecallDone: MutableStateFlow<Boolean> = MutableStateFlow(false)

    public val recallDone: StateFlow<Boolean> = mutableRecallDone.asStateFlow()

    public fun dismissRecallDone() {
        mutableRecallDone.value = false
    }

    /**
     * ADR-0073 section 3.3 — the one token provider every request of this
     * process goes through ([me.lakko.app.transport.SessionBearerEngine]
     * reads it per request). Installed with the pair of every landing;
     * refreshes ahead of expiry; reports the refresh route's refusals here.
     */
    private val sessionTokenProvider: SessionTokenProvider = SessionTokenProvider(
        refresher = object : SessionTokenProvider.SessionRefresher {
            override suspend fun refresh(refreshToken: String): SessionPair =
                authClientFactory().use { it.sessionRefresh(refreshToken) }
        },
        log = { message -> Log.w("lakko-auth", message) },
    )

    // -----------------------------------------------------------------
    // ADR-0099 section 4 - a suspended account
    // -----------------------------------------------------------------

    /**
     * The suspended mode of the account this device serves (`Suspension.kt`).
     * Entered by a landing's `403 account-suspended` ([landSuspended]) or by
     * a refresh that answered it (the token provider's `onSuspended`); left
     * when the refresh route answers a normal pair.
     */
    private val suspensionController: SuspensionController = SuspensionController(
        ports = object : SuspensionPorts {
            override suspend fun refresh(refreshToken: String): SuspensionRefresh = try {
                SuspensionRefresh.Resumed(authClientFactory().use { it.sessionRefresh(refreshToken) })
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (err: AuthHttpError) {
                val suspended = err.suspended
                val refusal = sessionRefusalOf(err.status, err.code)
                when {
                    suspended != null -> SuspensionRefresh.Suspended(suspended)
                    refusal != null -> SuspensionRefresh.Refused(refusal)
                    else -> SuspensionRefresh.Unreachable
                }
            } catch (_: AuthNetworkError) {
                SuspensionRefresh.Unreachable
            }

            override suspend fun status(restrictedToken: String): SuspensionStatusAnswer = try {
                authClientFactory().use { it.suspensionStatus(restrictedToken) }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                SuspensionStatusAnswer.Unreachable
            }

            override suspend fun appeal(restrictedToken: String, text: String): AppealAnswer =
                sendSuspensionAppeal(restrictedToken, text)

            override fun save(credentials: SuspendedCredentials) {
                SuspensionStore.put(applicationContext, credentials)
            }

            override fun clear(accountIdB64: String) {
                SuspensionStore.delete(applicationContext, accountIdB64)
            }
        },
        events = object : SuspensionEvents {
            override fun onCredentials(credentials: SuspendedCredentials) = serveSuspended(credentials)

            override fun onResumed(accountIdB64: String, pair: SessionPair) = resumeAfterSuspension(accountIdB64, pair)

            override fun onRefused(accountIdB64: String, refusal: SessionRefusal) {
                SuspensionGate.set(false)
                when (refusal) {
                    SessionRefusal.KeysReset -> onKeysSuperseded(accountIdB64)
                    SessionRefusal.DeviceRevoked -> onDeviceRevoked(accountIdB64)
                    SessionRefusal.RefreshInvalid, SessionRefusal.Unauthorized ->
                        if (signedInAccountIdB64() == accountIdB64) logout() else landedState = AuthState.Anon(
                            cachedUsername = sessionStore.load()?.username,
                        )
                }
            }
        },
        log = { message -> Log.w("lakko-auth", message) },
    )

    /** `null` while the account is not suspended; the app root draws the
     *  suspended screen (or the read-only app) from it. */
    public val suspension: StateFlow<SuspensionUi?> = suspensionController.ui

    /** "Read my chats". */
    public fun suspensionReadChats(): Unit = suspensionController.readChats()

    /** Back to the suspended screen. */
    public fun suspensionShowScreen(): Unit = suspensionController.showScreen()

    /** Ask the refresh route now and every ten minutes, until the mode ends
     *  (the app root runs it while the app is in front). */
    public suspend fun keepCheckingSuspension(): Unit = suspensionController.keepChecking()

    /** Load the suspended screen's details again (its retry). */
    public suspend fun reloadSuspensionDetails(): Unit = suspensionController.loadDetails()

    /** Send the one appeal. */
    public suspend fun sendAppeal(text: String): AppealAnswer = suspensionController.sendAppeal(text)

    /**
     * The credentials of a suspension, as the session of their account: the
     * restricted pair is what the provider serves and what the live secrets
     * carry (so Delete account and Sign out go with the `s1`), the landing's
     * grant is the fresh-auth proof, and the transport refuses DS writes.
     */
    private fun serveSuspended(credentials: SuspendedCredentials) {
        val acct = credentials.accountIdB64
        SuspensionGate.set(true)
        if (credentials.freshGrant != null) {
            // Which sign-in minted it is not kept with the suspended
            // credentials; a suspended account resets nothing, so the proof
            // is never read as a password's.
            freshAuth.put(
                acct,
                credentials.freshGrant,
                credentials.freshGrantExpiresAtMs,
                System.currentTimeMillis(),
                byPassword = false,
            )
        }
        val pair = credentials.asSessionPair()
        sessionTokenProvider.serveSuspended(credentials)
        val live = mutableIdentitySecrets.value
        if (live != null && base64Encode(live.accountId) == acct) {
            mutableIdentitySecrets.value = live.copy(session = pair)
            persistSessionPairBestEffort(acct, pair)
        }
    }

    /** The suspension ended: the account's normal pair, silently. */
    private fun resumeAfterSuspension(accountIdB64: String, pair: SessionPair) {
        SuspensionGate.set(false)
        val live = mutableIdentitySecrets.value
        if (live != null && base64Encode(live.accountId) == accountIdB64 && signedInAccountIdB64() == accountIdB64) {
            persistSessionPairBestEffort(accountIdB64, pair)
            installSessionPair(accountIdB64, pair)
            mutableIdentitySecrets.value = live.copy(session = pair)
            subscribePushBestEffort("suspension-ended")
            return
        }
        // A device that never held the account's keys: the pair alone lands
        // nothing; the person signs in again, now unsuspended.
        if (signedInAccountIdB64() == null) {
            landedState = AuthState.Anon(cachedUsername = sessionStore.load()?.username)
        }
    }

    /** The suspension record kept for [accountIdB64], or `null`. */
    private fun storedSuspension(accountIdB64: String): SuspendedCredentials? = try {
        SuspensionStore.get(applicationContext, accountIdB64)
    } catch (cause: Throwable) {
        Log.w("lakko-auth", "suspension record not readable: ${cause.javaClass.simpleName}")
        null
    }

    /**
     * ADR-0099 section 4 - a suspended account on a device without its chats
     * has no session to prove for, and its suspended screen offers Delete
     * account: the proof is for the suspended account.
     */
    private fun suspendedProofTarget(): ProofTarget? {
        val creds = suspensionController.credentials() ?: return null
        val bytes = try {
            base64Decode(creds.accountIdB64)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val username = try {
            sessionStore.load()?.takeIf { it.accountIdB64 == creds.accountIdB64 }?.username
        } catch (_: Exception) {
            null
        }
        return ProofTarget(bytes, creds.accountIdB64, username.orEmpty())
    }

    /** The account Delete account erases and the bearer it goes with: the
     *  live session's, else (ADR-0099, a suspended account on a device
     *  without its chats) the restricted session's. */
    public fun accountForDeletion(): AccountForDeletion? {
        mutableIdentitySecrets.value?.let { return AccountForDeletion(it.accountId, it.sessionToken, it.accountIdentitySeed) }
        val creds = suspensionController.credentials() ?: return null
        val bytes = try {
            base64Decode(creds.accountIdB64)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return AccountForDeletion(bytes, creds.restrictedToken)
    }

    /** The provider saw the refresh route answer the suspension. */
    private fun onProviderSuspended(accountIdB64: String, credentials: SuspendedCredentials) {
        if (credentials.accountIdB64 != accountIdB64) return
        suspensionController.enter(credentials, canRead = signedInAccountIdB64() == accountIdB64 &&
            mutableState.value is AuthState.Session)
    }

    /** The provider's own refresh brought a normal pair while suspended. */
    private fun onProviderResumed(accountIdB64: String) {
        if (suspensionController.credentials()?.accountIdB64 != accountIdB64) return
        suspensionController.clear()
        SuspensionGate.set(false)
    }

    /**
     * A landing route answered `403 account-suspended` (ADR-0099 section 4):
     * keep the restricted session and the refresh credential and land the
     * account as a sign-in would, in suspended mode. A device that holds the
     * account's keys lands its session (the chats are readable); a fresh
     * device has nothing to read and shows the suspended screen alone.
     */
    private fun landSuspended(credentials: SuspendedCredentials, typedUsername: String?) {
        val acct = credentials.accountIdB64
        val cached = sessionStore.load()
        val username = cached?.takeIf { it.accountIdB64 == acct }?.username
            ?: typedUsername?.trim()?.removePrefix("@").orEmpty()
        openStoresFor(acct)
        try {
            sessionStore.save(PersistedSession(accountIdB64 = acct, username = username))
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "session marker persist (suspended) failed: ${cause.javaClass.simpleName}")
        }
        val accountIdBytes = try {
            base64Decode(acct)
        } catch (_: IllegalArgumentException) {
            null
        }
        val hasDeviceKey = try {
            deviceKeyStore.getDeviceKey(applicationContext, acct)?.let { it.fill(0); true } ?: false
        } catch (_: Throwable) {
            false
        }
        val seed = if (hasDeviceKey && accountIdBytes != null) {
            try {
                AccountIdentitySeedStore.getAccountIdentitySeed(applicationContext, acct)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        if (seed == null || accountIdBytes == null || seed.size != AccountIdentitySeedStore.SEED_LENGTH) {
            seed?.fill(0)
            Log.i("lakko-auth", "signed in to a suspended account; no chats on this device")
            suspensionController.enter(credentials, canRead = false)
            return
        }
        val exportKey = try {
            ExportKeyStore.getExportKey(applicationContext, acct)
        } catch (_: Throwable) {
            null
        }?.takeIf { it.size == ExportKeyStore.EXPORT_KEY_LENGTH } ?: ByteArray(0)
        val pair = credentials.asSessionPair()
        persistSessionPairBestEffort(acct, pair)
        installSessionPair(acct, pair)
        publishIdentitySecrets(
            IdentitySecrets(
                accountId = accountIdBytes,
                exportKey = exportKey,
                accountIdentitySeed = seed,
                session = pair,
            ),
        )
        landedState = AuthState.Session(account = SessionAccount(accountIdB64 = acct, username = username))
        Log.i("lakko-auth", "signed in to a suspended account")
        suspensionController.enter(credentials, canRead = true)
    }

    /** Run a landing; a `403 account-suspended` lands the account in
     *  suspended mode instead of failing ([landSuspended]). */
    private suspend inline fun landingOrSuspended(typedUsername: String?, landing: () -> Unit) {
        try {
            landing()
        } catch (err: AuthHttpError) {
            landSuspended(err.suspended ?: throw err, typedUsername)
        } catch (err: me.lakko.app.webauthn.WebauthnHttpError) {
            landSuspended(err.suspended ?: throw err, typedUsername)
        }
    }

    /** Seal the appeal to the moderators and send it with the `s1`. */
    private suspend fun sendSuspensionAppeal(restrictedToken: String, text: String): AppealAnswer {
        val root = me.lakko.app.moderation.pinnedModerationRootKey() ?: return AppealAnswer.UNAVAILABLE
        // ADR-0099: the list is verified under the root and checked against
        // the device's floor, as the report sheet's, before anything is sealed.
        val list = when (
            val fetch = me.lakko.app.moderation.ModeratorListCache.shared.fetchVerified()
        ) {
            is me.lakko.app.moderation.ModeratorListFetch.Ok -> fetch.bytes
            me.lakko.app.moderation.ModeratorListFetch.Unavailable -> return AppealAnswer.UNAVAILABLE
            else -> return AppealAnswer.FAILED
        }
        val sealed = try {
            uniffi.lakko_ffi_uniffi.sealModerationAppeal(text, list, root)
        } catch (_: Throwable) {
            return AppealAnswer.FAILED
        }
        return try {
            authClientFactory().use { it.suspensionAppeal(restrictedToken, sealed) }
            AppealAnswer.SENT
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (err: AuthHttpError) {
            when (err.code) {
                "appeal-already-sent" -> AppealAnswer.SENT
                "not-suspended" -> AppealAnswer.NOT_SUSPENDED
                else -> AppealAnswer.FAILED
            }
        } catch (_: Throwable) {
            AppealAnswer.FAILED
        }
    }

    /**
     * Sign out from the suspended screen: the server is told with the `s1`
     * (the restricted session opens the logout route), then the ordinary
     * local sign-out; nothing is wiped beyond what a sign-out drops.
     */
    public fun signOutSuspended() {
        val creds = suspensionController.credentials()
        val sessionHeld = sessionTokenProvider.peek() != null
        suspensionController.clear()
        SuspensionGate.set(false)
        if (creds != null && !sessionHeld) {
            pushScope.launch {
                try {
                    authClientFactory().use { it.sessionLogout(creds.restrictedToken) }
                } catch (cause: Throwable) {
                    if (cause is kotlinx.coroutines.CancellationException) throw cause
                    Log.w("lakko-auth", "server logout (suspended) not confirmed: ${cause.javaClass.simpleName}")
                }
            }
        }
        logout()
    }

    /**
     * In-memory identity secrets — the OPAQUE export key + the
     * raw account id bytes for the active session.
     *
     * Mirror of `apps/web/src/auth/AuthContext.tsx::identitySecrets`.
     * Populated whenever the user has **just authenticated**
     * (signup, login, recover) — those flows have the export key
     * in scope and can stash it for the duration of the current
     * process lifetime. **Cleared on logout / forgetDevice**.
     *
     * **Also populated on a cold-start restore** when the persisted
     * session token is unexpired and the AccountIdentity (phrase)
     * seed is readable ([decideSessionRestore]). A restore that
     * cannot populate it lands [AuthState.Anon] instead, so
     * `state == Session` always implies non-null secrets. (Before
     * this, a restore returned `Session` with `null` secrets and
     * locked the user out until they logged out and back in.)
     * Consumers still null-check, because the secrets are cleared
     * a moment before the state flips on logout.
     *
     * The shape mirrors the web `IdentitySecrets` so the
     * cross-platform mental model stays uniform: same lifecycle,
     * same restore-from-persisted-token, same wipe-on-logout.
     */
    private val mutableIdentitySecrets: MutableStateFlow<IdentitySecrets?> =
        MutableStateFlow(null)

    public val identitySecrets: StateFlow<IdentitySecrets?> =
        mutableIdentitySecrets.asStateFlow()

    /**
     * The guest account this device holds a session for (`GuestAccount.kt`,
     * `docs/ux/call-links.md` section 9), or `null`. Made to join a call from
     * a link; the person has not decided whether to keep it.
     *
     * Published separately from [state], so read it through [guestSessionOf],
     * which matches it to the session's account. It is written BEFORE the
     * state flips to a session and cleared AFTER the state leaves it, so the
     * app shell is never drawn for a guest in between.
     */
    private val mutableGuest: MutableStateFlow<GuestSession?> =
        MutableStateFlow(null)

    public val guestAccount: StateFlow<GuestSession?> = mutableGuest.asStateFlow()

    /**
     * ADR-0037 §6 (G-11) — non-null while a restore is BLOCKED on the user
     * deciding whether to accept a STALE backup head (a possible rollback
     * replay). The restore coroutine (in the recover flow) suspends on
     * [awaitStaleOverride]; the UI observes this StateFlow, shows a destructive
     * confirm dialog, and resolves it via [resolveStaleOverride]. NEVER
     * auto-accepted (invariant #4).
     */
    private val mutableStaleOverridePrompt: MutableStateFlow<StaleOverridePrompt?> =
        MutableStateFlow(null)

    public val staleOverridePrompt: StateFlow<StaleOverridePrompt?> =
        mutableStaleOverridePrompt.asStateFlow()

    /** The in-flight stale-override decision channel — one at a time (a restore
     *  is a serial flow). */
    private val staleOverrideDeferred: AtomicReference<CompletableDeferred<Boolean>?> =
        AtomicReference(null)

    /**
     * ADR-0037 §6 (G-11) — non-null when a restore was HARD-refused by the
     * rollback gate (an unambiguous tamper / corruption of the served backup
     * head). Surfaced as a dismissible security alarm banner. `null` in the
     * normal case; the restore proceeds with no backup applied.
     */
    private val mutableRollbackAlert: MutableStateFlow<BackupRollbackAlert?> =
        MutableStateFlow(null)

    public val rollbackAlert: StateFlow<BackupRollbackAlert?> =
        mutableRollbackAlert.asStateFlow()

    /**
     * ADR-0017 fresh-device fail-safe: when a password / passkey
     * auth succeeds but no AccountIdentity (phrase) seed is cached on
     * this device, we stash everything needed to finish the session
     * here and flip the state to [AuthState.NeedsRecoveryPhrase]. The
     * UI then calls [provideRecoveryPhrase], which reads this back.
     * Single-slot — only one auth flow is ever pending at a time.
     */
    private val pendingRecovery: AtomicReference<PendingRecovery?> =
        AtomicReference(null)

    /** The fresh-auth proof of the newest password or passkey sign-in (or
     *  sign-up), in memory only ([FreshAuthHolder]; UX section 17): dropped
     *  on sign-out, on the account wipe, on expiry, on an account change and
     *  after a key reset. */
    private val freshAuth: FreshAuthHolder = FreshAuthHolder()

    /** How the session on this device was landed (UX 17.6), in memory with
     *  the session. */
    @Volatile
    private var sessionLandingKind: SessionLanding = SessionLanding.Other

    /** When the local three-word check last passed for an account, this
     *  process only: the other key to the password change (brief item 7). */
    private val wordsCheckedAtMs: java.util.concurrent.ConcurrentHashMap<String, Long> =
        java.util.concurrent.ConcurrentHashMap()

    /** ADR-0017 lost-everything fallback — the minted fresh phrase +
     *  completion context, parked between [mintFreshIdentity] and
     *  [confirmFreshPhraseSaved]. */
    private val pendingFreshPhrase: AtomicReference<PendingFreshPhrase?> =
        AtomicReference(null)

    /** The debts a landing can leave: a phrase still to be shown, the
     *  publish of a reset's new keys ([RecoveryOwedStore]). */
    private val owedStore: RecoveryOwedStore by lazy { RecoveryOwedStore.onDevice(applicationContext) }

    // ADR-0074 - declared ahead of `init`, which starts the restore that reads them.
    private val genesisRecorded: GenesisRecordedStore by lazy { GenesisRecordedStore.onDevice(applicationContext) }

    private val logoutOwedStore: LogoutOwedStore by lazy { LogoutOwedStore.onDevice(applicationContext) }

    /** One bind / mint at a time: two landings must not race each other's pair. */
    private val sessionDutyMutex: Mutex = Mutex()

    /**
     * Bumped each time a session that was already installed got bound to
     * this device in the background (a restored session, or a landing whose
     * bind could not be made at once). The KeyPackage publish of an unbound
     * session is refused (`403 device-mismatch`), so the app root republishes
     * when this moves.
     */
    private val mutableDeviceBoundRevision: MutableStateFlow<Int> = MutableStateFlow(0)

    public val deviceBoundRevision: StateFlow<Int> = mutableDeviceBoundRevision.asStateFlow()

    /** ADR-0073: the attestation and step markers of a reset whose publish is
     *  still owed. */
    /** ADR-0074 T5 item 25 - a `recall/finish` that was sent and not
     *  answered, with the phrase it would make the account's. Memory only:
     *  a process death loses it, and the person then opens another attempt. */
    private class PendingRecallFinish(
        val accountIdB64: String,
        val request: RecallFinishRequest,
        val firstSentAtMs: Long,
        val seed: ByteArray,
        val phrase: String,
        val newSignaturePubkey: ByteArray,
        /** The new password's export key the request was made with. */
        val exportKey: ByteArray? = null,
    )

    private val pendingRecallFinish = java.util.concurrent.atomic.AtomicReference<PendingRecallFinish?>(null)

    private val keyResetOwedStore: KeyResetOwedStore by lazy { KeyResetOwedStore.onDevice(applicationContext) }

    /** ADR-0101 - the reset's continuity window, previous key and the owed
     *  announcement, per account. */
    private val resetContinuityStore: ResetContinuityStore by lazy { ResetContinuityStore.onDevice(applicationContext) }

    /** When the person last signed in on this device, per account, this
     *  process: what lets a reset older than 30 days be published after all
     *  ([attestationAgeAt]). */
    private val signedInAtMs: java.util.concurrent.ConcurrentHashMap<String, Long> =
        java.util.concurrent.ConcurrentHashMap()

    /** The local three-word guess budget, per account. */
    private val threeWordsBudgetStore: ThreeWordsBudgetStore by lazy {
        ThreeWordsBudgetStore.onDevice(applicationContext)
    }

    /**
     * The recovery phrase a fresh identity generated and whose screen was
     * left, until the person confirms they saved it; `null` otherwise. (A
     * sign-up shows no phrase: ADR-0075 D2.) While non-null the app root shows the phrase step instead
     * of the app. The fact that it is owed survives a restart
     * ([RecoveryOwedStore]); the phrase itself is read back from the phrase
     * store when the next session for the account lands.
     */
    private val mutableSignupPhrase: MutableStateFlow<String?> = MutableStateFlow(null)

    public val signupPhrase: StateFlow<String?> = mutableSignupPhrase.asStateFlow()

    // ---- ADR-0075: how the account is protected --------------------------

    private val protectionStore: AccountProtectionStore by lazy { AccountProtectionStore.onDevice(applicationContext) }

    private val noticeStore: AccountNoticeStore by lazy { AccountNoticeStore.onDevice(applicationContext) }

    /** `GET /recovery-email` of the signed-in account as last read; `null`
     *  until a landing (or Settings) read it. Never the address. */
    private val mutableRecoveryEmail: MutableStateFlow<RecoveryEmailStatus?> = MutableStateFlow(null)

    public val recoveryEmail: StateFlow<RecoveryEmailStatus?> = mutableRecoveryEmail.asStateFlow()

    /** `true` while the "Protect your account" step of sign-up (UX 19.1a) is
     *  not answered: the app root shows it instead of the app. Survives a
     *  restart ([AccountProtectionStore]). */
    private val mutableProtectStepOwed: MutableStateFlow<Boolean> = MutableStateFlow(false)

    public val protectStepOwed: StateFlow<Boolean> = mutableProtectStepOwed.asStateFlow()

    /** What happened to the account elsewhere and was not shown here yet
     *  (UX 19.2 / 19.5 / 19.6), oldest first. Memory only: the cursor is
     *  stored once a notice is fetched, so each is shown once. */
    private val mutableAccountNotices: MutableStateFlow<List<AccountNotice>> = MutableStateFlow(emptyList())

    public val accountNotices: StateFlow<List<AccountNotice>> = mutableAccountNotices.asStateFlow()

    /** The synced state's recovery-email register (ADR-0075, amended
     *  2026-10-13); set by the app root, which owns the sync runtime. */
    @Volatile
    public var recoveryAddressPort: RecoveryAddressPort? = null

    /** The address this device holds for the signed-in account, or `null`.
     *  Shown in Settings; never logged. */
    private val mutableRecoveryAddress: MutableStateFlow<String?> = MutableStateFlow(null)

    public val recoveryAddress: StateFlow<String?> = mutableRecoveryAddress.asStateFlow()

    /** The synced state's own-username register (ADR-0076). */
    @Volatile
    public var ownUsernamePort: OwnUsernamePort? = null

    /** Told that the account's username changed on this device's marker
     *  (a rename here, or one adopted from another device): the app root
     *  updates the stored profile and re-publishes. [renamedElsewhere] is
     *  `true` for an adopted name (the certificate must be fetched again). */
    @Volatile
    public var onUsernameChanged: ((username: String, renamedElsewhere: Boolean) -> Unit)? = null

    /** A name this device wrote while the synced state was closed (sign-up,
     *  a guest claim): account id to name. */
    private val pendingUsernameWrite: AtomicReference<Pair<String, String>?> = AtomicReference(null)

    private val renameStore: UsernameRenameStore by lazy { UsernameRenameStore.onDevice(applicationContext) }

    /** `true` while this device's own rename is between its steps. */
    @Volatile
    private var renaming: Boolean = false

    /** A register write made before the synced state was open (a recovery
     *  on a fresh device): account id to address (`null` = removed). */
    private val pendingAddressWrite: AtomicReference<Pair<String, String?>?> = AtomicReference(null)

    // ---- UX 19.1a to 19.1d: the second way in, and what keeps the chats --

    /** Which of the three second ways in the signed-in account has (a
     *  recovery email, an authenticator, a passkey); `null` until read. The
     *  app root shows the protect step before the app while an account with
     *  a username has none ([factorStepRequired]). */
    private val mutableAccountFactors: MutableStateFlow<AccountFactors?> = MutableStateFlow(null)

    public val accountFactors: StateFlow<AccountFactors?> = mutableAccountFactors.asStateFlow()

    private val sealStateStore: SealStateStore by lazy { SealStateStore.onDevice(applicationContext) }

    /** The account's seal announcement as this device last read or published
     *  it (ADR-0101 section 10): what would bring the chats back after a key
     *  reset. `null` until known. */
    private val mutableSealView: MutableStateFlow<SealAnnouncementView?> = MutableStateFlow(null)

    public val sealView: StateFlow<SealAnnouncementView?> = mutableSealView.asStateFlow()

    /** `true` while the once-per-device dialog of UX 19.1d is due: "Your
     *  chats depend on your password". Closed with [closePasswordOnlyDialog]. */
    private val mutablePasswordOnlyDialog: MutableStateFlow<Boolean> = MutableStateFlow(false)

    public val passwordOnlyDialog: StateFlow<Boolean> = mutablePasswordOnlyDialog.asStateFlow()

    /** One announce at a time per process: two would number alike. */
    private val sealAnnounceMutex = kotlinx.coroutines.sync.Mutex()

    /** Passkey seals made on this device and not announced yet (a passkey
     *  was just added): account id to entries. Also kept on disk
     *  ([SealStateStore.pendingPasskeys]) until announced. */
    private val pendingPasskeySeals: java.util.concurrent.ConcurrentHashMap<String, List<SealEntryView>> =
        java.util.concurrent.ConcurrentHashMap()

    /** The passkey seals not announced yet: this run's and those kept from
     *  an earlier run ([SealStateStore.pendingPasskeys]), one per tag. */
    private fun pendingPasskeySealsOf(accountIdB64: String): List<SealEntryView> {
        val memory = pendingPasskeySeals[accountIdB64].orEmpty()
        val kept = sealStateStore.pendingPasskeys(accountIdB64).filterNot { k -> memory.any { it.tagHex == k.tagHex } }
        return memory + kept
    }

    /** Until when "It was not me" lets this device choose a new password
     *  without another proof (UX 19.6: the device holds the keys). */
    private val noticePasswordUnlockUntilMs: MutableMap<String, Long> = java.util.concurrent.ConcurrentHashMap()

    /** Bumped whenever the publish debt of the signed-in account may have
     *  changed, so a screen that shows it reads it again. */
    private val mutablePublishOwedRevision: MutableStateFlow<Int> = MutableStateFlow(0)

    public val publishOwedRevision: StateFlow<Int> = mutablePublishOwedRevision.asStateFlow()

    /** Why the restore prompt is up after a passkey sign-in, or `null`. */
    private val mutableRestoreNotice: MutableStateFlow<RestoreNotice?> = MutableStateFlow(null)

    public val restoreNotice: StateFlow<RestoreNotice?> = mutableRestoreNotice.asStateFlow()

    /**
     * A forgot-password route succeeded (three words, an authenticator code,
     * a passkey, another device from the recovery list), so "Choose a new
     * password" is owed once the device holds the keys. In memory only: a
     * restart drops the offer, and Settings > Security keeps the same form.
     * The app root shows the step while this is `true` AND
     * [canReplacePassword].
     */
    private val mutableNewPasswordOwed: MutableStateFlow<Boolean> = MutableStateFlow(false)

    public val newPasswordOwed: StateFlow<Boolean> = mutableNewPasswordOwed.asStateFlow()

    /**
     * ADR-0073 section 2.3 — non-null while the account keys were reset on
     * this device but the new identity is not yet published to the directory
     * and the device list (a step failed, or the attestation is too old to
     * use without a sign-in). The phrase screen then shows the reason and
     * "Try again" instead of the words; [retryFreshPublish] clears it.
     */
    private val mutablePublishOwedReason: MutableStateFlow<PublishOwedReason?> = MutableStateFlow(null)

    public val freshPublishOwed: StateFlow<PublishOwedReason?> = mutablePublishOwedReason.asStateFlow()

    /**
     * UX 15.3 — `true` for the rest of the session in which THIS device reset
     * the account keys: Settings > Devices shows a dismissible note ("the
     * other devices were signed out and removed") and Settings > Passkeys
     * says the passkeys were deleted. In memory only.
     */
    private val mutableResetThisSession: MutableStateFlow<Boolean> = MutableStateFlow(false)

    public val resetThisSession: StateFlow<Boolean> = mutableResetThisSession.asStateFlow()

    /** The Devices note of UX 15.3 was dismissed. */
    public fun dismissResetNote() {
        mutableResetThisSession.value = false
    }

    /** Cold-start restore scope — see [init]. */
    private val restoreScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // Rehydrate OFF the main thread, staying in [AuthState.Loading] until
        // the decision is made. The reads are small but not cheap: the device
        // key is an Android Keystore decrypt and the session token, the
        // AccountIdentity seed and the export key each live in their own
        // `EncryptedSharedPreferences`, whose first open per process builds a
        // Tink keyset behind a Keystore master key. Measured on the emulator
        // this constructor cost ~650 ms of `MainActivity.onCreate` — before
        // `setContent`, so before the first frame could even be composed.
        //
        // The "Session without identity secrets" half state stays
        // unreachable: [rehydrate] still writes the secrets flow BEFORE the
        // state flow, in one coroutine, and nothing observes `Session` until
        // the state flips. `AppRoot` renders its loading screen meanwhile.
        // ADR-0073 - the transport reads this provider on every bearer request.
        SessionTokens.provider = sessionTokenProvider
        restoreScope.launch {
            rehydrate()
            // ADR-0074 - a logout made offline is told to the server now.
            retryOwedLogouts()
        }
        // ADR-0054 S5 - every landed session whose username this device knows
        // binds its login handle (restore, passkey, pairing, another-device
        // confirmation, ...), not only signup and sign-in by name; otherwise
        // an account that never signed in by name could not do so after a
        // logout. The rebinder dedupes per (session, username).
        pushScope.launch {
            combine(state, identitySecrets, ::loginHandleBindTarget).collect { target ->
                if (target != null) loginHandleRebinder.onSessionAvailable(target)
            }
        }
        // A session that lands with no username learns it from the backup
        // or asks for it (`UsernamePrompt.kt`); a username that arrives, a
        // sign-out or another account closes the prompt.
        pushScope.launch {
            combine(state, identitySecrets, guestAccount) { current, secrets, guest ->
                val session = current as? AuthState.Session
                Triple(session?.account?.accountIdB64, session?.account?.username, secrets != null && guest == null)
            }.distinctUntilChanged().collect { (accountIdB64, username, eligible) ->
                if (accountIdB64 == null || !eligible) {
                    usernamePromptController.close()
                } else if (username.isNullOrBlank()) {
                    scheduleUsernamePrompt()
                } else {
                    usernamePromptController.close()
                }
            }
        }
        // ADR-0054 S3 - the anonymous-token pool draws its batches WITH this
        // session (the tokens it hands out carry nothing about the account).
        // Keyed on the account, so a switch never reuses another account's
        // tokens. S5: each account's pool persists under noBackupFilesDir
        // between launches and across a logout (account data, 2026-10-01);
        // the forget-device wipe removes that account's only.
        // ADR-0078 section 10 - the links this device mints are listed and
        // revoked from its own records (the ledgers name no owner).
        me.lakko.app.contacts.OwnLinkStores.install(applicationContext)
        me.lakko.app.anon.AnonTokens.installStore(
            me.lakko.app.anon.FileAnonTokenStore.under(applicationContext.noBackupFilesDir),
        )
        me.lakko.app.anon.AnonTokens.installSession {
            identitySecrets.value?.let {
                me.lakko.app.anon.AnonSession(
                    accountKey = base64Encode(it.accountId),
                    bearer = it.sessionToken,
                )
            }
        }
        // ADR-0065 section 6 - the blob delete keys derive from the ACCOUNT
        // identity seed the session holds.
        // ADR-0065 / ADR-0074 - from the account's LINEAGE seed (the one the
        // DeviceGroup id derives from), so a key rotation does not orphan the
        // files uploaded before it.
        me.lakko.app.storage.AccountBlobDeleteKeys.install {
            identitySecrets.value?.let { secrets ->
                me.lakko.app.devices.DeviceGroupLifecycle.lineageSeed(
                    applicationContext,
                    base64Encode(secrets.accountId),
                    secrets.accountIdentitySeed,
                )
            }
        }
        // ADR-0092 section 4 - the channel-poll credential: one per account
        // and period, from the LINEAGE seed, asked of auth with the session.
        me.lakko.app.channels.ChannelPollCredentials.active = me.lakko.app.channels.ChannelPollCredentials(
            context = applicationContext,
            accountIdB64 = { identitySecrets.value?.let { base64Encode(it.accountId) } },
            bearer = { identitySecrets.value?.sessionToken },
            // The credential secret takes the 32-byte Ed25519 seed of the
            // lineage identity (what web and iOS pass), not the 64-byte
            // phrase seed the identity is built from.
            lineageSeed = {
                identitySecrets.value?.let { secrets ->
                    me.lakko.app.devices.DeviceGroupLifecycle.lineageSeed(
                        applicationContext,
                        base64Encode(secrets.accountId),
                        secrets.accountIdentitySeed,
                    )
                }?.let { seed ->
                    try {
                        uniffi.lakko_ffi_uniffi.Identity.fromSeed(seed).use { it.ed25519Seed() }
                    } finally {
                        seed.fill(0)
                    }
                }
            },
        )
        // ADR-0078 section 8 - the pool refills on its own schedule from the
        // moment a session is bound, never because something was spent.
        pushScope.launch {
            identitySecrets.collect { secrets ->
                if (secrets != null) me.lakko.app.anon.AnonTokens.sessionBound()
            }
        }
    }

    /**
     * Inspect persisted state and land the initial [AuthState] — silently
     * restoring the full session when everything it needs is on disk.
     *
     * The rule and its trade-off live on [decideSessionRestore]; in short:
     *
     *   * No `SessionStore` record → fresh device, [AuthState.Anon].
     *   * Record present but the device key, an unexpired session token or
     *     the AccountIdentity (phrase) seed is missing / undecryptable →
     *     [AuthState.Anon] with `cachedUsername` so the Login form pre-fills.
     *   * All present → [AuthState.Session] WITH [identitySecrets] populated,
     *     so the chat bootstrap (and its KeyPackage republish) runs exactly as
     *     after a password login.
     *
     * Before this, a restore returned `Session` with no secrets, which locked
     * the user out after every process restart while claiming they were
     * signed in.
     */
    private suspend fun rehydrate() {
        // ADR-0074 - a device that was mid-"Was it you?" comes back to it.
        // The staged wipe left no session, so the decision below lands Anon
        // underneath; the app root draws the recall screen over it.
        restoreRecallAtLaunch()
        val nowMs = System.currentTimeMillis()
        val decision = decideSessionRestore(
            source = productionRestoreSource(),
            nowMs = nowMs,
            log = { message, cause -> Log.w("lakko-auth", message, cause) },
        )
        // A guest account (`GuestAccount.kt`) is never left as a cached,
        // signed-out account, and never outlives its day: nobody knows its
        // password, so a guest that cannot be restored, or is too old, leaves
        // the device here, before any state lands.
        if (settleGuestBeforeRestore(decision, nowMs)) return
        when (decision) {
            SessionRestoreDecision.NoAccount -> {
                landedState = AuthState.Anon()
            }
            is SessionRestoreDecision.SignedOut -> {
                landedState = AuthState.Anon(cachedUsername = decision.cachedUsername)
                // ADR-0099 - a suspended account on a device without its
                // chats: the suspended screen alone, after a restart too.
                val marker = try {
                    sessionStore.load()
                } catch (_: Exception) {
                    null
                }
                marker?.accountIdB64?.let(::storedSuspension)?.let { record ->
                    suspensionController.enter(record, canRead = false)
                }
            }
            is SessionRestoreDecision.Restored -> {
                // ADR-0073 section 3.3 - the restore refreshes the access token
                // instead of reusing the persisted one: the provider is
                // installed with the persisted pair and asked for a fresh
                // token before the landing's first request. Offline, the app
                // opens on local data and every server call fails as it did.
                // A refresh refused as superseded lands the signed-out screen
                // through the provider's refusal hook, below.
                val accountIdB64 = decision.account.accountIdB64
                // A guest account (`GuestAccount.kt`) is still a guest after a
                // restart, until the person answers the question. Published
                // before the state, so the app shell is never drawn for it.
                val guest = guestAccountState(guestMarkers, accountIdB64)
                mutableGuest.value = guest?.let {
                    GuestSession(
                        accountIdB64 = accountIdB64,
                        markedAtMs = it.markedAtMs,
                        claimedUsername = it.claimedUsername,
                    )
                }
                // G-56: a device parked for the account's earlier keys comes
                // back to that screen, never to the app. A stored binding the
                // core keeps lands with no request.
                if (parkIfEarlierKeysMissing(decision.account, decision.secrets)) return
                installSessionPair(accountIdB64, decision.secrets.session)
                // Secrets first, then state: an observer that reacts to the
                // Session flip must already find the secrets it needs.
                publishIdentitySecrets(decision.secrets)
                landedState = AuthState.Session(account = decision.account)
                // ADR-0099 - the account was suspended when the app last ran:
                // back in suspended mode before anything talks to a server.
                // The duties below would all be refused; the suspended mode
                // asks the refresh route itself when the app comes to front.
                storedSuspension(accountIdB64)?.let { record ->
                    suspensionController.enter(record, canRead = true)
                    return
                }
                // A backup restore still pending from an earlier landing (a
                // failed fetch, a process killed mid-restore) is tried now.
                retryPendingBackupRestoreInBackground(decision.secrets)
                // ADR-0054 UX section 3 - a push registration that failed
                // (a used-up allowance, no network) is retried silently at the
                // next launch, which is this restore. Never for a guest: a
                // person who was sent a call link is not registered for
                // notifications before deciding to keep the account.
                if (guest == null) subscribePushBestEffort("restore")
                // ADR-0073 section 4.2 - the same read-before-write check a
                // password login runs (does the directory still serve OUR
                // keys, at OUR generation?), re-publishing only when the
                // directory is missing the bundle or serves our keys without
                // a valid X25519 binding (a row from before discovery
                // required one, which no client seals to); stale keys land the
                // signed-out screen and never an upload. Preceded by the
                // refresh, so a reset the server already knows about is
                // learned from the refresh refusal first. Not while a reset's
                // publish is owed on THIS device: the directory then still
                // serves the old key, and the owed retry is what publishes.
                refreshThenCheckPublishedIdentityInBackground(
                    accountIdB64 = accountIdB64,
                    accountIdBytes = decision.secrets.accountId,
                    accountIdentitySeed = decision.secrets.accountIdentitySeed,
                )
            }
        }
    }

    /**
     * The guest half of the launch ([settleGuestAtRestore]): `true` when the
     * account this device knows was a guest that could not go on (its session
     * cannot be restored, or it is past its lifetime) and has been removed,
     * with the launch landed signed out.
     *
     * Nothing has been bootstrapped at this point, so the wipe is the plain
     * [me.lakko.app.account.AccountLocalWipe] with no runtime to stop first;
     * its session-record step drops the cached-account record, so the device
     * lands with no cached username.
     */
    private suspend fun settleGuestBeforeRestore(decision: SessionRestoreDecision, nowMs: Long): Boolean {
        val restored = decision as? SessionRestoreDecision.Restored
        val accountIdB64 = when (decision) {
            SessionRestoreDecision.NoAccount -> null
            is SessionRestoreDecision.SignedOut -> try {
                sessionStore.load()?.accountIdB64
            } catch (cause: Exception) {
                Log.w("lakko-auth", "session marker not readable", cause)
                null
            }
            is SessionRestoreDecision.Restored -> decision.account.accountIdB64
        } ?: return false
        val guest = guestAccountState(guestMarkers, accountIdB64) ?: return false
        // ADR-0073 - the persisted access token is short-lived: the provider
        // is given the persisted pair so the deletes go out with a refreshed
        // one. Cleared again by the wipe below.
        restored?.let { installSessionPair(accountIdB64, it.secrets.session) }
        val sessionToken: suspend () -> String? = {
            if (restored == null) null else sessionTokenProvider.current() ?: restored.secrets.sessionToken
        }
        return settleGuestAtRestore(
            ports = object : GuestRestorePorts {
                override suspend fun releaseLoginHandle() = releaseGuestLoginHandle(sessionToken())

                override suspend fun deleteAtAuth() = deleteGuestAtAuth(accountIdB64, sessionToken())

                override suspend fun deleteAtDirectory() = deleteGuestAtDirectory(sessionToken())

                override fun wipeDevice() {
                    restored?.secrets?.let { secrets ->
                        secrets.exportKey.fill(0)
                        secrets.accountIdentitySeed.fill(0)
                    }
                    me.lakko.app.account.AccountLocalWipe.wipeAccountLocalData(applicationContext, accountIdB64)
                    // Whatever account it names: this device is signed in to
                    // nothing (the wipe's own step already dropped a record
                    // naming this account).
                    sessionStore.clear()
                    sessionTokenProvider.clear()
                    freshAuth.clear()
                    mutableGuest.value = null
                }

                override fun landSignedOut() {
                    landedState = AuthState.Anon()
                }

                override fun log(message: String, cause: Throwable?) {
                    Log.w("lakko-auth", message, cause)
                }
            },
            guest = guest,
            restorable = restored != null,
            nowMs = nowMs,
        )
    }

    /** `DELETE /auth/login-handle` with a guest's session token: the handle a
     *  half-finished `Create account` bound. Free for an account younger
     *  than a day, which a guest on a device always is. */
    private suspend fun releaseGuestLoginHandle(sessionToken: String?) {
        val token = sessionToken ?: throw IllegalStateException("no session token to release the guest login handle with")
        loginHandleBinder.unbind(token)
    }

    /** `DELETE /account` on the auth service with a guest's session token. An
     *  account with no login handle and no passkey (a guest; a half-claimed
     *  handle is released first, [guestDeletePlan]) is deleted on its session
     *  alone. A fresh-auth proof still held from the guest signup is sent
     *  along, for the unexpected case that the server asks for one. */
    private suspend fun deleteGuestAtAuth(accountIdB64: String, sessionToken: String?) {
        val token = sessionToken ?: throw IllegalStateException("no session token to delete the guest account with")
        val grant = freshAuth.live(accountIdB64, System.currentTimeMillis())?.grant
        WebauthnClient().use { client ->
            client.setSessionToken(token)
            client.deleteAccount(grant)
        }
    }

    /** The directory's delete-account with a guest's session token: the
     *  identity bundle, the KeyPackage, any username an unfinished Create
     *  account took. */
    private suspend fun deleteGuestAtDirectory(sessionToken: String?) {
        val token = sessionToken ?: throw IllegalStateException("no session token to delete the guest account with")
        discoveryClientFactory().use { client ->
            client.setSessionToken(token)
            client.deleteAccount()
        }
    }

    /** The server deletes and the device wipe of the live guest session. */
    private fun guestDiscardPorts(accountIdB64: String, forgetThisDevice: () -> Unit): GuestDiscardPorts {
        val sessionToken: suspend () -> String? = {
            sessionTokenProvider.current() ?: mutableIdentitySecrets.value?.sessionToken
        }
        // Captured while the guest is the signed-in account. The wipe below
        // forgets whichever account is signed in when it runs, so it runs
        // only if that is still this guest.
        val bound = accountBinding.capture()
        return object : GuestDiscardPorts {
            override suspend fun releaseLoginHandle() = releaseGuestLoginHandle(sessionToken())

            override suspend fun deleteAtAuth() = deleteGuestAtAuth(accountIdB64, sessionToken())

            override suspend fun deleteAtDirectory() = deleteGuestAtDirectory(sessionToken())

            override fun forgetDevice() {
                if (!bound.isCurrent) {
                    Log.w("lakko-auth", "guest account deleted; the device is no longer signed in to it")
                    return
                }
                forgetThisDevice()
            }

            override fun log(message: String, cause: Throwable?) {
                Log.w("lakko-auth", message, cause)
            }
        }
    }

    /** The on-device stores the cold-start decision reads. */
    private fun productionRestoreSource(): SessionRestoreSource = object : SessionRestoreSource {
        override fun loadMarker(): PersistedSession? = sessionStore.load()

        override fun hasDeviceKey(accountIdB64: String): Boolean {
            // Only the existence signal matters; wipe the bytes immediately.
            val keyBytes = deviceKeyStore.getDeviceKey(applicationContext, accountIdB64)
                ?: return false
            keyBytes.fill(0)
            return true
        }

        override fun loadSessionPair(accountIdB64: String): SessionPair? =
            SessionTokenStore.getSessionPair(applicationContext, accountIdB64)

        override fun loadAccountIdentitySeed(accountIdB64: String): ByteArray? =
            AccountIdentitySeedStore.getAccountIdentitySeed(applicationContext, accountIdB64)

        override fun loadExportKey(accountIdB64: String): ByteArray? =
            ExportKeyStore.getExportKey(applicationContext, accountIdB64)

        override fun discardSessionToken(accountIdB64: String) {
            SessionTokenStore.deleteSessionToken(applicationContext, accountIdB64)
        }
    }

    /**
     * Install freshly-authenticated [secrets] as the live session AND persist
     * the bearer token so the next cold start can restore it
     * ([decideSessionRestore]). Every landing path that populates
     * [identitySecrets] goes through here, so no path can land a session that
     * a relaunch would silently lose.
     *
     * The persist is best-effort in the fail-closed direction: if it fails the
     * live session is unaffected and the next launch simply lands signed out.
     */
    private fun installIdentitySecrets(
        accountIdB64: String,
        secrets: IdentitySecrets,
        /** `false` on the routes that ran the backup restore themselves; every
         *  other landing makes one attempt at a restore still pending. */
        retryBackupRestore: Boolean = true,
        /** The sign-in route's wipe mark: the session record is not
         *  persisted for an account wiped after the route began
         *  ([SignInKeyWrites]). */
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark? = null,
    ) {
        persistSessionPairBestEffort(accountIdB64, secrets.session, wipes)
        installSessionPair(accountIdB64, secrets.session)
        publishIdentitySecrets(secrets)
        if (retryBackupRestore) retryPendingBackupRestoreInBackground(secrets)
    }

    // -----------------------------------------------------------------
    // G-56 (ADR-0074, "Joining after a rotation: the device waits for the
    // earlier keys"; UX section 8a): the gate before a session lands.
    // -----------------------------------------------------------------

    private val ownConversationKeyStore: OwnConversationKeyStore by lazy {
        OwnConversationKeyStore.onDevice(applicationContext)
    }

    /** A landing parked in [AuthState.NeedsEarlierKeys]: what it lands with
     *  once the earlier keys are here. The seed and export key are owned. */
    private class ParkedEarlierKeys(
        val account: SessionAccount,
        val secrets: IdentitySecrets,
    )

    private val parkedEarlierKeys: AtomicReference<ParkedEarlierKeys?> = AtomicReference(null)

    /** One landing at a time while parked: the look and a completion. */
    private val parkedLanding: ParkedLandingGuard = ParkedLandingGuard()

    /** Whether [accountIdB64] is the landed session now. */
    private fun landedAs(accountIdB64: String?): Boolean {
        val state = mutableState.value
        return state is AuthState.Session && state.account.accountIdB64 == accountIdB64
    }

    /** A completion of the parked context still has something to land: the
     *  account it was started for has not landed meanwhile (the device's own
     *  look clears the parked context when it lands). */
    private fun completionStillPending(): Boolean {
        val state = mutableState.value
        val pending = pendingRecovery.get()
        if (state !is AuthState.Session) return true
        return pending != null && pending.accountIdB64 != state.account.accountIdB64
    }

    /** The gate's reads and calls for [accountIdB64] whose current seed is
     *  [seed] (read through [SessionSecretWipe], never kept). */
    private fun earlierKeysGatePorts(
        accountIdB64: String,
        accountId: ByteArray,
        seed: ByteArray,
        sessionToken: String?,
    ): EarlierKeysGatePorts = object : EarlierKeysGatePorts {
        override fun boundKey(): ByteArray? = try {
            val deviceSeed = DeviceIdentityStore.getDeviceIdentitySeed(applicationContext, accountIdB64)
            if (deviceSeed == null) {
                null
            } else {
                try {
                    DeviceIdentityStore.getDeviceBinding(applicationContext, accountIdB64)?.let { binding ->
                        Identity.fromSeedWithBinding(deviceSeed, binding).use { it.accountPublicKey() }
                    }
                } finally {
                    deviceSeed.fill(0)
                }
            }
        } catch (_: Throwable) {
            null
        }

        override fun currentKey(): ByteArray =
            SessionSecretWipe.use(seed) { Identity.fromSeed(it).use { identity -> identity.signaturePublicKey() } }

        override fun predecessorKeys(): List<ByteArray> {
            val rows = try {
                ownPredecessorStore.load(accountIdB64)
            } catch (_: Throwable) {
                emptyList()
            }
            return try {
                rows.map { it.signaturePubkey.copyOf() }
            } finally {
                rows.forEach { it.zero() }
            }
        }

        override fun holdsConversations(): Boolean = try {
            me.lakko.app.chat.KnownGroupsStore(applicationContext).load(accountIdB64).isNotEmpty()
        } catch (_: Throwable) {
            false
        }

        override fun verdict(
            boundKey: ByteArray?,
            currentKey: ByteArray,
            predecessorKeys: List<ByteArray>,
            link: uniffi.lakko_ffi_uniffi.FfiOwnLink,
            holdsConversations: Boolean,
        ): uniffi.lakko_ffi_uniffi.FfiBindingVerdict =
            uniffi.lakko_ffi_uniffi.ownBindingVerdict(boundKey, currentKey, predecessorKeys, link, holdsConversations)

        override fun recordedLink(): uniffi.lakko_ffi_uniffi.FfiOwnLink = try {
            linkOfRecord(ownConversationKeyStore.load(accountIdB64))
        } catch (_: Throwable) {
            uniffi.lakko_ffi_uniffi.FfiOwnLink.Absent
        }

        override suspend fun readLink(): uniffi.lakko_ffi_uniffi.FfiOwnLink = try {
            discoveryClientFactory().use { discovery ->
                discovery.setSessionToken(sessionToken)
                val bundle = discovery.identityFetch(accountId)
                if (bundle == null) {
                    uniffi.lakko_ffi_uniffi.FfiOwnLink.Absent
                } else {
                    ownLinkOf(bundle.conversation_link, currentKey(), { link, current -> uniffi.lakko_ffi_uniffi.ownConversationKey(link, current) })
                }
            }
        } catch (cause: kotlinx.coroutines.CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "G-56: own identity bundle not read (${cause.javaClass.simpleName})")
            uniffi.lakko_ffi_uniffi.FfiOwnLink.Unknown
        }

        override fun recordLink(link: uniffi.lakko_ffi_uniffi.FfiOwnLink) {
            val record = recordOfLink(link, System.currentTimeMillis()) ?: return
            if (!ownConversationKeyStore.save(accountIdB64, record)) {
                Log.w("lakko-auth", "G-56: own conversation key record not stored")
            }
        }
    }

    /**
     * The G-56 gate, run before a non-exempt landing installs its secrets
     * (contract section 2.2). `true` when the device was parked in
     * [AuthState.NeedsEarlierKeys] instead: the caller stops, and [secrets]
     * (its seed and export key) now belong to the parked landing. [prefetched]
     * is the link answer the route already read with its seed check.
     */
    private suspend fun parkIfEarlierKeysMissing(
        account: SessionAccount,
        secrets: IdentitySecrets,
        prefetched: uniffi.lakko_ffi_uniffi.FfiOwnLink? = null,
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark? = null,
    ): Boolean {
        val accountIdB64 = account.accountIdB64
        // The record below is this account's write: its stores are open from
        // here (the route has passed its checks).
        openStoresFor(accountIdB64)
        val decision = runEarlierKeysGate(
            earlierKeysGatePorts(accountIdB64, secrets.accountId, secrets.accountIdentitySeed, secrets.sessionToken),
            prefetched,
        )
        if (decision is EarlierKeysDecision.Land) return false
        Log.w("lakko-auth", "G-56: the account's earlier keys are not on this device; parked")
        parkForEarlierKeys(account, secrets, wipes)
        return true
    }

    /** Park [secrets] for [account]: the pair and the session record are
     *  persisted (a relaunch returns here), the app shell does not start. */
    private fun parkForEarlierKeys(
        account: SessionAccount,
        secrets: IdentitySecrets,
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark?,
    ) {
        val accountIdB64 = account.accountIdB64
        persistSessionPairBestEffort(accountIdB64, secrets.session, wipes)
        try {
            val record = PersistedSession(accountIdB64 = accountIdB64, username = account.username)
            if (wipes == null) {
                sessionStore.save(record)
            } else {
                SignInKeyWrites.ifNotWiped(wipes, accountIdB64) { sessionStore.save(record) }
            }
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "session record (parked) not saved", cause)
        }
        // "Another device" and "I have none of these" on the parked screen
        // run the restore prompt's flows, which read this.
        pendingRecovery.getAndSet(
            PendingRecovery(
                accountIdBytes = secrets.accountId.copyOf(),
                accountIdB64 = accountIdB64,
                exportKey = secrets.exportKey.copyOf(),
                session = secrets.session,
                username = account.username,
            ),
        )?.exportKey?.fill(0)
        parkedEarlierKeys.getAndSet(ParkedEarlierKeys(account, secrets))?.let { old ->
            if (old.secrets.accountIdentitySeed !== secrets.accountIdentitySeed) {
                SessionSecretWipe.wipe(old.secrets.exportKey, old.secrets.accountIdentitySeed)
            }
        }
        installParkedSessionPair(accountIdB64, secrets.session)
        landedState = AuthState.NeedsEarlierKeys(account)
    }

    /** [installSessionPair] for a parked landing: refreshed pairs are
     *  persisted and kept with the parked context. */
    private fun installParkedSessionPair(accountIdB64: String, pair: SessionPair) {
        logoutOwedStore.clear(accountIdB64)
        sessionTokenProvider.install(
            pair = pair,
            persist = { refreshed ->
                persistSessionPairBestEffort(accountIdB64, refreshed)
                parkedEarlierKeys.get()?.let { parked ->
                    if (parked.account.accountIdB64 == accountIdB64) {
                        parkedEarlierKeys.compareAndSet(
                            parked,
                            ParkedEarlierKeys(parked.account, parked.secrets.copy(session = refreshed)),
                        )
                    }
                }
                pendingRecovery.get()?.let { pending ->
                    if (pending.accountIdB64 == accountIdB64) {
                        pendingRecovery.compareAndSet(pending, pending.copy(session = refreshed))
                    }
                }
            },
            onRefusal = { refusal ->
                when (refusal) {
                    SessionRefusal.KeysReset -> onKeysSuperseded(accountIdB64)
                    SessionRefusal.DeviceRevoked -> onDeviceRevoked(accountIdB64)
                    SessionRefusal.RefreshInvalid, SessionRefusal.Unauthorized -> onRefreshInvalid(accountIdB64)
                }
            },
        )
    }

    /** Keep what a landing-time read of the own bundle says of the link. */
    private fun recordOwnLinkBestEffort(accountIdB64: String, linkB64: String?, currentKey: ByteArray) {
        try {
            val link = ownLinkOf(linkB64, currentKey, { link, current -> uniffi.lakko_ffi_uniffi.ownConversationKey(link, current) })
            recordOfLink(link, System.currentTimeMillis())?.let { ownConversationKeyStore.save(accountIdB64, it) }
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "G-56: own conversation link not recorded (${cause.javaClass.simpleName})")
        }
    }

    /** Drop the parked G-56 landing, wiping its secrets. */
    private fun clearParkedEarlierKeys() {
        parkedEarlierKeys.getAndSet(null)?.let { SessionSecretWipe.wipe(it.secrets.exportKey, it.secrets.accountIdentitySeed) }
    }

    /**
     * One look for the earlier keys while parked (contract section 4.2): the
     * backup opened with the phrase this device holds, then a fresh read of
     * the own link. Lands the parked session when the gate now allows it. The
     * parked screen calls it at entry (every start lands there) and every
     * [EARLIER_KEYS_RETRY_MS] while it is in the foreground. Never throws
     * (cancellation aside); a failed look is not shown.
     */
    public suspend fun lookForEarlierKeysNow() {
        parkedLanding.runIfParked(
            { parkedEarlierKeys.get() != null && mutableState.value is AuthState.NeedsEarlierKeys },
        ) { lookForEarlierKeysLocked() }
    }

    private suspend fun lookForEarlierKeysLocked() {
        val parked = parkedEarlierKeys.get() ?: return
        val accountIdB64 = parked.account.accountIdB64
        val bound = accountBinding.capture()
        val token = try {
            sessionTokenProvider.current()
        } catch (cause: kotlinx.coroutines.CancellationException) {
            throw cause
        } catch (_: Throwable) {
            null
        } ?: parked.secrets.sessionToken
        val mayLand = lookForEarlierKeys(
            fetchBackupPredecessors = {
                val phrase = me.lakko.app.backup.PhraseStore.getPhrase(applicationContext, accountIdB64)
                if (phrase != null) {
                    try {
                        val stored = me.lakko.app.backup.fetchOwnPredecessorsOnly(
                            backupRestorePorts(token, parked.secrets.accountId.copyOf(), accountIdB64, phrase),
                        )
                        Log.i("lakko-auth", "G-56: backup looked at for the earlier keys (stored: $stored)")
                    } finally {
                        phrase.fill(0)
                    }
                }
            },
            ports = earlierKeysGatePorts(accountIdB64, parked.secrets.accountId, parked.secrets.accountIdentitySeed, token),
        )
        if (!mayLand || !bound.isCurrent) return
        val latest = parkedEarlierKeys.get() ?: return
        if (latest.account.accountIdB64 != accountIdB64 || !parkedEarlierKeys.compareAndSet(latest, null)) return
        landParkedEarlierKeys(latest)
    }

    /** The landing a parked device was waiting for. */
    private fun landParkedEarlierKeys(parked: ParkedEarlierKeys) {
        val accountIdB64 = parked.account.accountIdB64
        Log.i("lakko-auth", "G-56: the account's earlier keys are here; landing")
        installIdentitySecrets(accountIdB64, parked.secrets)
        pendingRecovery.getAndSet(null)?.exportKey?.fill(0)
        mutableRestoreNotice.value = null
        landedState = AuthState.Session(parked.account)
        if (mutableGuest.value == null) subscribePushBestEffort("earlier-keys")
        refreshThenCheckPublishedIdentityInBackground(
            accountIdB64 = accountIdB64,
            accountIdBytes = parked.secrets.accountId,
            accountIdentitySeed = parked.secrets.accountIdentitySeed,
        )
    }

    /**
     * Defence in depth (contract section 2.2): the chat layer refused to mint
     * ([EarlierKeysMissing]) for a session that landed: nothing was bound or
     * published. The session root maps it to the parked state: the live
     * secrets move to the parked landing and the app shell goes away.
     */
    public fun parkAfterChatRefusal(accountIdB64: String) {
        val state = mutableState.value as? AuthState.Session ?: return
        if (state.account.accountIdB64 != accountIdB64) return
        val live = mutableIdentitySecrets.value ?: return
        if (base64Encode(live.accountId) != accountIdB64) return
        Log.w("lakko-auth", "G-56: the chat layer refused to mint; parked")
        val kept = live.copy(
            exportKey = live.exportKey.copyOf(),
            accountIdentitySeed = SessionSecretWipe.use(live.accountIdentitySeed) { it.copyOf() },
        )
        clearIdentitySecrets()
        parkForEarlierKeys(state.account, kept, wipes = null)
    }

    /** Persist [pair] where the session token always was; a failed write
     *  only means the next launch lands signed out (fail closed). With the
     *  sign-in route's wipe mark [wipes], not written when the account was
     *  wiped after the route began ([SignInKeyWrites]). */
    private fun persistSessionPairBestEffort(
        accountIdB64: String,
        pair: SessionPair,
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark? = null,
    ) {
        try {
            if (wipes == null) {
                SessionTokenStore.putSessionPair(applicationContext, accountIdB64, pair)
            } else {
                SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                    SessionTokenStore.putSessionPair(applicationContext, accountIdB64, pair)
                }
            }
        } catch (cause: Throwable) {
            Log.w(
                "lakko-auth",
                "session-pair persist failed; the next launch will require sign-in",
                cause,
            )
        }
    }

    /**
     * ADR-0073 section 3.3 — hand [pair] to the token provider as the session
     * of [accountIdB64]: every refreshed pair is persisted under the same
     * account, and a refresh refused as `key-generation-superseded` lands the
     * signed-out screen ([onKeysSuperseded]); `refresh-invalid` lands the
     * sign-in screen with nothing wiped ([onRefreshInvalid]).
     */
    private fun installSessionPair(accountIdB64: String, pair: SessionPair) {
        // ADR-0074 - a logout of an EARLIER session of this account that the
        // server was not told about must not be replayed now: its floor
        // would refuse the session that is landing.
        logoutOwedStore.clear(accountIdB64)
        sessionTokenProvider.install(
            pair = pair,
            persist = { refreshed ->
                persistSessionPairBestEffort(accountIdB64, refreshed)
                // The live secrets carry the pair too (the anonymous-token
                // session, the per-screen closures read it).
                mutableIdentitySecrets.value?.let { live ->
                    if (base64Encode(live.accountId) == accountIdB64) {
                        mutableIdentitySecrets.value = live.copy(session = refreshed)
                    }
                }
            },
            onRefusal = { refusal ->
                when (refusal) {
                    SessionRefusal.KeysReset -> onKeysSuperseded(accountIdB64)
                    SessionRefusal.DeviceRevoked -> onDeviceRevoked(accountIdB64)
                    SessionRefusal.RefreshInvalid, SessionRefusal.Unauthorized -> onRefreshInvalid(accountIdB64)
                }
            },
            onSuspended = { credentials -> onProviderSuspended(accountIdB64, credentials) },
            onResumed = { _ -> onProviderResumed(accountIdB64) },
        )
    }

    /**
     * A pair for a session that has not landed yet (a device without the
     * account's keys, parked in [AuthState.NeedsRecoveryPhrase]): the provider
     * serves and refreshes it in memory; nothing is persisted until the
     * session lands.
     */
    private fun installPendingSessionPair(accountIdB64: String, pair: SessionPair) {
        logoutOwedStore.clear(accountIdB64)
        sessionTokenProvider.install(
            pair = pair,
            persist = { refreshed ->
                pendingRecovery.get()?.let { pending ->
                    if (pending.accountIdB64 == accountIdB64) {
                        pendingRecovery.compareAndSet(pending, pending.copy(session = refreshed))
                    }
                }
            },
            onRefusal = { refusal ->
                when (refusal) {
                    SessionRefusal.KeysReset -> onKeysSuperseded(accountIdB64)
                    SessionRefusal.DeviceRevoked -> onDeviceRevoked(accountIdB64)
                    SessionRefusal.RefreshInvalid, SessionRefusal.Unauthorized -> onRefreshInvalid(accountIdB64)
                }
            },
            onSuspended = { credentials -> onProviderSuspended(accountIdB64, credentials) },
            onResumed = { _ -> onProviderResumed(accountIdB64) },
        )
    }

    /** The person signed in on this device just now (a password, a passkey,
     *  an authenticator code, three words, the recovery phrase): what confirms
     *  a weeks-old reset may still be published ([attestationAgeAt]). */
    private fun markSignedInNow(accountIdB64: String) {
        signedInAtMs[accountIdB64] = System.currentTimeMillis()
    }

    /**
     * The one place a live session's secrets are published. Binds the
     * per-account contact list ([me.lakko.app.contacts.AcceptedContactsStore])
     * to the landing account FIRST, so an observer of [identitySecrets] never
     * reads another account's contacts; [clearIdentitySecrets] unbinds it.
     */
    private fun publishIdentitySecrets(secrets: IdentitySecrets) {
        val accountIdB64 = base64Encode(secrets.accountId)
        rebindAccount(accountIdB64)
        me.lakko.app.contacts.AcceptedContactsStore.bind(secrets.accountId)
        // Before the secrets (and so before the state flip): a phrase that is
        // still owed must be up by the time the session renders.
        restoreOwedPhrase(accountIdB64)
        restoreKeysRotatedNotice(accountIdB64)
        mutableIdentitySecrets.value = secrets
        settleOwedPublish(accountIdB64, secrets.accountId, secrets.accountIdentitySeed)
        settleOwedContinuity(accountIdB64, secrets.accountId, secrets.accountIdentitySeed)
        runSessionDuties(secrets)
        // ADR-0075 - how the account is protected, and what happened to it
        // elsewhere, read at every landing.
        mutableProtectStepOwed.value = protectionStore.protectStepOwed(accountIdB64)
        mutableRecoveryEmail.value = null
        mutableAccountFactors.value = null
        mutableSealView.value = sealStateStore.view(accountIdB64)
        pushScope.launchBound(accountBinding) { refreshAccountProtection(accountIdB64) }
        // ADR-0074 section 3.3 - a pending key rotation whose key the
        // directory already serves is adopted at the landing.
        pushScope.launchBound(accountBinding) {
            try {
                checkPendingRotations()
            } catch (cause: Throwable) {
                if (cause is kotlinx.coroutines.CancellationException) throw cause
                Log.w("lakko-auth", "pending key rotation not checked: ${cause.javaClass.simpleName}")
            }
        }
    }

    // -----------------------------------------------------------------
    // ADR-0074: the session names this device; auth records the account key
    // -----------------------------------------------------------------

    /** What a landing sends as `device_id_b64` when it expects to land
     *  [candidateAccountIdB64]; `null` (send nothing, bind afterwards) when
     *  the account is not known before the request. */
    private fun landingDeviceId(
        candidateAccountIdB64: String?,
        /** The sign-in route's wipe mark: no device seed is minted for an
         *  account wiped after the route began ([SignInKeyWrites]). */
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark? = null,
    ): ByteArray? =
        when (
            val landing = landingDeviceFor(candidateAccountIdB64) {
                if (wipes == null) deviceIds.deviceIdFor(it) else deviceIds.deviceIdFor(it, wipes)
            }
        ) {
            is LandingDevice.Named -> landing.deviceId
            LandingDevice.BindAfter -> null
        }

    /** The account a sign-in by [typedUsername] is expected to land: the
     *  one this device holds a session record for under that name. */
    private fun candidateAccount(typedUsername: String): String? =
        candidateAccountForName(typedUsername, sessionStore.load())

    /**
     * The pair to install for a session that just landed as [accountIdB64]:
     * [pair] itself when it already names this device, else the pair
     * `bind-device` returns (the unbound one is dropped). A bind that cannot
     * be made now (offline, a limit) leaves the session unbound and
     * [runSessionDuties] tries again; nothing here fails a sign-in for that.
     *
     * A session that names ANOTHER device id cannot be used by this device
     * (it cannot publish its KeyPackage and cannot be re-bound): it is ended
     * at the server, the stale session record that caused the wrong guess
     * is dropped, and the sign-in is refused so the next one lands cleanly.
     */
    private suspend fun boundSession(
        accountIdB64: String,
        pair: SessionPair,
        /** The sign-in route's wipe mark ([landingDeviceId]). */
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark? = null,
    ): SessionPair {
        val deviceId = (if (wipes == null) deviceIds.deviceIdFor(accountIdB64) else deviceIds.deviceIdFor(accountIdB64, wipes))
            ?: return pair
        return when (deviceBindingActionFor(pair.accessToken, deviceId)) {
            DeviceBindingAction.Bound, DeviceBindingAction.Unknown -> pair
            DeviceBindingAction.Bind -> when (val outcome = bindDevice(pair, deviceId)) {
                is BindDeviceOutcome.Bound -> outcome.pair
                BindDeviceOutcome.AlreadyBoundElsewhere -> refuseForeignLanding(accountIdB64, pair)
                BindDeviceOutcome.Revoked, BindDeviceOutcome.Superseded -> pair
                is BindDeviceOutcome.Retry -> {
                    Log.w("lakko-auth", "the session is not bound to this device yet: ${outcome.cause.javaClass.simpleName}")
                    pair
                }
            }
            DeviceBindingAction.Foreign -> refuseForeignLanding(accountIdB64, pair)
        }
    }

    private suspend fun bindDevice(pair: SessionPair, deviceId: ByteArray): BindDeviceOutcome {
        var bound: SessionPair? = null
        val error = try {
            bound = authClientFactory().use { it.bindDevice(pair.accessToken, deviceId, pair.refreshToken) }
            null
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (cause: Throwable) {
            cause
        }
        return bindDeviceOutcome(bound, error)
    }

    private suspend fun refuseForeignLanding(accountIdB64: String, pair: SessionPair): Nothing {
        Log.w("lakko-auth", "the landed session names another device id; ending it and asking for a new sign-in")
        try {
            authClientFactory().use { it.sessionLogout(pair.accessToken) }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            // Best effort: the credentials are dropped here either way.
        }
        // The record that named another account under this name is what
        // made the landing send the wrong id; without it the next sign-in
        // binds after its answer.
        if (sessionStore.load()?.accountIdB64 != accountIdB64) sessionStore.clear()
        throw AuthClientArgError(
            "the session names another device id",
            me.lakko.app.l10n.UiText("common.error.session_ended"),
        )
    }

    private suspend fun LoginResult.bound(wipes: me.lakko.app.account.AccountStoreGate.WipeMark): LoginResult =
        copy(session = boundSession(base64Encode(accountId), session, wipes))

    private suspend fun RecoverResult.bound(wipes: me.lakko.app.account.AccountStoreGate.WipeMark): RecoverResult =
        copy(session = boundSession(base64Encode(accountId), session, wipes))

    private suspend fun TotpRecoverResult.bound(wipes: me.lakko.app.account.AccountStoreGate.WipeMark): TotpRecoverResult =
        copy(session = boundSession(base64Encode(accountId), session, wipes))

    /**
     * The duties of a session that is live with the account's keys, run in
     * the background after every landing and every restore:
     *
     *   1. bind the session to this device when it is not (a session
     *      restored from before the bind, or a bind that failed at the
     *      landing);
     *   2. have auth record the account's identity key
     *      (`POST /auth/genesis/attest`), until that succeeded once for the
     *      key this device holds - again after a key reset, for the new key.
     *
     * Best effort: every failure is retried at the next landing.
     */
    private fun runSessionDuties(secrets: IdentitySecrets) {
        val accountIdB64 = base64Encode(secrets.accountId)
        val seed = secrets.accountIdentitySeed.copyOf()
        pushScope.launchBound(accountBinding) {
            try {
                sessionDutyMutex.withLock {
                    bindInstalledSession(accountIdB64)
                    recordIdentityKey(accountIdB64, seed)
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "session duties failed: ${cause.javaClass.simpleName}")
            } finally {
                seed.fill(0)
            }
        }
    }

    /** Whether the live secrets are [accountIdB64]'s. (Not the auth state:
     *  a landing publishes its secrets a moment before the state flips.) */
    private fun secretsAreFor(accountIdB64: String): Boolean =
        mutableIdentitySecrets.value?.let { base64Encode(it.accountId) == accountIdB64 } == true

    private suspend fun bindInstalledSession(accountIdB64: String) {
        if (!secretsAreFor(accountIdB64)) return
        val installed = sessionTokenProvider.peek() ?: return
        val deviceId = deviceIds.deviceIdFor(accountIdB64) ?: return
        when (deviceBindingActionFor(installed.accessToken, deviceId)) {
            DeviceBindingAction.Bound, DeviceBindingAction.Unknown -> return
            DeviceBindingAction.Foreign -> {
                Log.w("lakko-auth", "the installed session names another device id: signing out (nothing wiped)")
                logout()
                return
            }
            DeviceBindingAction.Bind -> Unit
        }
        // A fresh access token first, then the pair it belongs to: the bind
        // wants the bearer and the refresh credential of ONE session.
        sessionTokenProvider.current() ?: return
        val pair = sessionTokenProvider.peek() ?: return
        when (val outcome = bindDevice(pair, deviceId)) {
            is BindDeviceOutcome.Bound -> {
                if (!secretsAreFor(accountIdB64)) return
                sessionTokenProvider.adopt(outcome.pair)
                mutableDeviceBoundRevision.value += 1
            }
            BindDeviceOutcome.AlreadyBoundElsewhere -> {
                Log.w("lakko-auth", "the session is bound to another device id: signing out (nothing wiped)")
                logout()
            }
            BindDeviceOutcome.Revoked -> onDeviceRevoked(accountIdB64)
            BindDeviceOutcome.Superseded -> onKeysSuperseded(accountIdB64)
            is BindDeviceOutcome.Retry ->
                Log.w("lakko-auth", "bind-device not made: ${outcome.cause.javaClass.simpleName}")
        }
    }

    private suspend fun recordIdentityKey(accountIdB64: String, accountIdentitySeed: ByteArray) {
        if (!secretsAreFor(accountIdB64)) return
        val pubkey = Identity.fromSeed(accountIdentitySeed).use { it.signaturePublicKey() }
        val pubkeyB64 = base64Encode(pubkey)
        if (!genesisMintNeeded(genesisRecorded.recordedPubkeyB64(accountIdB64), pubkeyB64)) return
        val token = sessionTokenProvider.current() ?: return
        val error = try {
            // ADR-0099 F3: the key being recorded proves itself for this account.
            val proof = identityProofFor(accountIdentitySeed, base64Decode(accountIdB64))
            authClientFactory().use { it.genesisAttest(token, pubkey, proof) }
            null
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (cause: Throwable) {
            cause
        }
        when (genesisMintOutcome(error)) {
            GenesisMintOutcome.Recorded -> genesisRecorded.markRecorded(accountIdB64, pubkeyB64)
            GenesisMintOutcome.Mismatch ->
                Log.w("lakko-auth", "auth holds another identity key for this account; not recorded")
            GenesisMintOutcome.Retry ->
                Log.w(
                    "lakko-auth",
                    "identity key not recorded at auth yet: " +
                        ((error as? AuthHttpError)?.code ?: error?.javaClass?.simpleName),
                )
        }
    }

    /**
     * Whether auth is known to hold this account's identity key (the mint
     * succeeded once for the key this device holds). Device removal needs
     * it: without a recorded key the server answers `account-key-required`.
     */
    public fun identityKeyRecorded(): Boolean {
        val secrets = mutableIdentitySecrets.value ?: return false
        val accountIdB64 = base64Encode(secrets.accountId)
        val recorded = genesisRecorded.recordedPubkeyB64(accountIdB64) ?: return false
        return try {
            Identity.fromSeed(secrets.accountIdentitySeed).use { base64Encode(it.signaturePublicKey()) } == recorded
        } catch (_: Throwable) {
            false
        }
    }

    /** Run the identity-key mint now (the Devices screen, before a removal
     *  on an account whose key is not recorded yet). */
    public suspend fun ensureIdentityKeyRecorded(): Boolean {
        val secrets = mutableIdentitySecrets.value ?: return false
        val accountIdB64 = base64Encode(secrets.accountId)
        val seed = secrets.accountIdentitySeed.copyOf()
        try {
            sessionDutyMutex.withLock { recordIdentityKey(accountIdB64, seed) }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            // Read back below.
        } finally {
            seed.fill(0)
        }
        return identityKeyRecorded()
    }

    // -----------------------------------------------------------------
    // ADR-0074 section 2: logout tells the server
    // -----------------------------------------------------------------

    /**
     * `POST /auth/session/logout` for the session that just ended on this
     * device, best effort: the pair is put aside durably first (when
     * [keepForRetry]), the call is made in the background, and a call that
     * found no connection is made once more at the next launch
     * ([retryOwedLogouts]). The local sign-out never waits for it.
     */
    private fun tellServerLoggedOut(accountIdB64: String, pair: SessionPair, keepForRetry: Boolean) {
        val owed = LogoutOwed(
            accessToken = pair.accessToken,
            accessExpiresAtMs = pair.accessExpiresAtMs,
            refreshToken = pair.refreshToken,
            refreshExpiresAtMs = pair.refreshExpiresAtMs,
        )
        if (keepForRetry) logoutOwedStore.save(accountIdB64, owed)
        pushScope.launch { attemptServerLogout(accountIdB64, owed, isRetry = !keepForRetry) }
    }

    private suspend fun attemptServerLogout(accountIdB64: String, owed: LogoutOwed, isRetry: Boolean) {
        try {
            authClientFactory().use { client ->
                when (logoutRetryStep(owed, System.currentTimeMillis())) {
                    LogoutRetryStep.Drop -> Unit
                    LogoutRetryStep.Logout -> client.sessionLogout(owed.accessToken)
                    LogoutRetryStep.RefreshThenLogout -> {
                        // ADR-0099 - a suspended account's refresh answers the
                        // restricted session, which opens the logout route.
                        val bearer = try {
                            client.sessionRefresh(owed.refreshToken).accessToken
                        } catch (err: AuthHttpError) {
                            err.suspended?.restrictedToken ?: throw err
                        }
                        client.sessionLogout(bearer)
                    }
                }
            }
            logoutOwedStore.clear(accountIdB64)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "server logout not confirmed: ${cause.javaClass.simpleName}")
            if (!keepLogoutOwed(cause, isRetry)) logoutOwedStore.clear(accountIdB64)
        }
    }

    /** The one retry of a logout made offline, at launch. Never for an
     *  account that is signed in again: the floor a late logout writes
     *  would refuse the session that is live now. */
    private suspend fun retryOwedLogouts() {
        for (accountIdB64 in logoutOwedStore.accounts()) {
            val owed = logoutOwedStore.load(accountIdB64)
            if (owed == null || signedInAccountIdB64() == accountIdB64 ||
                pendingRecovery.get()?.accountIdB64 == accountIdB64
            ) {
                logoutOwedStore.clear(accountIdB64)
                continue
            }
            attemptServerLogout(accountIdB64, owed, isRetry = true)
        }
    }

    /**
     * A phrase generated on this device and never confirmed as saved is
     * shown again at the next session for that account, read back from the
     * phrase store. Not while the publish of a reset is outstanding: a
     * phrase for an identity nobody can find is not a recovery phrase yet
     * ([settleOwedPublish] calls back here once the publish lands). A phrase
     * that is owed but no longer readable cannot be shown and is logged
     * rather than blocking the account.
     */
    private fun restoreOwedPhrase(accountIdB64: String) {
        if (mutableSignupPhrase.value != null) return
        if (!owedStore.phraseShowable(accountIdB64)) return
        // ADR-0075 - new words are shown only to a phrase-protected account.
        if (!showsNewWords(protectionStore.phraseSaved(accountIdB64))) {
            owedStore.clearPhraseOwed(accountIdB64)
            return
        }
        val phrase = DevicePhrase.read(applicationContext, accountIdB64)
        if (phrase == null) {
            Log.w(
                "lakko-auth",
                "a recovery phrase is owed but not readable on this device; it cannot be shown again",
            )
            return
        }
        mutableSignupPhrase.value = phrase
    }

    /** The person has saved the phrase [signupPhrase] showed: drop it from
     *  memory and clear the debt. */
    public fun acknowledgeSignupPhrase() {
        signedInAccountIdB64()?.let { owedStore.clearPhraseOwed(it) }
        mutableSignupPhrase.value = null
    }

    /**
     * ADR-0073 section 2.3 — a reset whose publish did not finish leaves the
     * attestation and the `publish-owed` marker. When a session for that
     * account lands, the device holds the new seed, so the remaining steps
     * are tried again here, in the background, with the SAME attestation.
     * Success clears the marker (and shows the phrase if it was never
     * confirmed); a failure is recorded on [freshPublishOwed] and waits for
     * the next landing or "Try again".
     */
    private fun settleOwedPublish(
        accountIdB64: String,
        accountIdBytes: ByteArray,
        accountIdentitySeed: ByteArray,
    ) {
        if (!owedStore.isPublishOwed(accountIdB64)) return
        val seed = accountIdentitySeed.copyOf()
        val accountId = accountIdBytes.copyOf()
        pushScope.launchBound(accountBinding) {
            try {
                runOwedPublish(accountIdB64, accountId, seed)
            } catch (cause: Throwable) {
                if (cause is kotlinx.coroutines.CancellationException) throw cause
                Log.w(
                    "lakko-auth",
                    "owed publish of the reset keys failed; retried at the next session landing: " +
                        cause.javaClass.simpleName,
                )
            } finally {
                seed.fill(0)
            }
        }
    }

    /**
     * The retry of a reset's publish for [accountIdB64] (ADR-0073 section
     * 2.3 steps 3 and 5): the directory upload with the attestation, then
     * the DeviceGroup re-root, each skipped when its marker says it landed.
     * On success the debt is cleared and a phrase that was never confirmed
     * comes up. Returns normally when nothing is owed any more; throws what
     * the failing step threw (the debt then stays, with its reason on
     * [freshPublishOwed]).
     */
    private suspend fun runOwedPublish(
        accountIdB64: String,
        accountIdBytes: ByteArray,
        accountIdentitySeed: ByteArray,
    ) {
        val owed = keyResetOwedStore.load(accountIdB64)
        if (owed == null) {
            // The marker without the attestation: nothing can be retried, and
            // the old key cannot be published back either. Only a sign-out
            // and a new reset leave this state; log it.
            Log.w("lakko-auth", "publish owed but no reset attestation is stored; the debt cannot be settled here")
            mutablePublishOwedReason.value = PublishOwedReason.Refused(IllegalStateException("no attestation"))
            return
        }
        when (attestationAgeAt(owed.signedAtMs, System.currentTimeMillis(), signedInAtMs[accountIdB64])) {
            AttestationAge.Fresh, AttestationAge.StaleConfirmed -> Unit
            AttestationAge.StaleNeedsSignIn -> {
                mutablePublishOwedReason.value = PublishOwedReason.SignInRequired
                return
            }
        }
        val attestation = owed.attestation
        val verified = verifyResetAttestationLocally(
            attestation = attestation,
            accountIdBytes = accountIdBytes,
            newSignaturePubkey = owed.newSignaturePubkey,
        )
        when (verified) {
            is ResetAttestationVerdict.Unusable -> {
                mutablePublishOwedReason.value = verified.reason
                return
            }
            is ResetAttestationVerdict.Usable -> {
                // The 30-day bound counts from the mint time the attestation
                // carries, not from when this device received it.
                if (verified.signedAtMs != owed.signedAtMs) {
                    keyResetOwedStore.save(accountIdB64, owed.copy(signedAtMs = verified.signedAtMs))
                }
                // ADR-0101 - the continuity window counts from the same
                // instant every peer counts the continuity key from.
                resetContinuityStore.load(accountIdB64)?.let { record ->
                    val expiry = resetContinuityExpiryMs(verified.signedAtMs)
                    if (!record.announced && record.expiresAtMs != expiry) {
                        resetContinuityStore.save(accountIdB64, record.copy(expiresAtMs = expiry))
                    }
                }
            }
        }
        var step = nextKeyResetStep(owed)
        while (step != KeyResetStep.Done) {
            val outcome = when (step) {
                KeyResetStep.DiscoveryPublish -> uploadResetBundle(
                    accountIdBytes = accountIdBytes,
                    accountIdentitySeed = accountIdentitySeed,
                    attestation = attestation,
                    // ADR-0101 section 10: the seal rides the attested
                    // publish; a retry sends the same bytes.
                    resetSeal = owed.resetSeal,
                )
                KeyResetStep.DeviceGroupReset -> reRootDeviceGroup(
                    accountIdBytes = accountIdBytes,
                    accountIdB64 = accountIdB64,
                    accountIdentitySeed = accountIdentitySeed,
                )
                KeyResetStep.Done -> KeyResetStepOutcome.Landed
            }
            when (outcome) {
                KeyResetStepOutcome.Landed, KeyResetStepOutcome.AlreadyLanded -> {
                    keyResetOwedStore.markStep(accountIdB64, step)
                }
                is KeyResetStepOutcome.Retry -> {
                    mutablePublishOwedReason.value = PublishOwedReason.Retryable(outcome.cause, outcome.retryAfterSecs)
                    throw outcome.cause
                }
                is KeyResetStepOutcome.Refused -> {
                    mutablePublishOwedReason.value = PublishOwedReason.Refused(outcome.cause)
                    throw outcome.cause
                }
            }
            step = nextKeyResetStep(keyResetOwedStore.load(accountIdB64) ?: return)
        }
        // The new generation's announcement is numbered above the one the
        // reset was sealed under.
        owed.previousSealSeq?.let { sealStateStore.raiseFloor(accountIdB64, it) }
        keyResetOwedStore.clear(accountIdB64)
        owedStore.clearPublishOwed(accountIdB64)
        mutablePublishOwedReason.value = null
        mutablePublishOwedRevision.value = mutablePublishOwedRevision.value + 1
        if (signedInAccountIdB64() == accountIdB64) restoreOwedPhrase(accountIdB64)
        // ADR-0101: the keys are published, the continuity mailbox is
        // announced. Its failure does not fail the publish (the words are not
        // withheld for it); the next landing retries.
        try {
            announceContinuity(accountIdB64, accountIdBytes, accountIdentitySeed)
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "continuity announcement failed; retried at the next session start: ${cause.javaClass.simpleName}")
        }
        // ADR-0101 section 10: the new keys publish the account's protection
        // again (the current password; the passkeys were deleted and the new
        // phrase is not saved), so its NEXT reset can be sealed. Best effort;
        // every landing retries.
        if (secretsAreFor(accountIdB64)) announceSealsBestEffort("reset")
    }

    /**
     * ADR-0101 sections 1 to 3 - the continuity announcement a reset owes
     * once its keys are published: claim the continuity mailbox, register on
     * it the continuity reach key alone, and upload the binding. Each part is
     * idempotent (a claim by the same key, a reach key added again, a binding
     * replaced). Throws what failed; the record stays owed.
     */
    private suspend fun announceContinuity(accountIdB64: String, accountIdBytes: ByteArray, accountIdentitySeed: ByteArray) {
        val record = resetContinuityStore.load(accountIdB64) ?: return
        if (!announcementOwed(record, System.currentTimeMillis())) return
        val sessionToken = sessionTokenProvider.current() ?: mutableIdentitySecrets.value?.sessionToken
            ?: throw AuthClientArgError("no session to announce with")
        Identity.fromSeed(accountIdentitySeed).use { identity ->
            val ffi = uniffi.lakko_ffi_uniffi.dsContinuityMailboxSigner(identity)
            val signer = me.lakko.app.ds.FfiDsJournalSigner(ffi)
            val address = ffi.mailboxAddress()
            val reachSeed = uniffi.lakko_ffi_uniffi.continuityReachSeed(accountIdBytes, record.keyGeneration.toULong())
            val reachPk = try {
                uniffi.lakko_ffi_uniffi.reachVerifyingKey(reachSeed)
            } finally {
                reachSeed.fill(0)
            }
            me.lakko.app.ds.DsClient().use { ds ->
                ds.claimMailbox(address, signer)
                ds.putMailboxReach(
                    address,
                    signer,
                    add = listOf(me.lakko.app.ds.DsReachKeyAdd(reachPk, record.expiresAtMs)),
                    remove = emptyList(),
                )
            }
            val binding = uniffi.lakko_ffi_uniffi.signContinuityBinding(identity, record.expiresAtMs.toULong())
            discoveryClientFactory().use { discovery ->
                discovery.setSessionToken(sessionToken)
                discovery.putContinuityBinding(binding)
            }
        }
        resetContinuityStore.save(accountIdB64, record.withAnnounced())
    }

    /** The announcement in the background at a session landing; skipped
     *  while the publish is still owed (the publish run announces after it).
     *  A failure waits for the next landing. */
    private fun settleOwedContinuity(accountIdB64: String, accountIdBytes: ByteArray, accountIdentitySeed: ByteArray) {
        if (!announcementOwed(resetContinuityStore.load(accountIdB64), System.currentTimeMillis())) return
        if (owedStore.isPublishOwed(accountIdB64)) return
        val seed = accountIdentitySeed.copyOf()
        val accountId = accountIdBytes.copyOf()
        pushScope.launchBound(accountBinding) {
            try {
                announceContinuity(accountIdB64, accountId, seed)
            } catch (cause: Throwable) {
                if (cause is kotlinx.coroutines.CancellationException) throw cause
                Log.w("lakko-auth", "continuity announcement failed; retried at the next session start: ${cause.javaClass.simpleName}")
            } finally {
                seed.fill(0)
            }
        }
    }

    /**
     * ADR-0101 sections 7 and 8 - the account key of before a reset: the key
     * the directory serves for the account now, confirmed by the KT log
     * ([previousKeyStanding]). `null` when it cannot be established. Never
     * throws but for cancellation.
     */
    private suspend fun readPreviousOwnKey(accountIdBytes: ByteArray, newKeyB64: String): String? {
        return try {
            val served = discoveryClientFactory().use { it.identityFetch(accountIdBytes) }?.signature_pubkey
                ?: return null
            val logStatus = try {
                val client = me.lakko.app.transparency.TransparencyClient.forOptionalConfig()
                if (client == null) {
                    me.lakko.app.transparency.LogVerifyStatus.OFF
                } else {
                    client.use { c ->
                        me.lakko.app.transparency.verifyIdentityInLog(
                            accountId = accountIdBytes,
                            publishedSignaturePubkey = base64Decode(served),
                            client = c,
                            operatorKey = me.lakko.app.transparency.TransparencyConfig.pinnedOperatorKey(),
                            lastSeenRoot = me.lakko.app.transparency.InMemoryLastSeenRoot(),
                            witnessKeys = me.lakko.app.transparency.TransparencyConfig.pinnedWitnessKeys(),
                            witnessThreshold = me.lakko.app.transparency.TransparencyConfig.witnessThreshold(),
                        ).status
                    }
                }
            } catch (cause: kotlinx.coroutines.CancellationException) {
                throw cause
            } catch (_: Throwable) {
                null
            }
            previousKeyStanding(served, logStatus, newKeyB64)
        } catch (cause: kotlinx.coroutines.CancellationException) {
            throw cause
        } catch (_: Throwable) {
            null
        }
    }

    /** The account key a 32-byte account Ed25519 seed signs with (standard
     *  base64), or `null`. */
    private fun previousKeyOfSeed(ed25519Seed: ByteArray): String? =
        try {
            base64Encode(uniffi.lakko_ffi_uniffi.reachVerifyingKey(ed25519Seed))
        } catch (_: Throwable) {
            null
        }

    /**
     * Whether the publish of a reset is owed for the signed-in account.
     * While it is, "Show recovery phrase" withholds the words
     * ([phraseRevealGate]): nobody can find the new keys yet.
     */
    public fun publishOwed(): Boolean {
        val accountIdB64 = signedInAccountIdB64() ?: return false
        // ADR-0074 part 3: and while a rotation this device ran has not
        // published the new keys yet (the same rule, UX 18.1).
        return owedStore.isPublishOwed(accountIdB64) || rotationPublishOwed(accountIdB64)
    }

    /**
     * "Try again" in Settings while a reset's publish is owed: the same
     * steps a session landing runs in the background, awaited. Never resets
     * the keys again. Throws what the failing step threw (offline, `429`,
     * `503`); returns normally when nothing is owed any more.
     */
    public suspend fun retryOwedPublish() {
        val accountIdB64 = signedInAccountIdB64() ?: throw AuthClientArgError("not signed in")
        if (!owedStore.isPublishOwed(accountIdB64)) return
        val secrets = mutableIdentitySecrets.value ?: throw AuthClientArgError("not signed in")
        val seed = secrets.accountIdentitySeed.copyOf()
        try {
            runOwedPublish(accountIdB64, secrets.accountId, seed)
        } finally {
            seed.fill(0)
        }
    }

    /** Synchronously drop the persisted bearer token for [accountIdB64]. */
    private fun deletePersistedSessionTokenBestEffort(accountIdB64: String, context: String) {
        try {
            SessionTokenStore.deleteSessionToken(applicationContext, accountIdB64)
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "session-token delete ($context) failed", cause)
        }
    }

    /**
     * Drive the full OPAQUE-PAKE signup flow.
     *
     * Steps:
     *   1. Validate the username (non-empty after trim).
     *   2. Call [AuthClient.signup] with `enrolRecovery = true`.
     *   2a. Claim the username ([claimUsernameAtSignup]): bind the login
     *      handle at auth, then register at discovery; a taken name fails
     *      signup with the form's message.
     *   3. Save the `(accountId, normalisedUsername)` marker to [SessionStore].
     *   4. Derive the device root key via [deriveDeviceRootKey].
     *   5. Wrap + persist via [DeviceKeyStore.putDeviceKey].
     *   6. Zeroize the OPAQUE export key + the derived root key.
     *   6a. Publish the identity bundle (genesis, fail loud).
     *   7. Flip state to [AuthState.Session].
     *   8. Record that the "Protect your account" step is owed (ADR-0075).
     *      The 12-word phrase is generated and stored on the device as
     *      before, and is NOT shown or returned (D2).
     *
     * The order matters. We persist the marker BEFORE deriving
     * the device key so a crash between (3) and (5) leaves the
     * user with a recoverable state on next launch (the rehydrate
     * gate detects "marker but no device key" and asks for the
     * password again). The reverse ordering would leave a working
     * device key in Keystore with no record of who it belongs to.
     *
     * @throws AuthClientArgError on a blank username
     * @throws AuthHttpError on a non-2xx server response
     * @throws AuthNetworkError on a transport failure
     */
    public suspend fun signup(
        username: String,
        password: ByteArray,
        onProofSolved: () -> Unit = {},
        /** ADR-0097: a held supporter place (the `x-lakko-anon-token`
         *  value) carried by the first bind, or `null`. */
        placeToken: String? = null,
    ): SignupOutcome {
        val trimmed = username.trim()
        if (trimmed.isEmpty()) {
            throw AuthClientArgError("username must be non-empty")
        }
        // The phrase row is written before the session lands; a wipe of the
        // account after this point refuses it ([AccountStoreGate.WipeMark]).
        val wipes = me.lakko.app.account.AccountStoreGate.wipeMark()
        return authClientFactory().use { client ->
            val result = client.signup(
                password,
                enrolRecovery = true,
                onProofSolved = onProofSolved,
                // ADR-0074 - the session names this device from its first
                // credential (the device seed for the new account is minted
                // here; the ensure further down finds it).
                deviceIdFor = { accountId -> landingDeviceId(base64Encode(accountId), wipes) },
            )
            try {
                val accountIdB64 = base64Encode(result.accountId)
                // UX section 17 - the sign-up is a fresh-auth proof (so the
                // passkey offered during onboarding asks for nothing more).
                freshAuth.put(
                    accountIdB64,
                    result.freshGrant,
                    result.freshGrantExpiresAtMs,
                    System.currentTimeMillis(),
                )
                keepOwnedChannelsSecret(accountIdB64, result.ownedChannelsSecret)
                sessionLandingKind = SessionLanding.Password
                // Claim the username FIRST, before anything is persisted on
                // this device (web order): the login handle at auth, then the
                // name at discovery (ADR-0054 S5 claim order). Without this binding
                // nobody can find the account by name — no contact request,
                // no add-to-group, no sign-in on another device. A taken name
                // fails the signup with the form's message; the OPAQUE account
                // then exists server-side with no username, which web accepts
                // too (the user retries with another name).
                val normalisedUsername = try {
                    claimUsernameAtSignup(
                        directory = accountDirectory,
                        binder = loginHandleBinder,
                        handles = loginHandleSource,
                        sessionToken = result.sessionToken,
                        accountId = result.accountId,
                        username = trimmed,
                        placeToken = placeToken,
                    )
                } catch (closed: RegistrationClosed) {
                    // `docs/ux/beta-account-cap.md` section 2 item 4: the beta
                    // filled between `/signup/open` and the bind. The account
                    // just made has no username: delete it at once and leave
                    // nothing of it here. The bind is the first claim step,
                    // so discovery holds no name for it.
                    discardRefusedSignup(accountIdB64, result.sessionToken)
                    throw closed
                }
                // The claim above bound the handle for this session; the
                // session landing below need not repeat it.
                loginHandleRebinder.markBound(result.sessionToken, normalisedUsername)
                // ADR-0076 - the name goes into the own-username register
                // once the synced state is open.
                pendingUsernameWrite.set(accountIdB64 to normalisedUsername)
                // Every key write below is refused when the account was wiped
                // after this route began ([SignInKeyWrites]).
                SignInKeyWrites.required(wipes, accountIdB64) {
                    sessionStore.save(
                        PersistedSession(
                            accountIdB64 = accountIdB64,
                            username = normalisedUsername,
                        ),
                    )
                }
                val deviceRootKey =
                    deriveDeviceRootKey(result.exportKey, accountIdB64)
                try {
                    SignInKeyWrites.required(wipes, accountIdB64) {
                        deviceKeyStore.putDeviceKey(
                            context = applicationContext,
                            accountIdB64 = accountIdB64,
                            rootKey = deviceRootKey,
                        )
                    }
                } finally {
                    deviceRootKey.fill(0)
                }
                // Phase 2a2c2 — cache the OPAQUE export key under
                // EncryptedSharedPreferences so a future sign-
                // in-with-passkey on the SAME device can
                // reconstruct the full IdentitySecrets without
                // going through the password round-trip. Best-
                // effort.
                try {
                    SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                        ExportKeyStore.putExportKey(
                            applicationContext,
                            accountIdB64,
                            result.exportKey,
                        )
                    }
                } catch (cause: Throwable) {
                    Log.w("lakko-auth", "export-key persist (signup) failed", cause)
                }
                // Phase 2a3b0 (ADR-0007) — ensure a random
                // per-device DeviceIdentity seed exists on this
                // device. Distinct from the deterministic
                // AccountIdentity above; used as the MLS leaf
                // in the user's DeviceGroup (2a3a) once the
                // add-device flow lands. Best-effort.
                try {
                    SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                        DeviceIdentityStore.ensureDeviceIdentitySeed(
                            applicationContext,
                            accountIdB64,
                        )
                    }
                } catch (cause: Throwable) {
                    Log.w("lakko-auth", "device-identity ensure (signup) failed", cause)
                }
                // ADR-0017: the canonical AccountIdentity is now
                // derived from the stable BIP39 recovery-phrase seed,
                // NOT the password export key — so a future recover /
                // password change preserves the identity. We need the
                // phrase here, so fail loud BEFORE deriving the seed
                // if it is absent (signup always enrols recovery; a
                // missing phrase is a code-path bypass we must not
                // navigate the user past).
                val phrase = result.recoveryPhrase ?: throw IllegalStateException(
                    "internal: signup completed without a recovery phrase",
                )
                // ADR-0017: derive the 64-byte AccountIdentity (phrase)
                // seed and cache it under EncryptedSharedPreferences —
                // same wrapping as the export-key cache — so a same-
                // device login / passkey-resume can rebuild the
                // canonical identity without re-entering the phrase.
                // Best-effort cache: a persistence failure just means a
                // future fresh-resume on this device falls into the
                // "needs recovery phrase" fail-safe.
                val accountIdentitySeed = RecoveryMnemonic.fromPhrase(phrase).use {
                    it.toSeed()
                }
                try {
                    SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                        AccountIdentitySeedStore.putAccountIdentitySeed(
                            applicationContext,
                            accountIdB64,
                            accountIdentitySeed,
                        )
                    }
                } catch (cause: Throwable) {
                    Log.w(
                        "lakko-auth",
                        "account-identity-seed persist (signup) failed",
                        cause,
                    )
                }
                // The device holds the keys, so it holds the phrase.
                DevicePhrase.store(applicationContext, accountIdB64, phrase, DevicePhrase.LandingPath.Signup, wipes)
                // Publish the identity bundle from the canonical (phrase-seeded)
                // AccountIdentity — the FIRST publish of this key, so it carries
                // the ADR-0019 genesis self-signature (+ the ADR-0036 attestation
                // when mintable). Fail loud, BEFORE the session lands: an account
                // whose bundle is missing cannot be verified by any peer, nor by
                // its own next device (`provideRecoveryPhrase` refuses on a 404).
                // Web does the same. The KeyPackage is NOT published here —
                // `ChatRepository.republishKeyPackage` does that from the
                // long-lived Identity on the chat bootstrap this landing triggers.
                // The provider serves the signup's pair from here on (the
                // session lands right after; the install below repeats it).
                installSessionPair(accountIdB64, result.session)
                try {
                    publishIdentityFor(
                        landing = IdentityLanding.SIGNUP,
                        accountIdB64 = accountIdB64,
                        accountId = result.accountId,
                        accountIdentitySeed = accountIdentitySeed,
                    )
                } catch (cause: Throwable) {
                    // The seed never reaches the live session on this path.
                    accountIdentitySeed.fill(0)
                    throw cause
                }
                // ADR-0075 D2 - the phrase is NOT shown at sign-up. It is
                // stored on this device as before; what the person owes is
                // the "Protect your account" step (UX 19.1a), up before the
                // session lands and recorded so a restart shows it again.
                protectionStore.setPhraseSaved(accountIdB64, false)
                protectionStore.setProtectStepOwed(accountIdB64, true)
                // Stash the export key + the phrase seed for
                // ContactsClient / future ChatClient + the like. The
                // bytes survive until logout / forgetDevice clears the
                // flow; signup is a one-shot ceremony so we don't
                // expect any surprises here.
                installIdentitySecrets(
                    accountIdB64,
                    IdentitySecrets(
                        accountId = result.accountId,
                        exportKey = result.exportKey.copyOf(),
                        accountIdentitySeed = accountIdentitySeed,
                        session = result.session,
                    ),
                    wipes = wipes,
                )
                markSignedInNow(accountIdB64)
                landedState = AuthState.Session(
                    account = SessionAccount(
                        accountIdB64 = accountIdB64,
                        username = normalisedUsername,
                    ),
                )
                // 1.20d — best-effort push subscribe. Errors are
                // logged inside the subscriber + never thrown
                // past the auth flow.
                subscribePushBestEffort("signup")
                // Phase 2a1c — post-signup backup bootstrap: posts a
                // baseline /backup envelope. Best-effort; failures log
                // and continue.
                bootstrapBackupBestEffort(
                    accountId = result.accountId,
                    accountIdB64 = accountIdB64,
                    exportKey = result.exportKey,
                    sessionToken = result.sessionToken,
                    phrase = phrase,
                    context = "signup",
                )
                SignupOutcome(accountIdB64 = accountIdB64)
            } finally {
                // The original OPAQUE export key buffer drops out
                // of scope here. We already cloned it into
                // `mutableIdentitySecrets` above; the wipe here
                // affects the AuthClient's buffer only.
                result.exportKey.fill(0)
            }
        }
    }

    /**
     * `GET /signup/open` (`docs/ux/beta-account-cap.md`): whether sign-up has
     * room now. A failed question answers `true` ([AuthClient.signupOpen]).
     */
    public suspend fun signupOpen(): Boolean = authClientFactory().use { it.signupOpen() }

    /**
     * The account a sign-up made was refused its username at the cap: delete
     * it on auth (`DELETE /account`; an account with no login handle and no
     * passkey needs no fresh-auth proof, the sign-up's grant is sent along
     * anyway) and wipe what the sign-up wrote for it on this device, the
     * per-account wipe a declined guest goes through. A failed delete still
     * wipes here; the server sweeps an unnamed account within a day. Nothing
     * of it was persisted as a session, so no other account on the device is
     * touched.
     */
    private suspend fun discardRefusedSignup(accountIdB64: String, sessionToken: String) {
        val grant = freshAuth.live(accountIdB64, System.currentTimeMillis())?.grant
        try {
            WebauthnClient().use { client ->
                client.setSessionToken(sessionToken)
                client.deleteAccount(grant)
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "registration closed; the unnamed account was not deleted: ${cause.javaClass.simpleName}")
        }
        if (freshAuth.hasLive(accountIdB64, System.currentTimeMillis())) freshAuth.clear()
        try {
            me.lakko.app.account.AccountStoreGate.seal(accountIdB64) {
                me.lakko.app.account.AccountLocalWipe.wipeAccountLocalData(applicationContext, accountIdB64)
            }
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "registration closed; local wipe failed: ${cause.javaClass.simpleName}")
        }
        Log.i("lakko-auth", "registration closed")
    }

    /**
     * ADR-0032 guest join — create a FULL account with NO username and no
     * user-chosen password, so an anonymous `/c/<slug>` visitor can join a
     * call without a login. Mirror of `apps/web/src/auth/AuthContext.tsx::signupGuest`.
     *
     * Reuses the [signup] machinery up to (but NOT including) the username
     * claim: the SAME PoW-gated OPAQUE registration ([AuthClient.signup] with
     * a RANDOM 32-byte password nobody sees), the device-root-key derivation,
     * the AccountIdentity-seed cache and the first-ever identity-bundle
     * publish (with the genesis `leafAuth`).
     *
     * Then the session lands at once: no screen stands between the person
     * and the call they were invited to. The tail is [landGuestSignup]:
     *
     *   * the phrase is kept on this device in the Keystore-backed
     *     [me.lakko.app.backup.PhraseStore], under the guest's own key
     *     ([guestPhraseKey]) and NOT the account's, so the automatic backup,
     *     which reads it by the account id, finds nothing and uploads nothing
     *     for an account the person has not decided to keep. Fail loud: an
     *     account whose phrase is not kept could never be kept;
     *   * the account is marked as a guest;
     *   * the session lands with the real export key, and WITHOUT registering
     *     for push (no notification prompt for a guest).
     *
     * Whether this becomes an account is asked after the call
     * ([claimGuestAccount] / [discardGuestAccount]); the servers delete an
     * account that never got a username a day after it was made.
     *
     * SECURITY: guest creation routes through the SAME PoW-gated signup — no
     * bypass. No username is claimed.
     */
    public suspend fun signupGuest(onProofSolved: () -> Unit = {}) {
        // The guest phrase row is written before the session lands.
        val wipes = me.lakko.app.account.AccountStoreGate.wipeMark()
        // 32 random bytes nobody ever sees.
        val randomPassword = ByteArray(32).also { SecureRandom().nextBytes(it) }
        authClientFactory().use { client ->
            // Same PoW-gated OPAQUE registration signup uses — no bypass.
            val result = client.signup(
                randomPassword,
                enrolRecovery = true,
                onProofSolved = onProofSolved,
                deviceIdFor = { accountId -> landingDeviceId(base64Encode(accountId), wipes) },
            )
            try {
                val accountIdB64 = base64Encode(result.accountId)
                freshAuth.put(
                    accountIdB64,
                    result.freshGrant,
                    result.freshGrantExpiresAtMs,
                    System.currentTimeMillis(),
                )
                // A guest keeps `S` from its sign-up and makes the locks at
                // the claim, when it sets its first password.
                keepOwnedChannelsSecret(accountIdB64, result.ownedChannelsSecret)
                sessionLandingKind = SessionLanding.Other
                // ADR-0032: NO username claim — the account stays username-less
                // until a later onboarding step.
                val phrase = result.recoveryPhrase ?: throw IllegalStateException(
                    "internal: guest signup completed without a recovery phrase",
                )
                // ADR-0017: the canonical AccountIdentity (phrase) seed.
                val accountIdentitySeed = RecoveryMnemonic.fromPhrase(phrase).use {
                    it.toSeed()
                }
                // Device root key from the OPAQUE export key (the guest HAS a
                // real, random password, so this is the normal signup
                // derivation) + persist key / export key / device-identity /
                // account-identity seed, exactly as signup does.
                // Every key write below is refused when the account was wiped
                // after this route began ([SignInKeyWrites]).
                val deviceRootKey = deriveDeviceRootKey(result.exportKey, accountIdB64)
                try {
                    SignInKeyWrites.required(wipes, accountIdB64) {
                        deviceKeyStore.putDeviceKey(
                            context = applicationContext,
                            accountIdB64 = accountIdB64,
                            rootKey = deviceRootKey,
                        )
                    }
                } finally {
                    deviceRootKey.fill(0)
                }
                try {
                    SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                        ExportKeyStore.putExportKey(applicationContext, accountIdB64, result.exportKey)
                    }
                } catch (cause: Throwable) {
                    Log.w("lakko-auth", "export-key persist (signupGuest) failed", cause)
                }
                try {
                    SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                        DeviceIdentityStore.ensureDeviceIdentitySeed(applicationContext, accountIdB64)
                    }
                } catch (cause: Throwable) {
                    Log.w("lakko-auth", "device-identity ensure (signupGuest) failed", cause)
                }
                try {
                    SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                        AccountIdentitySeedStore.putAccountIdentitySeed(
                            applicationContext,
                            accountIdB64,
                            accountIdentitySeed,
                        )
                    }
                } catch (cause: Throwable) {
                    Log.w("lakko-auth", "account-identity-seed persist (signupGuest) failed", cause)
                }
                // Persist the account marker — username EMPTY (unclaimed).
                SignInKeyWrites.required(wipes, accountIdB64) {
                    sessionStore.save(PersistedSession(accountIdB64 = accountIdB64, username = ""))
                }
                // The live session owns the seed once it has landed; every
                // earlier exit wipes it.
                var landed = false
                try {
                    // G-30 #2 (ADR-0019): publish the FIRST-EVER bundle WITH
                    // the genesis leaf self-signature so the transparency-log
                    // append accepts the new binding — identical to signup.
                    // Fail-loud: a mint / upload failure rejects the guest
                    // signup rather than landing an unverifiable identity.
                    installSessionPair(accountIdB64, result.session)
                    publishIdentityFor(
                        landing = IdentityLanding.SIGNUP,
                        accountIdB64 = accountIdB64,
                        accountId = result.accountId,
                        accountIdentitySeed = accountIdentitySeed,
                    )
                    landGuestSignup(
                        object : GuestLandingPorts {
                            override fun storeGuestPhrase() =
                                storeGuestPhraseOrThrow(accountIdB64, phrase, wipes)

                            override fun markGuest() {
                                // The account's age on this device runs from
                                // here ([GUEST_LIFETIME_MS]).
                                val markedAtMs = System.currentTimeMillis()
                                markGuestAccount(guestMarkers, accountIdB64, markedAtMs)
                                mutableGuest.value = GuestSession(
                                    accountIdB64 = accountIdB64,
                                    markedAtMs = markedAtMs,
                                    claimedUsername = null,
                                )
                            }

                            override fun landSession() {
                                // ADR-0075 D2 - no phrase was shown; the
                                // account is not phrase-protected.
                                protectionStore.setPhraseSaved(accountIdB64, false)
                                mutablePublishOwedReason.value = null
                                mutableNewPasswordOwed.value = false
                                installIdentitySecrets(
                                    accountIdB64,
                                    IdentitySecrets(
                                        accountId = result.accountId,
                                        exportKey = result.exportKey.copyOf(),
                                        accountIdentitySeed = accountIdentitySeed,
                                        session = result.session,
                                    ),
                                    wipes = wipes,
                                )
                                landed = true
                                markSignedInNow(accountIdB64)
                                landedState = AuthState.Session(
                                    account = SessionAccount(accountIdB64 = accountIdB64, username = ""),
                                )
                                // No push registration and no backup here: a
                                // person who was sent a call link is not
                                // asked whether this app may send
                                // notifications, and nothing is uploaded for
                                // an account they have not decided to keep.
                            }
                        },
                    )
                } finally {
                    if (!landed) accountIdentitySeed.fill(0)
                }
            } finally {
                result.exportKey.fill(0)
                randomPassword.fill(0)
            }
        }
    }

    /**
     * Drive the full OPAQUE-PAKE login flow.
     *
     * Mirror of `apps/web/src/auth/AuthContext.tsx::login`. Steps:
     *   1. Derive the login handle of the typed username (ADR-0054 S5).
     *      No discovery lookup runs: the account id comes back from
     *      `/login/finish`. An unregistered username fails as a wrong
     *      password (the server takes its ordinary path on a stand-in).
     *   2. Call [AuthClient.login] with `(handle, password)`; afterwards
     *      re-bind the handle in the background (idempotent).
     *   3. Re-derive the device root key from the OPAQUE export
     *      key. The derivation is deterministic for the same
     *      password, so re-running it on every login produces the
     *      same bytes the original signup wrote — the
     *      [DeviceKeyStore.putDeviceKey] upsert is harmless.
     *   4. Re-save the SessionStore marker (idempotent — same
     *      `accountId`, same `username`).
     *   5. Flip state to [AuthState.Session].
     *
     * `session_key` from the OPAQUE finish is dropped on the floor
     * in 1.15d5. When the auth server gains token-bound sessions
     * (post-1.18 sprint on the wider service mesh) we'll feed it
     * into a [SessionStore]-adjacent token cache.
     *
     * @throws AuthClientArgError on empty username / empty password
     * @throws AuthHttpError 401 on wrong password / unknown account
     * @throws AuthNetworkError on transport failure
     */
    public suspend fun login(
        username: String,
        password: ByteArray,
    ): Unit = landingOrSuspended(username) { loginLanding(username, password) }

    private suspend fun loginLanding(
        username: String,
        password: ByteArray,
    ) {
        val trimmed = username.trim()
        if (trimmed.isEmpty()) {
            throw AuthClientArgError("username must be non-empty")
        }
        if (password.isEmpty()) {
            throw AuthClientArgError("password must be non-empty")
        }
        // ADR-0054 S5 - the request names the account by the login handle of
        // the typed name; the account id is learned from the finish. The
        // ADR-0017 identity acquisition below is unchanged, so a device with
        // no cached phrase seed still lands in NeedsRecoveryPhrase.
        val start = signInStart()
        authClientFactory().use { client ->
            val (named, result) = signInByName(
                cached = null,
                typed = trimmed,
                source = loginHandleSource,
                // ADR-0074 - name this device at the landing when the device
                // already knows the account behind the typed name; else bind
                // right after the answer.
                call = { client.login(it.handle, password, landingDeviceId(candidateAccount(trimmed), start.wipes)).bound(start.wipes) },
                sessionTokenOf = { it.sessionToken },
                rebind = ::rebindLoginHandleInBackground,
            )
            val accountIdBytes = result.accountId
            val accountIdB64 = base64Encode(accountIdBytes)
            val resolvedUsername = named.username
            // Overtaken while the round trip was out (see
            // [standDownIfOvertaken]): nothing is written, nothing lands.
            start.standDownIfOvertaken()
            openStoresFor(accountIdB64)
            // UX section 17 - a password sign-in is a fresh-auth proof;
            // kept in memory only.
            freshAuth.put(
                accountIdB64,
                result.freshGrant,
                result.freshGrantExpiresAtMs,
                System.currentTimeMillis(),
            )
            sessionLandingKind = SessionLanding.Password
            try {
                // Re-derive + upsert the device key. Deterministic
                // for the same password — the on-disk envelope is
                // overwritten with byte-equivalent content; harmless
                // unless the account was previously recovered via
                // mnemonic with a new password, in which case the
                // old envelope decrypts to the previous device key
                // and the new envelope replaces it cleanly.
                //
                // Every key write below is refused when the account was
                // wiped after this route began ([SignInKeyWrites]).
                val deviceRootKey = deriveDeviceRootKey(result.exportKey, accountIdB64)
                try {
                    SignInKeyWrites.required(start.wipes, accountIdB64) {
                        deviceKeyStore.putDeviceKey(
                            context = applicationContext,
                            accountIdB64 = accountIdB64,
                            rootKey = deviceRootKey,
                        )
                    }
                } finally {
                    deviceRootKey.fill(0)
                }
                // Phase 2a2c2 — refresh the cached export key
                // under EncryptedSharedPreferences. Best-effort.
                try {
                    SignInKeyWrites.ifNotWiped(start.wipes, accountIdB64) {
                        ExportKeyStore.putExportKey(
                            applicationContext,
                            accountIdB64,
                            result.exportKey,
                        )
                    }
                } catch (cause: Throwable) {
                    Log.w("lakko-auth", "export-key persist (login) failed", cause)
                }
                // Phase 2a3b0 (ADR-0007) — ensure DeviceIdentity
                // seed. Idempotent: a returning user with a
                // seed already on file gets the cached one;
                // first-login generates fresh bytes.
                try {
                    SignInKeyWrites.ifNotWiped(start.wipes, accountIdB64) {
                        DeviceIdentityStore.ensureDeviceIdentitySeed(
                            applicationContext,
                            accountIdB64,
                        )
                    }
                } catch (cause: Throwable) {
                    Log.w("lakko-auth", "device-identity ensure (login) failed", cause)
                }
                // Upsert the marker with the account the finish named, so a
                // cross-device first sign-in leaves the device knowing whose
                // account it holds.
                SignInKeyWrites.required(start.wipes, accountIdB64) {
                    sessionStore.save(
                        PersistedSession(accountIdB64 = accountIdB64, username = resolvedUsername),
                    )
                }

                // ADR-0017: the canonical AccountIdentity is seeded
                // from the BIP39 phrase seed, NOT the export key. Read
                // the cached seed (warm same-device path). If present,
                // finish the session with it. If ABSENT (fresh device,
                // or a device that only ever held the export key), we
                // MUST NOT (a) derive the identity from the export key
                // — that is the wrong identity now — nor (b) silently
                // mint a fresh one — that breaks every contact's pin.
                // Instead we flip to the NeedsRecoveryPhrase fail-safe
                // state and let the user supply their phrase.
                val accountIdentitySeed: ByteArray? = try {
                    AccountIdentitySeedStore.getAccountIdentitySeed(
                        applicationContext,
                        accountIdB64,
                    )
                } catch (cause: Throwable) {
                    // Decrypt / store failure — treat as "no cached
                    // seed" and fall into the fail-safe rather than the
                    // wrong-identity branch.
                    Log.w(
                        "lakko-auth",
                        "account-identity-seed read failed (login)",
                        cause,
                    )
                    null
                }

                if (accountIdentitySeed == null) {
                    // Fresh-device fail-safe (ADR-0017). Auth succeeded;
                    // identity restore is pending the phrase. Stash the
                    // context + flip state — provideRecoveryPhrase
                    // finishes from here.
                    pendingRecovery.set(
                        PendingRecovery(
                            accountIdBytes = accountIdBytes,
                            accountIdB64 = accountIdB64,
                            exportKey = result.exportKey.copyOf(),
                            session = result.session,
                            username = resolvedUsername,
                        ),
                    )
                    installPendingSessionPair(accountIdB64, result.session)
                    markSignedInNow(accountIdB64)
                    landedState = AuthState.NeedsRecoveryPhrase(
                        account = SessionAccount(
                            accountIdB64 = accountIdB64,
                            username = resolvedUsername,
                        ),
                    )
                    // 1.20d — best-effort push subscribe (the auth
                    // factor succeeded, so the device is enrolled).
                    subscribePushBestEffort("login")
                    return@use
                }

                // Stash the export key + the phrase seed + session
                // token for ContactsClient / DiscoveryClient.
                val landing = IdentitySecrets(
                    accountId = accountIdBytes,
                    exportKey = result.exportKey.copyOf(),
                    accountIdentitySeed = accountIdentitySeed,
                    session = result.session,
                )
                val account = SessionAccount(accountIdB64 = accountIdB64, username = resolvedUsername)
                markSignedInNow(accountIdB64)
                // G-56: a device without the account's earlier keys parks.
                clearParkedEarlierKeys()
                if (parkIfEarlierKeysMissing(account, landing, wipes = start.wipes)) return@use
                installIdentitySecrets(
                    accountIdB64,
                    landing,
                    wipes = start.wipes,
                )
                landedState = AuthState.Session(account = account)
                // ADR-0073 section 4.2 - read the directory before any write:
                // stale keys land the signed-out screen; our key is
                // re-published. Before this, a password login never
                // published the bundle, so an account whose bundle was missing
                // stayed unverifiable however often its owner signed in.
                refreshPublishedIdentityInBackground(
                    landing = IdentityLanding.SIGN_IN,
                    accountIdB64 = accountIdB64,
                    accountIdBytes = accountIdBytes,
                    accountIdentitySeed = accountIdentitySeed,
                )
                // 1.20d — best-effort push subscribe.
                subscribePushBestEffort("login")
            } finally {
                // Best-effort wipe of the original buffers — the
                // identity-secrets clone above survives in
                // `mutableIdentitySecrets` until logout.
                result.exportKey.fill(0)
                result.sessionKey.fill(0)
            }
        }
    }

    /**
     * Drive the full recover-from-mnemonic flow.
     *
     * Mirror of `apps/web/src/auth/AuthContext.tsx::recover`.
     * Drives `lakko-svc-auth`'s `/password/reset/{start,finish}`
     * endpoint pair via [AuthClient.recover]:
     *
     *   1. Validate caller-side preconditions (cached account
     *      present, mnemonic + new password non-empty, new
     *      password ≥ 8 chars; mnemonic checksum is validated
     *      inside `RecoveryMnemonic.fromPhrase` and surfaces as a
     *      generic "invalid recovery phrase" error).
     *   2. Parse the typed phrase via [RecoveryMnemonic.fromPhrase]
     *      to validate the BIP39 checksum and derive the 64-byte
     *      seed. The OPAQUE recovery flow consumes the seed as
     *      its "secret"; a wrong word or a checksum failure
     *      surfaces here before the network call.
     *   3. Call [AuthClient.recover] with `(accountId, seed,
     *      newPasswordBytes)` — no proof of work, parallel OPAQUE
     *      recovery-login + new-password-registration round.
     *   4. Re-derive the device root key from the **new** export
     *      key. The previous key (if any) is no longer reachable
     *      from the new password; the upsert overwrites the on-
     *      disk envelope cleanly.
     *   5. Idempotent re-save of the [SessionStore] marker
     *      (`accountId` unchanged, `username` unchanged).
     *   6. Flip state to [AuthState.Session].
     *
     * A wrong mnemonic surfaces as an [AuthHttpError] from
     * `AuthClient.recover` — by design the failure is
     * indistinguishable from a transport-mangled response (OPAQUE
     * AKE refuses to agree on a session key, the server returns
     * a generic error code). We let it bubble unchanged so the
     * UI form can render "invalid recovery phrase" without
     * leaking further.
     *
     * @throws AuthClientArgError on empty / too-short inputs or
     *         no cached account on this device
     * @throws me.lakko.app.auth.FfiException via [RecoveryMnemonic.fromPhrase]
     *         when the BIP39 checksum fails
     * @throws AuthHttpError on a non-2xx server response or a
     *         rejected mnemonic
     * @throws AuthNetworkError on transport failure
     */
    public suspend fun recover(
        mnemonicPhrase: String,
        newPassword: ByteArray,
        username: String? = null,
        /**
         * The person typed [mnemonicPhrase] themselves (the restore screen).
         * `false` when the device supplied it from a store the person has
         * never been shown (the email vault): a phrase still owed to them
         * stays owed, and one they typed is not shown back.
         */
        phraseHeldByPerson: Boolean = true,
    ) {
        if (mnemonicPhrase.isBlank()) {
            throw AuthClientArgError("recovery phrase must be non-empty")
        }
        if (newPassword.isEmpty()) {
            throw AuthClientArgError("new password must be non-empty")
        }
        // ADR-0054 S5 - the recover names the account by the login handle
        // of the typed name, or of the name cached on this device when the
        // field is blank; the account id is learned from the reset finish.
        // No discovery lookup runs before the session. (The old export key
        // the G-4 path used to capture here needed the account id before the
        // call; under ADR-0017 it was only ever wiped, so it is gone.)
        // Taken before the account is known: the phrase row it writes below
        // is refused only by a wipe of that account after this point.
        val wipes = me.lakko.app.account.AccountStoreGate.wipeMark()
        val cached = sessionStore.load()?.let {
            CachedAccount(accountIdB64 = it.accountIdB64, username = it.username)
        }
        val named = resolveNamedSignIn(cached, username, loginHandleSource)

        // Parse the mnemonic up front. `fromPhrase` collapses
        // unknown-word and bad-checksum into one FfiException by
        // design (preserves BIP39's no-probing property). Burn
        // the seed buffer at the end — it's the only thing
        // standing between an attacker and the OPAQUE export key
        // we'll derive next.
        // The canonical form (12 lower-case words, single spaces) is what the
        // device stores once the recover has landed.
        val (canonicalPhrase, seed) = RecoveryMnemonic.fromPhrase(mnemonicPhrase).use { mnemonic ->
            mnemonic.phrase() to mnemonic.toSeed()
        }
        // ADR-0017: the canonical AccountIdentity is derived from this
        // BIP39 phrase seed. `seed` itself is zeroed in the `finally`
        // (it doubles as the OPAQUE recovery input), so keep a private
        // copy for the identity cache + in-memory secrets, which must
        // outlive this call.
        val accountIdentitySeed = seed.copyOf()
        // Tracks whether `accountIdentitySeed` was handed into the live
        // IdentitySecrets (which owns its lifetime thereafter). When it
        // was NOT (an early throw), the `finally` wipes our copy.
        var seedHandedOff = false
        // Overtaken while its round trips are out (see [standDownIfOvertaken]),
        // a recover stands down: one started for a signed-in account when
        // that account left the device, one started signed out when another
        // sign-in landed first.
        val start = signInStart()
        try {
            authClientFactory().use { client ->
                val result = try {
                    signInByName(
                        named = named,
                        call = {
                            client.recover(it.handle, seed, newPassword, landingDeviceId(candidateAccount(named.username), wipes))
                                .bound(wipes)
                        },
                        sessionTokenOf = { it.sessionToken },
                        rebind = ::rebindLoginHandleInBackground,
                    )
                } catch (err: AuthHttpError) {
                    // ADR-0099 section 4 - the account is suspended: it
                    // lands in suspended mode (nothing changed server-side).
                    landSuspended(err.suspended ?: throw err, named.username)
                    return@use
                }
                start.bound.ensureCurrent()
                val accountIdBytes = result.accountId
                val accountIdB64 = base64Encode(accountIdBytes)
                val resolvedUsername = named.username
                openStoresFor(accountIdB64)
                try {
                    // Every key write below is refused when the account was
                    // wiped after this route began ([SignInKeyWrites]).
                    val deviceRootKey =
                        deriveDeviceRootKey(result.exportKey, accountIdB64)
                    try {
                        SignInKeyWrites.required(wipes, accountIdB64) {
                            deviceKeyStore.putDeviceKey(
                                context = applicationContext,
                                accountIdB64 = accountIdB64,
                                rootKey = deviceRootKey,
                            )
                        }
                    } finally {
                        deviceRootKey.fill(0)
                    }
                    // Phase 2a2c2 — refresh the cached export key
                    // under the freshly-rotated device key. Any
                    // prior cached value was bound to the OLD
                    // password; the upsert here overwrites it
                    // cleanly. Best-effort.
                    try {
                        SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                            ExportKeyStore.putExportKey(
                                applicationContext,
                                accountIdB64,
                                result.exportKey,
                            )
                        }
                    } catch (cause: Throwable) {
                        Log.w("lakko-auth", "export-key persist (recover) failed", cause)
                    }
                    // ADR-0017: cache the AccountIdentity (phrase) seed
                    // under the freshly-rotated device key. This is
                    // what makes the warm same-device path (and a later
                    // passkey resume) rebuild the SAME canonical
                    // identity without re-entering the phrase.
                    // Best-effort.
                    try {
                        SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                            AccountIdentitySeedStore.putAccountIdentitySeed(
                                applicationContext,
                                accountIdB64,
                                accountIdentitySeed,
                            )
                        }
                    } catch (cause: Throwable) {
                        Log.w(
                            "lakko-auth",
                            "account-identity-seed persist (recover) failed",
                            cause,
                        )
                    }
                    // The device holds the keys, so it holds the phrase. The
                    // recover proved the phrase is the account's (the
                    // recovery credential accepted it).
                    DevicePhrase.store(
                        applicationContext,
                        accountIdB64,
                        canonicalPhrase,
                        DevicePhrase.LandingPath.Recover,
                        wipes,
                    )
                    // Phase 2a3b0 (ADR-0007) — DeviceIdentity
                    // seed is decoupled from the OPAQUE
                    // password, so recovery does NOT rotate it.
                    // `ensureDeviceIdentitySeed` returns the
                    // existing seed when present and only
                    // generates fresh bytes if the row is
                    // missing.
                    try {
                        SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                            DeviceIdentityStore.ensureDeviceIdentitySeed(
                                applicationContext,
                                accountIdB64,
                            )
                        }
                    } catch (cause: Throwable) {
                        Log.w("lakko-auth", "device-identity ensure (recover) failed", cause)
                    }
                    // Persist the account marker — important on the
                    // fresh-device recover path where there was no
                    // cached row (idempotent upsert otherwise).
                    SignInKeyWrites.required(wipes, accountIdB64) {
                        sessionStore.save(
                            PersistedSession(
                                accountIdB64 = accountIdB64,
                                username = resolvedUsername,
                            ),
                        )
                    }
                    // Restore-then-bootstrap on recover. If a backup sits on
                    // the server it is fetched, gated (ADR-0037) and applied
                    // before a fresh baseline is posted: contacts and the
                    // ADR-0058 synced state are merged, and the ids of the
                    // conversations it named are remembered so the next
                    // upload still lists them.
                    //
                    // The backup carries NO MLS state. This device keeps
                    // whatever it already held locally for the account - its
                    // own provider snapshot and its own pending-commit outbox
                    // (ADR-0040), which belong together and are both left
                    // alone here - possibly nothing. It is admitted to the
                    // chats it does not hold by the other members (ADR-0050
                    // section 2.5a).
                    //
                    // **Ordering:** the restore runs BEFORE the
                    // `installIdentitySecrets` flip below. The session
                    // bootstrap that the flip wakes reads the accepted
                    // contacts and seeds the sync runtime from the stores
                    // this writes.
                    val restoreOutcome = restoreBackupOnPhraseRoute(
                        route = "recover",
                        sessionToken = result.sessionToken,
                        accountId = accountIdBytes,
                        accountIdB64 = accountIdB64,
                        phrase = canonicalPhrase,
                    )
                    start.standDownIfOvertaken()
                    // Typed and accepted: the person holds it, so it is not
                    // owed (and is not shown back to them).
                    if (phraseHeldByPerson) owedStore.clearPhraseOwed(accountIdB64)

                    // Stash the NEW export key + the phrase seed.
                    // ADR-0017: the phrase seed is UNCHANGED across a
                    // recover, so the canonical AccountIdentity rebuilt
                    // from it is byte-for-byte the same as before —
                    // which is the whole point: contacts never re-verify.
                    val landing = IdentitySecrets(
                        accountId = accountIdBytes,
                        exportKey = result.exportKey.copyOf(),
                        accountIdentitySeed = accountIdentitySeed,
                        session = result.session,
                    )
                    // G-56: the backup above may have brought the earlier
                    // keys; without them (and a link naming one) the device
                    // parks, publishing nothing.
                    clearParkedEarlierKeys()
                    if (parkIfEarlierKeysMissing(
                            SessionAccount(accountIdB64 = accountIdB64, username = resolvedUsername),
                            landing,
                            wipes = wipes,
                        )
                    ) {
                        markSignedInNow(accountIdB64)
                        seedHandedOff = true
                        mutableNewPasswordOwed.value = false
                        return@use
                    }
                    installIdentitySecrets(
                        accountIdB64,
                        landing,
                        // This route ran the restore itself, just above.
                        retryBackupRestore = false,
                        wipes = wipes,
                    )
                    markSignedInNow(accountIdB64)
                    // The live IdentitySecrets now owns the seed buffer
                    // — do NOT wipe it in the `finally`.
                    seedHandedOff = true
                    landedState = AuthState.Session(
                        account = SessionAccount(
                            accountIdB64 = accountIdB64,
                            username = resolvedUsername,
                        ),
                    )
                    // Clear any pending fresh-device fail-safe —
                    // recover just restored the identity directly.
                    pendingRecovery.set(null)
                    mutableRestoreNotice.value = null
                    // A new password was just chosen; nothing is owed.
                    mutableNewPasswordOwed.value = false

                    // G-4 (ADR-0016) emit path — now DORMANT per
                    // ADR-0017. With a phrase-seeded AccountIdentity, a
                    // routine recover does NOT rotate the account key:
                    // the phrase is unchanged, so the new account
                    // signature pubkey EQUALS the old one. We compare
                    // them explicitly and, when equal (the only case on
                    // a routine recover), SKIP the supersession proof
                    // mint + upload entirely and re-publish the bundle
                    // proof-less. "old == new account pubkey => skip" is
                    // the load-bearing ADR-0017 emit invariant.
                    republishBundleAfterRecover(
                        accountIdB64 = accountIdB64,
                        accountId = accountIdBytes,
                        accountIdentitySeed = accountIdentitySeed,
                    )

                    // Post-recover backup baseline: an envelope carrying
                    // what the restore just merged (contacts, the folded
                    // synced state, the conversations' ids), so the next
                    // restore sees the same state. Best-effort.
                    //
                    // NOT after a failed fetch: the restore is still
                    // pending, the server may hold a backup this device
                    // has not seen, and a baseline would replace it
                    // before the next landing's attempt could read it.
                    if (restoreOutcome != me.lakko.app.backup.BackupRestoreOutcome.FETCH_FAILED) {
                        bootstrapBackupBestEffort(
                            accountId = accountIdBytes,
                            accountIdB64 = accountIdB64,
                            exportKey = result.exportKey,
                            sessionToken = result.sessionToken,
                            phrase = canonicalPhrase,
                            context = "recover",
                            // ADR-0058 — the merged folded state, or this
                            // baseline would drop it from the backup.
                            syncedState =
                                me.lakko.app.devices.sync.DeviceGroupSyncRepository.backupSyncedStateBytes(
                                    applicationContext,
                                    accountIdB64,
                                ),
                        )
                    }
                    // 1.20d — best-effort push subscribe.
                    subscribePushBestEffort("recover")
                } finally {
                    result.exportKey.fill(0)
                }
            }
        } finally {
            // BIP39 seed is the highest-value secret we touch in
            // this flow — wipe before GC even thinks about it.
            seed.fill(0)
            // ADR-0017: wipe the private phrase-seed copy ONLY when it
            // was not handed into the live IdentitySecrets (an early
            // throw). On success the IdentitySecrets owns it and
            // clearIdentitySecrets() wipes it on logout / forgetDevice.
            if (!seedHandedOff) {
                accountIdentitySeed.fill(0)
            }
        }
    }

    /**
     * ADR-0018 factor (c) — recover ACCESS with a TOTP authenticator
     * code. Mirror of `apps/web/src/auth/AuthContext.tsx::recoverWithTotp`.
     *
     * ACCESS only: the server verifies the 6-digit code against the
     * previously-enrolled secret and issues the session triple. There
     * is NO password, hence NO OPAQUE export key — `exportKey` is the
     * EMPTY array on every path here (the [completeFromDeviceRestore]
     * convention). Identity acquisition runs the ADR-0017 state
     * machine:
     *
     *   * **Warm same-device case** — a cached AccountIdentity
     *     (phrase) seed exists: finish the session directly. ALSO
     *     ensure the [DeviceKeyStore] rehydration existence-gate
     *     passes — with no password there is no export key to derive
     *     a device root key from, so when none exists we bootstrap it
     *     from the identity seed (best-effort; on Android nothing is
     *     wrapped under the device key, it is purely the gate).
     *   * **Cold fresh-device case** — no cached seed: park a
     *     [PendingRecovery] (exportKey EMPTY) and flip to
     *     [AuthState.NeedsRecoveryPhrase]; [provideRecoveryPhrase] /
     *     [completeFromPairing] complete the identity restore (and
     *     bootstrap the device key from the VERIFIED seed).
     *
     * @throws AuthClientArgError on a blank username, a name failing the
     *         username rule, or a malformed code. An unknown name is not
     *         told apart: it fails as a wrong code (ADR-0054 S5).
     * @throws AuthHttpError 401 on a wrong/expired/replayed code
     *         (enumeration-safe), 429 under lockout, 503 when TOTP is
     *         disabled server-side.
     * @throws AuthNetworkError on transport failure.
     */
    public suspend fun recoverWithTotp(username: String, code: String): Unit =
        landingOrSuspended(username) { recoverWithTotpLanding(username, code) }

    private suspend fun recoverWithTotpLanding(username: String, code: String) {
        val trimmed = username.trim()
        if (trimmed.isEmpty()) {
            throw AuthClientArgError(
                "enter the username of the account to recover",
                me.lakko.app.l10n.UiText("recovery.username_required_to_recover"),
            )
        }
        // ADR-0054 S5 - the code goes with the login handle of the name; the
        // account id comes back in the response. No lookup before a session.
        val start = signInStart()
        val (named, result) = authClientFactory().use { client ->
            signInByName(
                cached = null,
                typed = trimmed,
                source = loginHandleSource,
                call = {
                    client.totpRecover(it.handle, code, landingDeviceId(candidateAccount(trimmed), start.wipes))
                        .bound(start.wipes)
                },
                sessionTokenOf = { it.sessionToken },
                rebind = ::rebindLoginHandleInBackground,
            )
        }
        start.standDownIfOvertaken()
        val accountIdBytes = result.accountId
        val accountIdB64 = base64Encode(accountIdBytes)
        val resolvedUsername = named.username

        mutableRestoreNotice.value = null
        // An authenticator code signs in and proves nothing more (UX 17.1):
        // a proof held for another account goes, none is minted.
        freshAuth.onSignInWithoutProof(accountIdB64)
        sessionLandingKind = SessionLanding.Authenticator
        // A forgot-password route: the new-password step is owed once this
        // device holds the keys.
        mutableNewPasswordOwed.value = true
        // Shared ADR-0018 ACCESS-only landing (warm cached-seed finish
        // OR cold fail-safe park).
        landAfterAccessRecovery(
            username = resolvedUsername,
            accountIdBytes = accountIdBytes,
            accountIdB64 = accountIdB64,
            session = result.session,
            pushContext = "totp-recover",
            wipes = start.wipes,
        )
    }

    // -----------------------------------------------------------------
    // Three words from the phrase, checked on this device
    // -----------------------------------------------------------------

    /**
     * The account "Three words from your phrase" can sign in on this device,
     * or `null` when the route is not offered here. A LOCAL fact
     * ([offersThreeWords]): an account is cached on this device with a
     * username, the device holds both its recovery phrase and its keys, and
     * the route is not suspended.
     * No server is asked, so the answer leaks nothing about any account.
     * Opens Keystore-backed stores: call it off the main thread.
     */
    public fun threeWordsAccount(): ThreeWordsAccount? =
        threeWordsContext()?.let { ThreeWordsAccount(it.accountIdB64, it.username) }

    private class ThreeWordsContext(val accountIdB64: String, val username: String, val phrase: String)

    private fun threeWordsContext(): ThreeWordsContext? {
        val cached = sessionStore.load() ?: return null
        val phrase = DevicePhrase.read(applicationContext, cached.accountIdB64)
        val keysOnDevice = holdsKeys(cached.accountIdB64)
        val offered = offersThreeWords(
            cachedUsername = cached.username,
            phraseOnDevice = phrase != null,
            keysOnDevice = keysOnDevice,
            suspended = threeWordsBudgetStore.isSuspended(cached.accountIdB64),
            // ADR-0075 - only a phrase-protected account has words the
            // person was ever shown.
            phraseSaved = protectionStore.phraseSaved(cached.accountIdB64),
        )
        if (phrase == null || !offered) return null
        return ThreeWordsContext(cached.accountIdB64, cached.username, phrase)
    }

    /**
     * Whether this device "holds the keys" of [accountIdB64]: a stored
     * device key exists for the account AND a cached 64-byte AccountIdentity
     * seed is readable. Decided here for every route that asks.
     */
    private fun holdsKeys(accountIdB64: String): Boolean = try {
        val deviceKey = deviceKeyStore.getDeviceKey(applicationContext, accountIdB64)
        if (deviceKey == null) {
            false
        } else {
            deviceKey.fill(0)
            val seed = AccountIdentitySeedStore.getAccountIdentitySeed(applicationContext, accountIdB64)
            val present = seed != null && seed.size == ACCOUNT_IDENTITY_SEED_LENGTH
            seed?.fill(0)
            present
        }
    } catch (cause: Throwable) {
        Log.w("lakko-auth", "reading the keys stored on this device failed", cause)
        false
    }

    /** Whether the three-word route is suspended on this device for the
     *  signed-in account (Settings > Security > Recovery). */
    public fun threeWordsSuspended(): Boolean {
        val accountIdB64 = signedInAccountIdB64() ?: return false
        return threeWordsBudgetStore.isSuspended(accountIdB64)
    }

    /** The three-word budget of [accountIdB64] as stored on this device. */
    public fun threeWordsBudget(accountIdB64: String): ThreeWordsBudget =
        threeWordsBudgetStore.load(accountIdB64)

    /** Record one miss at [nowMs] and return the budget after it. */
    public fun recordThreeWordsMiss(accountIdB64: String, nowMs: Long): ThreeWordsBudget {
        val next = afterMiss(threeWordsBudgetStore.load(accountIdB64), nowMs)
        threeWordsBudgetStore.save(accountIdB64, next)
        return next
    }

    /**
     * Three words, checked locally like a wallet does. [positions] are the
     * three word numbers the form drew (`phraseCheckRandomPositions`) and
     * `words[i]` answers `positions[i]`. The words are compared with the
     * phrase this device holds; no server takes part in the check and none
     * stores anything about it.
     *
     * Returns `false` on wrong words (nothing is sent anywhere; the form
     * counts the miss). On a match the device signs in with what it already
     * holds: the recovery login run from the seed of the stored phrase, which
     * yields a session without replacing the password. It then lands through
     * the shared sign-in-only landing with the new-password step owed, clears
     * the budget and returns `true`.
     *
     * @throws AuthClientArgError when the route is not offered here, or the
     *   name answered for another account than the cached one.
     * @throws AuthHttpError `401` when the stored phrase is no longer the
     *   account's recovery credential, `429`, `503`.
     * @throws AuthNetworkError on a transport failure.
     */
    public suspend fun recoverWithThreeWords(positions: ByteArray, words: List<String>): Boolean {
        var landed = true
        landingOrSuspended(threeWordsContext()?.username) { landed = recoverWithThreeWordsLanding(positions, words) }
        return landed
    }

    private suspend fun recoverWithThreeWordsLanding(positions: ByteArray, words: List<String>): Boolean {
        val found = threeWordsContext() ?: throw AuthClientArgError(
            "three words are not available on this device",
            me.lakko.app.l10n.UiText("recovery.words.error.unavailable"),
        )
        // Trims and lower-cases; a wrong or unknown word is `false`.
        val seed = RecoveryMnemonic.fromPhrase(found.phrase).use { mnemonic ->
            if (!phraseCheckWords(mnemonic, positions, words)) return false
            mnemonic.toSeed()
        }
        try {
            // The words matched. Sign in with what this device already holds;
            // the password is left as it is ("Choose a new password" follows).
            val start = signInStart()
            val (named, result) = authClientFactory().use { client ->
                signInByName(
                    cached = null,
                    typed = found.username,
                    source = loginHandleSource,
                    call = { named ->
                        try {
                            // This device holds the account (its phrase): the
                            // id is known before the request.
                            client.recoveryLogin(named.handle, seed, landingDeviceId(found.accountIdB64, start.wipes)).bound(start.wipes)
                        } catch (cause: Throwable) {
                            if (cause is kotlinx.coroutines.CancellationException) throw cause
                            throw afterRefusedRecoveryLogin(found.accountIdB64, cause)
                        }
                    },
                    sessionTokenOf = { it.sessionToken },
                    rebind = ::rebindLoginHandleInBackground,
                )
            }
            val accountIdB64 = base64Encode(result.accountId)
            if (accountIdB64 != found.accountIdB64) {
                // The name answered for another account than the one cached
                // here. Adopt nothing.
                throw AuthClientArgError(
                    "the recovery sign-in answered for another account",
                    me.lakko.app.l10n.UiText("recovery.words.error.rejected"),
                )
            }
            start.standDownIfOvertaken()
            mutableRestoreNotice.value = null
            mutableNewPasswordOwed.value = true
            // The words were checked on this device a moment ago: that is
            // what unlocks "Choose a new password" (brief item 7).
            wordsCheckedAtMs[accountIdB64] = System.currentTimeMillis()
            freshAuth.onSignInWithoutProof(accountIdB64)
            sessionLandingKind = SessionLanding.Other
            landAfterAccessRecovery(
                username = named.username,
                accountIdBytes = result.accountId,
                accountIdB64 = accountIdB64,
                session = result.session,
                pushContext = "three-words",
                wipes = start.wipes,
            )
            threeWordsBudgetStore.clear(accountIdB64)
            return true
        } finally {
            seed.fill(0)
        }
    }

    /**
     * The recovery login made with the seed of the stored phrase failed with
     * [cause]. Applies [storedPhraseVerdict] and returns what to throw:
     *
     *   - refused as invalid credentials and nothing owed: the three-word
     *     route is suspended for the account on this device (a persisted
     *     marker) and its budget cleared, so the row is no longer offered.
     *     NOTHING is deleted: a refusal is not proof that the phrase is
     *     stale. The phrase store, the identity seed, the device key and
     *     the MLS state are untouched; Settings keeps showing the phrase.
     *   - anything else (offline, `429`, `503`, ...): nothing changes and
     *     [cause] goes on unchanged.
     */
    private fun afterRefusedRecoveryLogin(accountIdB64: String, cause: Throwable): Throwable =
        when (storedPhraseVerdict(recoveryLoginFailureKind(cause))) {
            StoredPhraseVerdict.Keep -> cause
            StoredPhraseVerdict.SuspendThreeWords -> {
                Log.w("lakko-auth", "the recovery sign-in with the stored phrase was refused; three words suspended")
                threeWordsBudgetStore.suspend(accountIdB64)
                ThreeWordsSuspendedError(cause)
            }
        }


    // -----------------------------------------------------------------
    // ADR-0075: the recovery email, the account's protection, its notices
    // -----------------------------------------------------------------

    private fun deviceLanguageTag(): String? =
        me.lakko.app.l10n.Localization.strings.value.language.takeIf { it.isNotBlank() }

    /** Whether this server can mail a recovery code (anonymous). `false`
     *  when it cannot be asked. */
    public suspend fun mailAvailable(): Boolean = try {
        authClientFactory().use { it.recoveryEmailAvailable() }
    } catch (cause: Throwable) {
        if (cause is kotlinx.coroutines.CancellationException) throw cause
        false
    }

    /**
     * Whether the account's owner saved the recovery phrase, read from the
     * account's PUBLISHED protection: its seal announcement at the directory
     * lists a phrase seal (ADR-0075, amended 2026-11-26: the server keeps no
     * flag). The flag is kept; a failure leaves it as last learned and
     * answers `null`.
     */
    private suspend fun learnPhraseSaved(accountIdB64: String, accountIdBytes: ByteArray): Boolean? = try {
        val read = readPublishedSeals(accountIdBytes)
        // Walk of 2026-11-28: a row with no announcement for its keys lists
        // no phrase seal, so no phrase is saved; it read as "not known" and
        // the restore prompt offered the phrase row to an account that never
        // saved one. Only a directory that could not be read (or no row)
        // keeps the row.
        when (val saved = phraseSavedFromPublished(rowPresent = read != null, announcement = read?.second)) {
            null -> null
            else -> {
                protectionStore.setPhraseSaved(accountIdB64, saved)
                saved
            }
        }
    } catch (cause: Throwable) {
        if (cause is kotlinx.coroutines.CancellationException) throw cause
        Log.w("lakko-auth", "the account's published protection was not read: ${cause.javaClass.simpleName}")
        null
    }

    /**
     * "Restore your keys" (UX section 8): whether the account that is signed
     * in without keys saved its phrase (the phrase row is drawn only then).
     * `null` when nothing is parked or the directory could not be asked (the
     * row is then kept).
     */
    public suspend fun restoreKeysPhraseSaved(): Boolean? {
        val pending = pendingRecovery.get() ?: return null
        return learnPhraseSaved(pending.accountIdB64, pending.accountIdBytes)
    }

    /** Whether new words are shown on this device after its account's keys
     *  changed (ADR-0075: only to an account whose phrase is saved). */
    public fun showsNewWordsHere(): Boolean = showsNewWords(phraseProtected())

    /** Whether the account's phrase is saved, as last learned (a local flag
     *  of the account's published protection: the three-word surfaces read
     *  it). */
    public fun phraseProtected(): Boolean {
        val accountIdB64 = signedInAccountIdB64()
            ?: pendingFreshPhrase.get()?.accountIdB64
            ?: sessionStore.load()?.accountIdB64
            ?: return false
        return protectionStore.phraseSaved(accountIdB64)
    }

    /** Read `GET /recovery-email` and the passkey list for the signed-in
     *  account, publish its seal announcement when one is due, and fetch the
     *  notices waiting for this device. Best effort; every failure is
     *  retried at the next landing or when Settings opens. */
    private suspend fun refreshAccountProtection(accountIdB64: String) {
        try {
            resumeOwedRename(accountIdB64)
            refreshRecoveryEmail()
            refreshAccountFactors()
            announceSealsBestEffort("landing")
            fetchAccountNotices(accountIdB64)
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "account protection not read: ${cause.javaClass.simpleName}")
        }
    }

    /**
     * `GET /recovery-email` for the signed-in account; updates
     * [recoveryEmail]. `null` when there is no session or the server could
     * not be asked (the last answer stays).
     */
    public suspend fun refreshRecoveryEmail(): RecoveryEmailStatus? {
        // The live secrets, not the auth state: a landing publishes its
        // secrets a moment before the state flips.
        val accountIdB64 = mutableIdentitySecrets.value?.let { base64Encode(it.accountId) } ?: return null
        val token = sessionTokenProvider.current() ?: return null
        val status = try {
            authClientFactory().use { it.recoveryEmailStatus(token) }
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "recovery email status not read: ${cause.javaClass.simpleName}")
            return null
        }
        if (!secretsAreFor(accountIdB64)) return null
        mutableRecoveryEmail.value = status
        return status
    }

    /**
     * The account's three second ways in (UX 19.1c): `GET /recovery-email`
     * as last read and the passkey list. Updates [accountFactors]; `null`
     * (and no change) when either could not be read. The landing rule
     * ([factorStepRequired]) reads the flow.
     */
    public suspend fun refreshAccountFactors(): AccountFactors? {
        val accountIdB64 = mutableIdentitySecrets.value?.let { base64Encode(it.accountId) } ?: return null
        val status = mutableRecoveryEmail.value ?: refreshRecoveryEmail()
        val hasPasskey = accountHasPasskey()
        val factors = accountFactors(status, hasPasskey) ?: return null
        if (!secretsAreFor(accountIdB64)) return null
        mutableAccountFactors.value = factors
        return factors
    }

    // ---- ADR-0101 section 10: the account's seal announcement -------------

    /** The core's seal functions; a test swaps a fake in. */
    @Volatile
    internal var sealCore: SealCore = NativeSealCore

    /**
     * The account's row at the directory with its CURRENT seal announcement,
     * decoded and verified under the row's own key (both are public; anyone
     * may read them). `null` when the account has no row; the view is `null`
     * when the row carries no announcement that verifies.
     */
    private suspend fun readPublishedSeals(
        accountIdBytes: ByteArray,
    ): Pair<me.lakko.app.discovery.IdentityFetchResponse, SealAnnouncementView?>? {
        val bundle = discoveryClientFactory().use { it.identityFetch(accountIdBytes) } ?: return null
        val key = base64Decode(bundle.signature_pubkey)
        val view = bundle.reset_seals?.takeIf { it.isNotEmpty() }?.let { sealCore.open(base64Decode(it), key) }
        return bundle to view
    }

    /** The tags of the account's passkeys now, or `null` when the list could
     *  not be read. */
    private suspend fun livePasskeyTags(): Set<String>? {
        val token = sessionTokenProvider.current() ?: return null
        return try {
            WebauthnClient().use { client ->
                client.setSessionToken(token)
                client.listCredentials().credentials.mapNotNullTo(HashSet()) { credential ->
                    me.lakko.app.webauthn.base64UrlOrNull(credential.credentialIdB64)?.let(sealCore::passkeyTagHex)
                }
            }
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            null
        }
    }

    /**
     * Publish the account's seal announcement when it is due (ADR-0101
     * section 10): at every landing of a device that holds the account keys,
     * after the password changed on it, after a passkey was added or
     * removed, after a phrase was saved, after a rotation and after a reset.
     * Only a device with the keys announces (the announcement is signed by
     * the account key). Returns what happened; throws what the directory
     * threw.
     *
     * [withPhrase] is the phrase being saved now ([savePhraseKeepingKeys]):
     * the phrase seal is added although the local flag is not set yet.
     */
    private suspend fun announceSeals(reason: String, withPhrase: Boolean = false): AnnounceOutcome =
        sealAnnounceMutex.withLock {
            val secrets = mutableIdentitySecrets.value ?: throw AuthClientArgError("not signed in")
            val accountIdB64 = base64Encode(secrets.accountId)
            // A reset's or a rotation's publish comes first: until it landed
            // the directory's row is not this key's.
            if (publishOwed()) return@withLock AnnounceOutcome.NotThisKey
            val pair = sessionTokenProvider.peek() ?: secrets.session
            val core = sealCore
            val accountSeed = secrets.accountIdentitySeed.copyOf()
            try {
                val accountKey = Identity.fromSeed(accountSeed).use { it.signaturePublicKey() }
                val exportKey = try {
                    ExportKeyStore.getExportKey(applicationContext, accountIdB64)
                } catch (_: Throwable) {
                    null
                }
                val phrase = if (withPhrase || protectionStore.phraseSaved(accountIdB64)) {
                    DevicePhrase.read(applicationContext, accountIdB64)
                } else {
                    null
                }
                if (withPhrase && phrase == null) throw AuthClientArgError("this device holds no phrase to save")
                val material = try {
                    SealMaterial(
                        passwordPkB64 = exportKey?.let { core.entryOf(SealSecret.Password(it)).sealPkB64 },
                        phrasePkB64 = phrase?.let { core.entryOf(SealSecret.Phrase(it)).sealPkB64 },
                        newPasskeys = pendingPasskeySealsOf(accountIdB64),
                        livePasskeyTagsHex = livePasskeyTags(),
                        passwordFromThisRun = ExportKeyStore.producedThisRun(accountIdB64),
                    )
                } finally {
                    exportKey?.fill(0)
                }
                val directory = object : SealDirectoryPorts {
                    override suspend fun fetchOwn(): OwnSealBundle? =
                        discoveryClientFactory().use { it.identityFetch(secrets.accountId) }?.let { bundle ->
                            OwnSealBundle(
                                signaturePubkey = base64Decode(bundle.signature_pubkey),
                                keyGeneration = bundle.key_generation,
                                resetSeals = bundle.reset_seals?.takeIf { it.isNotEmpty() }?.let { base64Decode(it) },
                                previousResetSeals = bundle.previous_reset_seals?.takeIf { it.isNotEmpty() }
                                    ?.let { base64Decode(it) },
                            )
                        }

                    override suspend fun upload(announcement: ByteArray) {
                        val token = sessionTokenProvider.current() ?: pair.accessToken
                        val discovery = discoveryClientFactory()
                        try {
                            discovery.setSessionToken(token)
                            Identity.fromSeed(accountSeed).use { identity ->
                                discovery.uploadIdentityBundle(
                                    accountId = secrets.accountId,
                                    signaturePubkey = identity.signaturePublicKey(),
                                    x25519Pubkey = identity.x25519PublicKey(),
                                    x25519Binding = uniffi.lakko_ffi_uniffi.signX25519Binding(identity),
                                    resetSeals = announcement,
                                )
                            }
                        } catch (err: me.lakko.app.discovery.DiscoveryHttpError) {
                            if (err.status == SEAL_HTTP_CONFLICT && err.code == RESET_SEALS_STALE) throw SealAnnouncementStale()
                            throw err
                        } finally {
                            discovery.close()
                        }
                    }
                }
                val outcome = announceSeals(
                    account = SealAccount(
                        accountId = secrets.accountId,
                        accountKey = accountKey,
                        accountSeed = accountSeed,
                        keyGeneration = pair.keyGeneration,
                    ),
                    material = material,
                    core = core,
                    directory = directory,
                    seqFloor = sealStateStore.seqFloor(accountIdB64),
                    nowMs = System.currentTimeMillis(),
                )
                val view = when (outcome) {
                    is AnnounceOutcome.Published -> outcome.view
                    is AnnounceOutcome.Current -> outcome.view
                    AnnounceOutcome.NoPasswordSeal, AnnounceOutcome.NotThisKey -> null
                }
                if (view != null && secretsAreFor(accountIdB64)) {
                    // UX 19.5: "A recovery phrase was saved for your
                    // account.", read off the account's published protection
                    // on the devices that did not save it.
                    if (phraseSavedElsewhere(sealStateStore.view(accountIdB64), view, savedHere = withPhrase)) {
                        mutableAccountNotices.value = mutableAccountNotices.value + AccountNotice(
                            id = -view.seq,
                            kind = AccountNoticeKind.PhraseSaved,
                            atMs = view.issuedAtMs,
                        )
                    }
                    sealStateStore.keep(accountIdB64, view)
                    mutableSealView.value = view
                    // What "a phrase is saved" means: the announcement lists it.
                    protectionStore.setPhraseSaved(accountIdB64, view.phrase != null)
                    // Announced now: nothing is pending for these passkeys.
                    val announcedTags = view.passkeys.mapTo(HashSet()) { it.tagHex }
                    pendingPasskeySeals.computeIfPresent(accountIdB64) { _, held ->
                        held.filterNot { it.tagHex in announcedTags }.takeIf { it.isNotEmpty() }
                    }
                    sealStateStore.keepPendingPasskeys(
                        accountIdB64,
                        sealStateStore.pendingPasskeys(accountIdB64).filterNot { it.tagHex in announcedTags },
                    )
                    evaluatePasswordOnlyDialog(accountIdB64, view)
                }
                if (outcome is AnnounceOutcome.Published) {
                    Log.i("lakko-auth", "ADR-0101: the account's seal announcement was published ($reason)")
                }
                if (outcome == AnnounceOutcome.NoPasswordSeal) {
                    // Said, so a missing announcement is never silent: the
                    // next reset of this account would be unsealed.
                    Log.w("lakko-auth", "ADR-0101: no password seal to announce yet ($reason); waiting for a password sign-in")
                }
                outcome
            } finally {
                accountSeed.fill(0)
            }
        }

    /** [announceSeals], never throwing: a failure is retried at the next
     *  landing. Then the owned-channels locks follow the same facts. */
    private suspend fun announceSealsBestEffort(reason: String) {
        try {
            announceSeals(reason)
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "the account's seal announcement was not published ($reason): ${cause.javaClass.simpleName}")
        }
        try {
            ownedChannelsDuty?.invoke(reason)
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "the owned-channels locks were not refreshed ($reason): ${cause.javaClass.simpleName}")
        }
    }

    /**
     * ADR-0101 section 7: told whenever the facts the owned-channels locks
     * hang on may have changed (a landing, a password learned or changed, a
     * passkey added or removed, a reset published). Set by the app root,
     * which owns the channel state.
     */
    @Volatile
    public var ownedChannelsDuty: (suspend (reason: String) -> Unit)? = null

    /**
     * ADR-0101 section 10 "The account's own devices": the verdict on this
     * account's own reset made elsewhere, from the key this device holds, its
     * session's generation and the highest announcement number it has seen.
     * Wired by the activity to the contacts client (the same rule a contact
     * runs); `null` until wired, which keeps the recall (the old behaviour).
     */
    @Volatile
    public var ownResetVerdict: (
        suspend (accountId: ByteArray, heldKeyB64: String, acceptedGeneration: Long, seqFloor: Long) -> me.lakko.app.contacts.ResetVerdict
    )? = null

    /** A passkey was added on this device and gave a seal key: announce it
     *  (ADR-0101 section 10). [entry] is public; the PRF output stays with
     *  the caller. `true` when the announcement now lists it. */
    public suspend fun announcePasskeySeal(entry: SealEntryView): Boolean {
        val accountIdB64 = signedInAccountIdB64() ?: return false
        pendingPasskeySeals.merge(accountIdB64, listOf(entry)) { held, added ->
            (held.filterNot { h -> added.any { it.tagHex == h.tagHex } } + added)
        }
        // Kept (public) until announced, so a failed announce is retried at
        // the next landing after a restart too (alignment 2026-11-27, C).
        sealStateStore.keepPendingPasskeys(
            accountIdB64,
            sealStateStore.pendingPasskeys(accountIdB64).filterNot { it.tagHex == entry.tagHex } + entry,
        )
        return try {
            when (val outcome = announceSeals("passkey-added")) {
                is AnnounceOutcome.Published -> entry in outcome.view.entries
                is AnnounceOutcome.Current -> entry in outcome.view.entries
                else -> false
            }
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "a passkey's seal was not announced: ${cause.javaClass.simpleName}")
            false
        }
    }

    /**
     * A passkey of this account just gave its seal secret on this device (at
     * creation, or at "Restore keys with this passkey"): announce its seal
     * key and have its owned-channels lock made (ADR-0101 sections 7 and
     * 10). `true` when the account's announcement now lists it, so the
     * passkey keeps the chats. [sealPrfOutput] is not kept by this call
     * beyond the lock that is made from it; never throws but for
     * cancellation.
     */
    public suspend fun adoptPasskeySeal(credentialIdB64Url: String, sealPrfOutput: ByteArray?): Boolean {
        if (sealPrfOutput == null) return false
        val accountIdB64 = signedInAccountIdB64() ?: return false
        val credentialId = try {
            base64UrlDecodeNoPad(credentialIdB64Url)
        } catch (_: Throwable) {
            return false
        }
        val entry = passkeySealEntry(sealPrfOutput, credentialId) ?: return false
        me.lakko.app.channels.OwnedChannelsRuntime.passkeyAdded(accountIdB64, entry.tagHex, sealPrfOutput, applicationContext)
        return announcePasskeySeal(entry)
    }

    /** A passkey was removed, or the password changed on this device: the
     *  announcement and the locks follow. Best effort. */
    public suspend fun refreshSealsAfter(reason: String) {
        if (mutableIdentitySecrets.value == null) return
        mutableAccountFactors.value = null
        refreshAccountFactors()
        announceSealsBestEffort(reason)
    }

    /**
     * ADR-0101 section 7: `S`, the server half of the owned-channels
     * password lock, as the sign-up's answer carried it. Kept under the
     * device key until the first channel pass put it under the keys lock,
     * then removed. Wiped here. Never throws.
     */
    private fun keepOwnedChannelsSecret(accountIdB64: String, serverHalf: ByteArray?) {
        if (serverHalf == null) return
        try {
            me.lakko.app.channels.OwnedChannelsRuntime.keepServerHalf(applicationContext, accountIdB64, serverHalf)
        } finally {
            serverHalf.fill(0)
        }
    }

    /** The seal key entry a passkey's PRF output gives (ADR-0101 section
     *  10), or `null` when the core refuses it. */
    public fun passkeySealEntry(prfOutput: ByteArray, credentialId: ByteArray): SealEntryView? = try {
        sealCore.entryOf(SealSecret.Passkey(prfOutput, credentialId))
    } catch (_: Throwable) {
        null
    }

    /** Whether the announcement as last read lists a seal for the passkey
     *  [credentialId]: it keeps the chats (UX 19.1d). `null` when no
     *  announcement was read. */
    public fun passkeyKeepsChats(credentialId: ByteArray): Boolean? {
        val view = mutableSealView.value ?: return null
        val tag = try {
            sealCore.passkeyTagHex(credentialId)
        } catch (_: Throwable) {
            return null
        }
        return view.passkeys.any { it.tagHex == tag }
    }

    /** UX 19.1d, place 3: the once-per-device dialog, the first time the app
     *  opens after a sign-in on a device, never after a key reset. */
    private fun evaluatePasswordOnlyDialog(accountIdB64: String, view: SealAnnouncementView) {
        // F6 (2026-11-29) — while the "Protect your account" step is owed it
        // shows the notice itself; its `Continue` spends the dialog.
        if (mutableProtectStepOwed.value) {
            mutablePasswordOnlyDialog.value = false
            return
        }
        val hasFactor = mutableAccountFactors.value?.any ?: return
        mutablePasswordOnlyDialog.value = passwordOnlyDialogDue(
            noticeShown = passwordOnlyNoticeShown(hasFactor, view.keptBy),
            shownBefore = protectionStore.passwordOnlyDialogShown(accountIdB64),
            afterKeyReset = mutableResetThisSession.value,
        )
    }

    private suspend fun fetchAccountNotices(accountIdB64: String) {
        val token = sessionTokenProvider.current() ?: return
        val cursor = noticeStore.cursor(accountIdB64)
        noticeStore.pruneOwn(accountIdB64, System.currentTimeMillis())
        val rows = mutableListOf<WireAccountNotice>()
        // A device with no cursor asks by time (the last 30 days) once, then
        // pages by the cursor the answer gives.
        val first = noticeQuery(cursor, System.currentTimeMillis())
        var after: Long? = first.after
        var sinceMs: Long? = first.sinceMs
        var nextAfter = cursor ?: 0L
        authClientFactory().use { client ->
            repeat(NOTICE_MAX_PAGES) {
                val page = client.accountNotices(token, after, sinceMs)
                sinceMs = null
                rows += page.notices.map { WireAccountNotice(id = it.id, kind = it.kind, atMs = it.at_ms) }
                nextAfter = maxOf(nextAfter, page.next_after)
                if (!page.more) return@use
                after = page.next_after
            }
        }
        val selection = selectAccountNotices(rows, nextAfter, cursor, noticeStore.ownActions(accountIdB64))
        noticeStore.setCursor(accountIdB64, selection.cursor)
        noticeStore.clearOwn(accountIdB64, selection.spentOwn)
        if (!secretsAreFor(accountIdB64) || selection.show.isEmpty()) return
        mutableAccountNotices.value = mutableAccountNotices.value + selection.show
    }

    /** The notice was answered (`It was me`, `OK`, or `It was not me`). */
    public fun dismissAccountNotice(id: Long) {
        mutableAccountNotices.value = mutableAccountNotices.value.filterNot { it.id == id }
    }

    /**
     * `It was not me` on a password / opened-by-email notice (UX 19.6): this
     * device holds the keys, so the new-password form asks nothing else for
     * the next ten minutes. Only a device with the account's keys.
     */
    public fun unlockPasswordChangeAfterNotice() {
        val accountIdB64 = signedInAccountIdB64() ?: return
        if (!canReplacePassword()) return
        noticePasswordUnlockUntilMs[accountIdB64] = System.currentTimeMillis() + FRESH_AUTH_WINDOW_MS
    }

    /**
     * `Continue` on the "Protect your account" step (UX 19.1a): the only way
     * off it, and only once the account has one of the three. `false` (and
     * the step stays) while it has none, or while that could not be read.
     */
    public suspend fun finishProtectStep(): Boolean {
        val accountIdB64 = signedInAccountIdB64() ?: return false
        val factors = refreshAccountFactors() ?: mutableAccountFactors.value
        if (factors?.any != true) return false
        protectionStore.setProtectStepOwed(accountIdB64, false)
        mutableProtectStepOwed.value = false
        // Fix 2026-11-29 (F6) — the step carries the notice "Your chats
        // depend on your password" itself (19.1d, its place on the step), so
        // the once-per-device dialog for this sign-in is spent here: before
        // it the dialog opened right after `Continue` with the same words.
        protectionStore.markPasswordOnlyDialogShown(accountIdB64)
        mutablePasswordOnlyDialog.value = false
        // ADR-0101 section 10: a sign-up's landing can run before the
        // account's first directory row exists, and then announces nothing.
        // By `Continue` the row is there: the account leaves the step with
        // its protection published (the password seal at least), in the
        // background so the app is not kept waiting.
        pushScope.launchBound(accountBinding) {
            if (signedInAccountIdB64() == accountIdB64) announceSealsBestEffort("protect-step")
        }
        return true
    }

    /** The once-per-device dialog of UX 19.1d was closed (`Not now`, or one
     *  of its actions): never shown on this device again. */
    public fun closePasswordOnlyDialog() {
        signedInAccountIdB64()?.let { protectionStore.markPasswordOnlyDialogShown(it) }
        mutablePasswordOnlyDialog.value = false
    }

    /**
     * The last step of "Save a recovery phrase" (UX 19.5, amended
     * 2026-11-26), after the three words passed: publish the account's seal
     * announcement with the phrase seal in it. No key changes: the words are
     * the ones this device already holds. Nothing counts as saved before the
     * announcement landed.
     */
    public suspend fun savePhraseKeepingKeys(): PhraseSavedOutcome {
        val accountIdB64 = signedInAccountIdB64() ?: return PhraseSavedOutcome.Failed
        val outcome = me.lakko.app.auth.savePhraseKeepingKeys(
            object : PhraseKeptPorts {
                override fun proofLive(): Boolean = freshProofLive()

                override suspend fun publishWithPhrase() {
                    when (announceSeals(reason = "phrase-saved", withPhrase = true)) {
                        is AnnounceOutcome.Published, is AnnounceOutcome.Current -> Unit
                        else -> throw AuthClientArgError("the account's protection was not published")
                    }
                }

                override fun storeSaved() {
                    protectionStore.setPhraseSaved(accountIdB64, true)
                }
            },
        )
        return outcome
    }

    /**
     * `POST /totp/enroll/start` for the signed-in account (UX 19.1b): the
     * setup link and the key. An authenticator is one of the reset's
     * factors, so this needs the 17.1 proof.
     *
     * @throws FreshAuthRequired without a live proof (nothing was started).
     */
    public suspend fun totpEnrolStart(): TotpEnrollStartResult {
        val grant = freshGrant() ?: throw FreshAuthRequired()
        val token = sessionTokenProvider.current()
            ?: throw AuthClientArgError("not signed in", me.lakko.app.l10n.UiText("common.error.session_not_ready"))
        return try {
            authClientFactory().use { it.totpEnrollStart(token, grant) }
        } catch (err: AuthHttpError) {
            if (isFreshAuthRequired(err)) {
                dropFreshProof()
                throw FreshAuthRequired()
            }
            throw err
        }
    }

    /** `POST /totp/enroll/finish`: the first code the app showed. On success
     *  the account has an authenticator and the screens read it. */
    public suspend fun totpEnrolFinish(code: String) {
        val grant = freshGrant() ?: throw FreshAuthRequired()
        val token = sessionTokenProvider.current()
            ?: throw AuthClientArgError("not signed in", me.lakko.app.l10n.UiText("common.error.session_not_ready"))
        try {
            authClientFactory().use { it.totpEnrollFinish(token, code, grant) }
        } catch (err: AuthHttpError) {
            if (isFreshAuthRequired(err)) {
                dropFreshProof()
                throw FreshAuthRequired()
            }
            throw err
        }
        noteTotpEnabled()
    }

    /** The account has a confirmed authenticator (set up here, or the
     *  server said "already set up"). */
    public fun noteTotpEnabled() {
        mutableRecoveryEmail.value = mutableRecoveryEmail.value?.copy(totp = true)
        mutableAccountFactors.value = mutableAccountFactors.value?.copy(totp = true)
    }

    /**
     * `POST /recovery-email/enrol/start` for the signed-in account: mail a
     * code to [address]. The address is passed through and kept nowhere.
     *
     * @throws FreshAuthRequired without a live proof (nothing was sent).
     * @throws AuthClientArgError for a guest account (no username).
     */
    public suspend fun recoveryEmailEnrolStart(address: String): RecoveryEmailEnrolStart {
        val session = mutableState.value as? AuthState.Session
            ?: throw AuthClientArgError("not signed in", me.lakko.app.l10n.UiText("common.error.session_not_ready"))
        if (session.account.username.isBlank()) {
            throw AuthClientArgError("a guest has no username", me.lakko.app.l10n.UiText("recovery_email.needs_username"))
        }
        val grant = freshGrant() ?: throw FreshAuthRequired()
        val token = sessionTokenProvider.current()
            ?: throw AuthClientArgError("not signed in", me.lakko.app.l10n.UiText("common.error.session_not_ready"))
        val named = resolveNamedSignIn(null, session.account.username, loginHandleSource)
        return try {
            authClientFactory().use {
                it.recoveryEmailEnrolStart(token, grant, named.handle, address, deviceLanguageTag())
            }
        } catch (err: AuthHttpError) {
            if (isFreshAuthRequired(err)) {
                dropFreshProof()
                throw FreshAuthRequired()
            }
            throw err
        }
    }

    /**
     * `POST /recovery-email/enrol/finish`: the mailed [code]. The address is
     * kept by the account's devices (their synced state), never by the
     * server.
     */
    public suspend fun recoveryEmailEnrolFinish(start: RecoveryEmailEnrolStart, address: String, code: String) {
        val session = mutableState.value as? AuthState.Session
            ?: throw AuthClientArgError("not signed in", me.lakko.app.l10n.UiText("common.error.session_not_ready"))
        val accountIdB64 = session.account.accountIdB64
        val token = sessionTokenProvider.current()
            ?: throw AuthClientArgError("not signed in", me.lakko.app.l10n.UiText("common.error.session_not_ready"))
        val before = mutableRecoveryEmail.value ?: refreshRecoveryEmail()
        val kind = if (before?.enabled == true) AccountNoticeKind.EmailReplaced else AccountNoticeKind.EmailAdded
        noticeStore.markOwn(accountIdB64, kind, System.currentTimeMillis())
        authClientFactory().use { it.recoveryEmailEnrolFinish(token, start.challengeId, code) }
        mutableRecoveryEmail.value = RecoveryEmailStatus(available = true, enabled = true, totp = before?.totp == true)
        mutableAccountFactors.value = (mutableAccountFactors.value ?: AccountFactors(false, before?.totp == true, false))
            .copy(email = true)
        // The confirmed address is kept by the account's devices.
        keepRecoveryAddress(accountIdB64, address)
    }

    /** `DELETE /recovery-email` for the signed-in account.
     *  @throws FreshAuthRequired without a live proof.
     *  @throws AuthHttpError `409 last-factor` ([isLastFactor]) when it is
     *    the account's only second way in: nothing was removed. */
    public suspend fun recoveryEmailRemove() {
        val accountIdB64 = signedInAccountIdB64()
            ?: throw AuthClientArgError("not signed in", me.lakko.app.l10n.UiText("common.error.session_not_ready"))
        val grant = freshGrant() ?: throw FreshAuthRequired()
        val token = sessionTokenProvider.current()
            ?: throw AuthClientArgError("not signed in", me.lakko.app.l10n.UiText("common.error.session_not_ready"))
        noticeStore.markOwn(accountIdB64, AccountNoticeKind.EmailRemoved, System.currentTimeMillis())
        try {
            authClientFactory().use { it.recoveryEmailRemove(token, grant) }
        } catch (err: AuthHttpError) {
            if (isFreshAuthRequired(err)) {
                dropFreshProof()
                throw FreshAuthRequired()
            }
            throw err
        }
        mutableRecoveryEmail.value = mutableRecoveryEmail.value?.copy(enabled = false)
        mutableAccountFactors.value = mutableAccountFactors.value?.copy(email = false)
        keepRecoveryAddress(accountIdB64, null)
    }

    // ---- the devices keep the address (amended 2026-10-13) ----------------

    /**
     * Keep [address] (`null` = removed) in the synced state's register, or
     * park the write until the state is open. The value is never logged.
     */
    private suspend fun keepRecoveryAddress(accountIdB64: String, address: String?) {
        val port = recoveryAddressPort
        val written = try {
            port != null && port.state().ready && secretsAreFor(accountIdB64) && port.write(address).let { true }
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "recovery address not kept: ${cause.javaClass.simpleName}")
            false
        }
        if (written) {
            pendingAddressWrite.set(null)
            mutableRecoveryAddress.value = port?.state()?.address
        } else {
            pendingAddressWrite.set(accountIdB64 to address)
        }
    }

    /**
     * The register changed or became readable (the app root calls this on
     * every emission of the sync runtime's register): a parked write is
     * flushed and Settings is told.
     */
    public suspend fun onRecoveryAddressState() {
        val port = recoveryAddressPort ?: return
        val accountIdB64 = mutableIdentitySecrets.value?.let { base64Encode(it.accountId) }
        if (accountIdB64 == null || !port.state().ready) {
            mutableRecoveryAddress.value = null
            return
        }
        pendingAddressWrite.get()?.let { parked ->
            if (parked.first == accountIdB64) {
                pendingAddressWrite.compareAndSet(parked, null)
                try {
                    port.write(parked.second)
                } catch (cause: Throwable) {
                    if (cause is kotlinx.coroutines.CancellationException) throw cause
                    Log.w("lakko-auth", "parked recovery address not kept: ${cause.javaClass.simpleName}")
                }
            } else {
                pendingAddressWrite.compareAndSet(parked, null)
            }
        }
        val held = port.state().address
        if (held != mutableRecoveryAddress.value) mutableRecoveryAddress.value = held
    }

    // ---- the own-username register and a rename (ADR-0076) ---------------

    private suspend fun writeOwnUsername(accountIdB64: String, username: String) {
        val port = ownUsernamePort
        val written = try {
            port != null && port.state().ready && port.write(username).let { true }
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "own username not written to the register: ${cause.javaClass.simpleName}")
            false
        }
        if (written) pendingUsernameWrite.set(null) else pendingUsernameWrite.set(accountIdB64 to username)
    }

    /**
     * The own-username register changed or became readable (the app root
     * calls this on every emission): a parked write goes first, an account
     * from before the register seeds it once from its marker, and a name
     * that differs from the marker is ADOPTED - the account was renamed on
     * another device ([ownUsernameSync]).
     */
    public suspend fun onOwnUsernameState() {
        val port = ownUsernamePort ?: return
        val session = mutableState.value as? AuthState.Session ?: return
        val accountIdB64 = session.account.accountIdB64
        if (!secretsAreFor(accountIdB64)) return
        val parked = pendingUsernameWrite.get()?.takeIf { it.first == accountIdB64 }?.second
        val action = ownUsernameSync(
            register = port.state(),
            localUsername = session.account.username,
            parked = parked,
            renaming = renaming,
            // Seeding needs auth's word on the local name in THIS session.
            handleConfirmed = loginHandleRebinder.isConfirmed(session.account.username),
        )
        when (action) {
            OwnUsernameSync.Nothing -> if (parked != null && parked == port.state().username) pendingUsernameWrite.set(null)
            is OwnUsernameSync.Flush -> writeOwnUsername(accountIdB64, action.username)
            is OwnUsernameSync.Seed -> writeOwnUsername(accountIdB64, action.username)
            is OwnUsernameSync.Adopt -> adoptUsername(accountIdB64, action.username, renamedElsewhere = true)
        }
        // A register that just became readable may name an account that
        // landed with no username (`UsernamePrompt.kt`).
        if (session.account.username.isBlank()) scheduleUsernamePrompt()
    }

    /** The marker and the live session take [username]; the handle is known
     *  for this session; the app root re-publishes the profile. */
    private fun adoptUsername(accountIdB64: String, username: String, renamedElsewhere: Boolean) {
        val session = mutableState.value as? AuthState.Session ?: return
        if (session.account.accountIdB64 != accountIdB64 || session.account.username == username) return
        sessionStore.save(PersistedSession(accountIdB64 = accountIdB64, username = username))
        sessionTokenProvider.peek()?.let { loginHandleRebinder.markBound(it.accessToken, username) }
        landedState = AuthState.Session(session.account.copy(username = username))
        // A rejoin waiting for a login handle knocks now, not at its next pass.
        me.lakko.app.devices.sync.DeviceGroupSyncRepository.wakeForLoginHandle()
        try {
            onUsernameChanged?.invoke(username, renamedElsewhere)
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "the new username was not re-published: ${cause.javaClass.simpleName}")
        }
    }

    private fun renameRunner(accountIdB64: String): UsernameRenameRunner =
        UsernameRenameRunner(
            accountIdB64 = accountIdB64,
            store = renameStore,
            ports = object : UsernameRenamePorts {
                override suspend fun bind(from: String, to: String) = renameBind(accountIdB64, from, to)

                override suspend fun replace(newUsername: String): ByteArray? {
                    val secrets = mutableIdentitySecrets.value ?: throw AuthClientArgError("not signed in")
                    val token = sessionTokenProvider.current() ?: secrets.sessionToken
                    return accountDirectory.replaceUsername(token, secrets.accountId, newUsername).certificate
                }

                override suspend fun adopt(newUsername: String, certificate: ByteArray?) {
                    val reach = me.lakko.app.reach.ReachManager.get(applicationContext)
                    if (certificate != null) reach.keepUsernameCertificate(certificate) else reach.dropUsernameCertificate()
                    adoptUsername(accountIdB64, newUsername, renamedElsewhere = certificate == null)
                    writeOwnUsername(accountIdB64, newUsername)
                }
            },
            log = { Log.w("lakko-auth", it) },
        )

    /**
     * `PUT /auth/login-handle` moving the account from [from]'s handle to
     * [to]'s, with the grant and, when this device holds the address and the
     * account has a recovery email, the recovery email re-keyed: the address
     * and (no phrase saved) a vault freshly sealed off the main thread under
     * [to]'s handle with a new random salt ([renameRecoveryEmail]).
     */
    private suspend fun renameBind(accountIdB64: String, from: String, to: String) {
        val token = sessionTokenProvider.current() ?: throw AuthClientArgError("not signed in")
        val target = namedHandleOrRefuse(loginHandleSource, to)
        val previous = namedHandleOrRefuse(loginHandleSource, from)
        val status = mutableRecoveryEmail.value ?: refreshRecoveryEmail()
        val address = renameTypedAddress?.takeIf { it.isNotBlank() }
            ?: recoveryAddressPort?.state()?.takeIf { it.ready }?.address
        val factors = mutableAccountFactors.value ?: refreshAccountFactors()
        val plan = renameRecoveryEmail(
            hasRecoveryEmail = status?.enabled == true,
            addressHeld = address != null,
            // Not known reads as "the last one": asking for the address once
            // is cheaper than a change the server refuses.
            emailIsLastFactor = factors == null || (factors.email && !factors.totp && !factors.passkey),
        )
        val carried: LoginHandleRecoveryEmail? = when (plan) {
            RenameRecoveryEmail.None -> null
            RenameRecoveryEmail.Address -> LoginHandleRecoveryEmail(address = address.orEmpty())
            RenameRecoveryEmail.AskAddress -> throw RenameNeedsRecoveryAddress()
        }
        val outcome = try {
            authClientFactory().use {
                it.bindLoginHandle(
                    sessionToken = token,
                    handle = target.handle,
                    freshGrant = freshGrant(),
                    previousHandle = previous.handle,
                    recoveryEmail = carried,
                )
            }
        } catch (err: AuthHttpError) {
            if (isFreshAuthRequired(err)) {
                dropFreshProof()
                throw FreshAuthRequired()
            }
            throw err
        }
        if (outcome == LoginHandleBinding.Taken) {
            throw AuthClientArgError("the username is taken", me.lakko.app.l10n.UiText("auth.signup.error.username_taken"))
        }
        // Never answered for a rename; should it come, nothing was bound.
        if (outcome == LoginHandleBinding.Closed) throw RegistrationClosed()
        // The handle of this session is known: the sync does not ask again.
        loginHandleRebinder.markBound(token, to)
    }

    /**
     * Change the account's username (ADR-0076 section 4): one resumable
     * operation ([UsernameRenameRunner]) - bind the new handle at auth, replace
     * the name at discovery (a refusal binds the old handle back), then the
     * marker, the session state, the register and the re-publish.
     */
    public suspend fun changeUsername(
        newUsername: String,
        /** UX 19.1c: the recovery address typed on the username screen when
         *  the email is the account's last second way in and this device
         *  holds no address. Passed through; kept only by the account's
         *  synced state once the change went through. */
        recoveryAddress: String? = null,
    ): RenameResult {
        val session = mutableState.value as? AuthState.Session
        if (session == null || session.account.username.isBlank() || !secretsAreFor(session.account.accountIdB64)) {
            return RenameResult.Refused(me.lakko.app.l10n.UiText("common.error.session_not_ready"))
        }
        if (freshGrant() == null) {
            return RenameResult.Refused(me.lakko.app.l10n.UiText("common.error.unavailable"), needsProof = true)
        }
        val named = try {
            namedHandleOrRefuse(loginHandleSource, newUsername)
        } catch (err: AuthClientArgError) {
            return RenameResult.Refused(err.text ?: me.lakko.app.l10n.UiText("username.error.unknown"))
        }
        renaming = true
        renameTypedAddress = recoveryAddress?.trim()?.takeIf { it.isNotEmpty() }
        return try {
            val result = renameRunner(session.account.accountIdB64).start(session.account.username, named.username)
            // The typed address moved with the name: the devices keep it.
            if (result is RenameResult.Done) {
                renameTypedAddress?.let { keepRecoveryAddress(session.account.accountIdB64, it) }
            }
            result
        } finally {
            renameTypedAddress = null
            renaming = false
        }
    }

    /** The address typed for the rename in flight ([changeUsername]). Memory
     *  only, cleared when the call returns; never logged. */
    @Volatile
    private var renameTypedAddress: String? = null

    /** A rename a crash left between its steps is finished or rolled back
     *  at the landing. Best effort; a record that cannot be settled stays. */
    private suspend fun resumeOwedRename(accountIdB64: String) {
        if (renameStore.load(accountIdB64) == null) return
        renaming = true
        try {
            renameRunner(accountIdB64).resume()
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "owed username rename not settled: ${cause.javaClass.simpleName}")
        } finally {
            renaming = false
        }
    }

    // ---- a guest account: keep it, decline it, or let it expire ------------

    /**
     * Keep [phrase] on this device under the guest's own key in the phrase
     * store ([guestPhraseKey]). Throws when the row cannot be written, is
     * refused because the account was wiped after [wipes] was taken, or does
     * not read back.
     */
    private fun storeGuestPhraseOrThrow(
        accountIdB64: String,
        phrase: String,
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark,
    ) {
        val phraseBytes = phrase.toByteArray(Charsets.UTF_8)
        try {
            // Refused when the account was wiped after the signup began: that
            // is "not kept" too, and the signup fails as for a failed write.
            val written = me.lakko.app.backup.PhraseStore.putGuestPhrase(
                applicationContext,
                accountIdB64,
                phraseBytes,
                wipes,
            )
            val readBack = if (written) {
                me.lakko.app.backup.PhraseStore.getGuestPhrase(applicationContext, accountIdB64)
            } else {
                null
            }
            val kept = readBack != null && readBack.contentEquals(phraseBytes)
            readBack?.fill(0)
            if (!kept) {
                throw IllegalStateException("the guest recovery phrase could not be kept on this device")
            }
        } finally {
            phraseBytes.fill(0)
        }
    }

    /**
     * `Create account`: keep a guest account by giving it [username] and its
     * first [password] (`docs/ux/call-links.md` section 9, ADR-0076). Offered
     * only after the call; the order and its reasons live on the port-driven
     * [keepGuestAccount] in `GuestAccount.kt`.
     *
     * The name is the sign-up claim run later ([claimGuestUsername]) and only
     * once: a retry after a failed password step goes on with the name
     * already taken. The password is the device's seed-based password change
     * ([setFirstPassword]); the account has no known password to prove. Then
     * it is an ordinary account: the phrase moves to the account's own row,
     * the first backup is uploaded, push is registered, and the person lands
     * on the "Protect your account" step (ADR-0075), exactly like a sign-up.
     * No phrase is shown and no words are checked.
     *
     * An account past its lifetime is not kept: it is deleted first
     * ([expireGuestIfDue], through [forgetThisDevice]) and
     * [GuestAccountExpired] is thrown.
     *
     * @throws GuestAccountExpired when the account was past its lifetime; it
     *   is gone and the session is over.
     * @throws GuestPhraseUnavailable when this device no longer holds the
     *   guest's phrase: such an account cannot be kept.
     * @throws AuthClientArgError when there is no guest session, the username
     *   fails the rule, or the name is taken (it carries the form's sentence).
     */
    public suspend fun claimGuestAccount(
        username: String,
        password: ByteArray,
        forgetThisDevice: () -> Unit = { forgetDevice() },
    ) {
        val session = mutableState.value as? AuthState.Session
        val secrets = mutableIdentitySecrets.value
        if (session == null || secrets == null || guestSessionOf(session, mutableGuest.value) == null) {
            throw AuthClientArgError("no guest account to keep")
        }
        val accountIdB64 = session.account.accountIdB64
        val accountId = secrets.accountId.copyOf()
        val phraseKey = guestPhraseKey(accountIdB64)
        // The phrase moves to the account's row below, after several round
        // trips: a Forget device of this guest meanwhile refuses that write.
        val wipes = me.lakko.app.account.AccountStoreGate.wipeMark()
        // Each step below writes this guest's rows. One that returns after
        // the guest left the device (declined, expired) writes nothing back.
        val bound = accountBinding.capture()
        keepGuestAccount(
            ports = object : GuestClaimPorts {
                override suspend fun expireIfDue(): Boolean = expireGuestIfDue(forgetThisDevice)

                override suspend fun readGuestPhrase(): String? =
                    withContext(Dispatchers.IO) {
                        // The guest's own row, else the account's row: an
                        // earlier attempt that got past the password moved
                        // the phrase there before it was interrupted.
                        var phrase: String? = null
                        for (key in listOf(phraseKey, accountIdB64)) {
                            try {
                                val bytes = me.lakko.app.backup.PhraseStore.getPhrase(applicationContext, key)
                                    ?: continue
                                phrase = String(bytes, Charsets.UTF_8)
                                bytes.fill(0)
                                break
                            } catch (cause: Exception) {
                                Log.w("lakko-auth", "reading the guest recovery phrase failed", cause)
                            }
                        }
                        phrase
                    }

                override fun claimedUsername(): String? =
                    guestSessionOf(mutableState.value, mutableGuest.value)?.claimedUsername
                        ?: guestAccountState(guestMarkers, accountIdB64)?.claimedUsername

                override suspend fun claimUsername(username: String): String = claimGuestUsername(username)

                override fun noteUsernameClaimed(username: String) {
                    bound.ensureCurrent()
                    noteGuestUsernameClaimed(guestMarkers, accountIdB64, username)
                    // The age is kept: taking a name does not buy another day.
                    mutableGuest.value
                        ?.takeIf { it.accountIdB64 == accountIdB64 }
                        ?.let { mutableGuest.value = it.copy(claimedUsername = username) }
                }

                override suspend fun setPassword(phrase: String, password: ByteArray, username: String) {
                    bound.ensureCurrent()
                    // A retry after a restart: the name was taken by an
                    // earlier attempt, and the first password is still owed.
                    protectionStore.setFirstPasswordOwed(accountIdB64, true)
                    adoptClaimedGuestUsername(accountIdB64, username)
                    setFirstPassword(password)
                }

                override suspend fun landAsAccount(phrase: String) {
                    bound.ensureCurrent()
                    // The device holds the keys, so it holds the phrase,
                    // under the account's own row from here on.
                    DevicePhrase.store(applicationContext, accountIdB64, phrase, DevicePhrase.LandingPath.SignupGuest, wipes)
                    // ADR-0075 - the "Protect your account" step, recorded
                    // so a restart shows it again. Up before the guest marker
                    // goes, so the app is never drawn without it.
                    protectionStore.setProtectStepOwed(accountIdB64, true)
                    mutableProtectStepOwed.value = true
                    // The stored profile takes the name and the existing
                    // publishers follow (profile, Everyone, introductions).
                    try {
                        (mutableState.value as? AuthState.Session)?.account
                            ?.takeIf { it.accountIdB64 == accountIdB64 && it.username.isNotBlank() }
                            ?.let { onUsernameChanged?.invoke(it.username, false) }
                    } catch (cause: Throwable) {
                        Log.w("lakko-auth", "the claimed username was not published: ${cause.javaClass.simpleName}")
                    }
                    val live = mutableIdentitySecrets.value?.takeIf { it.accountId.contentEquals(accountId) }
                    if (live != null) {
                        // The account's first backup: contacts, the synced
                        // state and the conversations' ids, no MLS state.
                        bootstrapBackupBestEffort(
                            accountId = accountId,
                            accountIdB64 = accountIdB64,
                            exportKey = live.exportKey,
                            sessionToken = sessionTokenProvider.current() ?: live.sessionToken,
                            phrase = phrase,
                            context = "guest-claim",
                        )
                    }
                    subscribePushBestEffort("guest-claim")
                }

                override fun clearGuest() {
                    bound.ensureCurrent()
                    clearGuestAccount(guestMarkers, accountIdB64)
                    mutableGuest.value = null
                }

                override fun deleteGuestPhrase() {
                    try {
                        me.lakko.app.backup.PhraseStore.deletePhrase(applicationContext, phraseKey)
                    } catch (cause: Exception) {
                        // The device wipe removes the row too.
                        Log.w("lakko-auth", "removing the guest recovery phrase row failed", cause)
                    }
                }
            },
            username = username,
            password = password,
        )
    }

    /**
     * `No, thanks`: delete a guest account at once, on the servers and every
     * trace on this device. The order lives on [guestDeletePlan] and the
     * port-driven [deleteGuestAccount] in `GuestAccount.kt`.
     *
     * Strict: a required server delete that fails throws and leaves
     * everything in place. For a guest with no username that is the auth
     * service; for one whose unfinished `Create account` took a username the
     * directory goes first and is required too, or the name would stay taken
     * for good.
     *
     * [forgetThisDevice] is the Forget-device orchestration (`MainActivity`
     * stops the chat, contacts, channels and device-sync runtimes first, so
     * nothing writes a store back); it must end in [forgetDevice].
     */
    public suspend fun discardGuestAccount(forgetThisDevice: () -> Unit = { forgetDevice() }) {
        val session = mutableState.value as? AuthState.Session
        val secrets = mutableIdentitySecrets.value
        val guest = session?.let { guestSessionOf(it, mutableGuest.value) }
        if (secrets == null || guest == null) {
            throw AuthClientArgError("no guest account to delete")
        }
        deleteGuestAccount(guestDiscardPorts(guest.accountIdB64, forgetThisDevice), guest.account)
    }

    /**
     * Delete the live session's guest account if it is past its lifetime
     * ([GUEST_LIFETIME_MS]): best effort on the servers, then everything on
     * this device through [forgetThisDevice]. `true` when it was deleted, and
     * the device is then signed out.
     *
     * Called when the guest question appears and at the start of
     * [claimGuestAccount]. Neither happens while a call is in progress.
     */
    public suspend fun expireGuestIfDue(forgetThisDevice: () -> Unit = { forgetDevice() }): Boolean {
        val session = mutableState.value as? AuthState.Session
        val secrets = mutableIdentitySecrets.value
        val guest = session?.let { guestSessionOf(it, mutableGuest.value) }
        if (secrets == null || guest == null) return false
        return expireGuestWhenDue(
            ports = guestDiscardPorts(guest.accountIdB64, forgetThisDevice),
            guest = guest.account,
            nowMs = System.currentTimeMillis(),
        )
    }

    /**
     * The name step of [claimGuestAccount]: the sign-up claim run later
     * ([claimUsername]: the login handle at auth, then discovery, the handle
     * released if discovery refuses), the certificate kept, the name stored
     * in the account marker and the live session, the handle marked bound.
     * The first password is owed from here on ([setFirstPassword]).
     *
     * @throws AuthClientArgError a taken or refused name (the form's line).
     * @throws AuthHttpError `429 handle-bind-limited`, others.
     */
    private suspend fun claimGuestUsername(username: String): String {
        val session = mutableState.value as? AuthState.Session
        val secrets = mutableIdentitySecrets.value
        if (session == null || secrets == null || session.account.username.isNotBlank()) {
            throw AuthClientArgError(
                "no guest session to name",
                me.lakko.app.l10n.UiText("common.error.session_not_ready"),
            )
        }
        val accountIdB64 = session.account.accountIdB64
        val token = sessionTokenProvider.current() ?: secrets.sessionToken
        val claimed = claimUsername(
            directory = accountDirectory,
            binder = loginHandleBinder,
            handles = loginHandleSource,
            sessionToken = token,
            accountId = secrets.accountId,
            username = username,
        )
        loginHandleRebinder.markBound(token, claimed.username)
        // Owed before the name shows anywhere: a retry goes on with the
        // password.
        protectionStore.setFirstPasswordOwed(accountIdB64, true)
        claimed.certificate?.let {
            try {
                me.lakko.app.reach.ReachManager.get(applicationContext).keepUsernameCertificate(it)
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "username certificate not kept: ${cause.javaClass.simpleName}")
            }
        }
        adoptClaimedGuestUsername(accountIdB64, claimed.username)
        return claimed.username
    }

    /** The claimed [username] in the account marker, the live session and
     *  the own-username register. Idempotent. */
    private suspend fun adoptClaimedGuestUsername(accountIdB64: String, username: String) {
        val session = mutableState.value as? AuthState.Session ?: return
        if (session.account.accountIdB64 != accountIdB64) return
        sessionStore.save(PersistedSession(accountIdB64 = accountIdB64, username = username))
        if (session.account.username != username) {
            landedState = AuthState.Session(session.account.copy(username = username))
        }
        writeOwnUsername(accountIdB64, username)
    }

    /**
     * The password step of [claimGuestAccount]: the device's seed-based
     * password change ([replacePassword]) with no proof block - the account
     * has no known password; this is its first. Allowed only while the first
     * password is owed.
     */
    private suspend fun setFirstPassword(newPassword: ByteArray) {
        val accountIdB64 = signedInAccountIdB64()
        if (accountIdB64 == null || !protectionStore.firstPasswordOwed(accountIdB64)) {
            throw AuthClientArgError(
                "no first password is owed",
                me.lakko.app.l10n.UiText("common.error.session_not_ready"),
            )
        }
        replacePassword(newPassword)
        protectionStore.setFirstPasswordOwed(accountIdB64, false)
    }

    // ---- Get back in > Email code (UX 19.3) -------------------------------

    /** Step 1: `recover/start` for the typed [username] and [address]. The
     *  answer is the same whatever was typed. */
    public suspend fun emailRecoverStart(username: String, address: String): EmailRecoverStartResponse {
        val named = resolveNamedSignIn(null, username, loginHandleSource)
        return authClientFactory().use { it.emailRecoverStart(named.handle, address, deviceLanguageTag()) }
    }

    public suspend fun emailRecoverVerify(challengeId: String, code: String): EmailRecoverVerifyResponse =
        authClientFactory().use { it.emailRecoverVerify(challengeId, code) }

    public suspend fun emailRecoverTotp(ticket: String, code: String): Unit =
        authClientFactory().use { it.emailRecoverTotp(ticket, code) }

    /** How [emailRecoverFinish] ended. */
    public enum class EmailRecoverOutcome {
        /** The new password was set and the session landed (a device
         *  without keys shows "Restore your keys" next). */
        PasswordSet,
    }

    /**
     * Step 4 onward (UX 19.3, amended 2026-11-26): `password/start|finish`
     * under [ticket], then the usual ACCESS landing. A mailed code never
     * brings keys, for any account.
     *
     * The new password's export key is kept under the device key
     * ([ExportKeyStore]): on a device with the account's keys it seals the
     * next reset and locks the owned channels at once (the landing duties);
     * on a device without them it waits there until this device holds the
     * keys (ADR-0101 section 7 item 7, section 10). Until a device with the
     * keys takes the password over, a reset is unsealed unless a passkey
     * keeps the chats.
     */
    public suspend fun emailRecoverFinish(
        username: String,
        address: String,
        ticket: String,
        newPassword: ByteArray,
    ): EmailRecoverOutcome {
        val named = resolveNamedSignIn(null, username, loginHandleSource)
        val candidate = candidateAccount(named.username)
        val start = signInStart()
        val result = try {
            authClientFactory().use {
                it.emailRecoverSetPassword(ticket, newPassword, landingDeviceId(candidate, start.wipes))
            }
        } catch (err: AuthHttpError) {
            // ADR-0099 section 4 - the account is suspended.
            landSuspended(err.suspended ?: throw err, named.username)
            return EmailRecoverOutcome.PasswordSet
        }
        try {
            // Overtaken while the round trip was out: nothing lands.
            start.standDownIfOvertaken()
            val accountIdB64 = base64Encode(result.accountId)
            openStoresFor(accountIdB64)
            noticeStore.markOwn(accountIdB64, AccountNoticeKind.PasswordChangedByEmail, System.currentTimeMillis())
            result.exportKey?.takeIf { it.size == ExportKeyStore.EXPORT_KEY_LENGTH }?.let { exportKey ->
                try {
                    SignInKeyWrites.ifNotWiped(start.wipes, accountIdB64) {
                        ExportKeyStore.putExportKey(applicationContext, accountIdB64, exportKey)
                    }
                } catch (cause: Throwable) {
                    Log.w("lakko-auth", "the new password's export key was not kept: ${cause.javaClass.simpleName}")
                }
            }
            mutableRestoreNotice.value = null
            // A mailed code proves the mailbox, nothing more (the answer
            // carries no fresh-auth grant).
            freshAuth.onSignInWithoutProof(accountIdB64)
            sessionLandingKind = SessionLanding.Other
            // The password was just chosen: no new-password step is owed.
            mutableNewPasswordOwed.value = false
            rebindLoginHandleInBackground(result.sessionToken, named.handle)
            landAfterAccessRecovery(
                username = named.username,
                accountIdBytes = result.accountId,
                accountIdB64 = accountIdB64,
                session = result.session,
                pushContext = "email-recover",
                wipes = start.wipes,
            )
            // The person typed the address: this device keeps it (the
            // write is parked until the synced state is open).
            keepRecoveryAddress(accountIdB64, address)
        } finally {
            result.exportKey?.fill(0)
        }
        return EmailRecoverOutcome.PasswordSet
    }

    // ---- taking the account back with the phrase (UX 19.7) ----------------

    /** What `recall/status` by login handle answered for a typed phrase. */
    public class PhraseRecallOffer(
        public val username: String,
        public val accountId: ByteArray,
        public val status: RecallStatus,
    )

    /**
     * Get back in > Recovery phrase, when the words are not the current
     * account's: ask `recall/status` by the login handle of [username] with
     * a statement signed by the key derived from [phrase]. Non-null only
     * when the words were this account's phrase before a reset in the
     * window AND the phrase arm is open; every other answer (and every
     * failure) is `null`, and the form keeps its "not this account's" line.
     */
    public suspend fun phraseRecallOffer(username: String, phrase: String): PhraseRecallOffer? {
        val named = try {
            resolveNamedSignIn(sessionStore.load()?.let { CachedAccount(it.accountIdB64, it.username) }, username, loginHandleSource)
        } catch (_: AuthClientArgError) {
            return null
        }
        val signingSeed = try {
            val seed = RecoveryMnemonic.fromPhrase(phrase).use { it.toSeed() }
            try {
                Identity.fromSeed(seed).use { it.ed25519Seed() }
            } finally {
                seed.fill(0)
            }
        } catch (_: FfiException) {
            return null
        }
        return try {
            val status = authClientFactory().use {
                it.recallStatus(ByteArray(0), signingSeed, handle = named.handle)
            }
            val accountId = status.accountId
            if (!status.phraseArm || accountId == null) null else PhraseRecallOffer(named.username, accountId, status)
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            null
        } finally {
            signingSeed.fill(0)
        }
    }

    /**
     * `Take the account back` from a device that holds no record: the recall
     * with `proof: "phrase"` (the OPAQUE login is made from the old recovery
     * seed), then the key reset's client order ([landKeyReset]): new keys, a
     * new phrase shown last, every other device signed out.
     *
     * @throws AuthHttpError / AuthNetworkError / RecallWrongPassword as the
     *   recall routes answer; nothing changed unless `finish` answered.
     */
    public suspend fun phraseRecallSubmit(offer: PhraseRecallOffer, oldPhrase: String, newPassword: ByteArray) {
        val wipes = me.lakko.app.account.AccountStoreGate.wipeMark()
        val accountIdB64 = base64Encode(offer.accountId)
        val oldRecoverySeed = RecoveryMnemonic.fromPhrase(oldPhrase).use { it.toSeed() }
        val oldAccountSeed = Identity.fromSeed(oldRecoverySeed).use { it.ed25519Seed() }
        val (newPhrase, newSeed) = RecoveryMnemonic.generate().use { it.phrase() to it.toSeed() }
        var handedOff = false
        try {
            val newSignaturePubkey = Identity.fromSeed(newSeed).use { it.signaturePublicKey() }
            val seedCopy = newSeed.copyOf()
            val recalled = try {
                authClientFactory().use {
                    it.recallAccount(
                        accountId = offer.accountId,
                        oldAccountSeed = oldAccountSeed,
                        anchorSeq = offer.status.anchorSeq,
                        oldPassword = ByteArray(0),
                        newPassword = newPassword,
                        newSeed = seedCopy,
                        newSignaturePubkey = newSignaturePubkey,
                        // ADR-0099 F3: the NEW key proves itself for this account.
                        identityProof = identityProofFor(seedCopy, offer.accountId),
                        deviceId = landingDeviceId(accountIdB64, wipes),
                        oldRecoverySeed = oldRecoverySeed,
                    )
                }
            } finally {
                seedCopy.fill(0)
            }
            val nowMs = System.currentTimeMillis()
            freshAuth.put(accountIdB64, recalled.freshGrant, recalled.freshGrantExpiresAtMs, nowMs)
            sessionLandingKind = SessionLanding.Password
            mutableRecallDone.value = true
            handedOff = true
            // The phrase arm exists only for a phrase-protected account.
            openStoresFor(accountIdB64)
            protectionStore.setPhraseSaved(accountIdB64, true)
            landKeyReset(
                accountIdB64 = accountIdB64,
                accountIdBytes = offer.accountId,
                username = offer.username,
                seed = newSeed,
                phrase = newPhrase,
                newSignaturePubkey = newSignaturePubkey,
                reset = recalled.reset,
                context = "phrase-recall",
                wipes = wipes,
                landHere = deviceFreeFor(accountIdB64),
                previousKeyB64 = previousKeyOfSeed(oldAccountSeed),
            )
        } finally {
            oldRecoverySeed.fill(0)
            oldAccountSeed.fill(0)
            if (!handedOff) newSeed.fill(0)
        }
    }

    // -----------------------------------------------------------------
    // The phrase on this device; choosing a new password
    // -----------------------------------------------------------------

    /** The recovery phrase stored on this device for the signed-in account,
     *  or `null` (Settings > Security > Recovery, "Show recovery phrase").
     *  Read from the device, never from a server. Call it off the main
     *  thread, and only after the device's own authentication prompt. */
    public fun devicePhrase(): String? {
        val accountIdB64 = (mutableState.value as? AuthState.Session)?.account?.accountIdB64 ?: return null
        return DevicePhrase.read(applicationContext, accountIdB64)
    }

    /**
     * Whether [password] is the signed-in account's password: the fallback
     * gate in front of "Show recovery phrase" on a device with no screen
     * lock. A password can only be checked with the server (one ordinary
     * sign-in exchange); the session it yields is discarded. `false` on a
     * wrong password; throws on a limit, when offline, or for an account
     * without a username.
     */
    public suspend fun verifyPassword(password: ByteArray): Boolean {
        val session = mutableState.value as? AuthState.Session
        if (session == null || session.account.username.isBlank()) {
            throw AuthClientArgError(
                "no signed-in account with a username",
                me.lakko.app.l10n.UiText("common.error.session_not_ready"),
            )
        }
        val named = resolveNamedSignIn(null, session.account.username, loginHandleSource)
        return try {
            // Nothing is re-bound and the session this yields is installed nowhere.
            // It still names this device, so it stays revocable with it.
            val result = authClientFactory().use {
                it.login(named.handle, password, landingDeviceId(session.account.accountIdB64))
            }
            try {
                base64Encode(result.accountId) == session.account.accountIdB64
            } finally {
                result.exportKey.fill(0)
                result.sessionKey.fill(0)
            }
        } catch (err: AuthNetworkError) {
            throw err
        } catch (err: AuthHttpError) {
            // The server's own refusals (a limit, an outage) are not an
            // answer about the password.
            if (err.status != HTTP_UNAUTHORIZED && err.status != HTTP_NOT_FOUND) throw err
            false
        } catch (_: PasswordLoginRejected) {
            // A wrong password fails the exchange on this side.
            false
        }
    }

    /** Whether [replacePassword] can run: a session with a username on a
     *  device that holds the account's keys (a guest has no login handle to
     *  address the reset by). */
    public fun canReplacePassword(): Boolean {
        val session = mutableState.value as? AuthState.Session ?: return false
        val secrets = mutableIdentitySecrets.value ?: return false
        return session.account.username.isNotBlank() &&
            secrets.accountIdentitySeed.size == ACCOUNT_IDENTITY_SEED_LENGTH
    }

    /** "Not now" on the new-password step. */
    public fun dismissNewPasswordOffer() {
        mutableNewPasswordOwed.value = false
    }

    /**
     * Replace the account's password from a device that holds its keys,
     * without typing the phrase. The cached 64-byte identity seed is the
     * recovery input `/password/reset` accepts, so the device proves it
     * holds the keys and the person types only the new password.
     *
     * Deliberately NOT [recover]: that is the fresh-device path, which
     * re-derives the device key from the new export key and replaces the
     * local chat state from the server backup. Here the stored device key
     * is kept and nothing local is deleted; only the session token and the
     * export-key cache are refreshed.
     *
     * @throws AuthClientArgError when there is no session with a username
     *   and keys, or the reset answered for another account.
     * @throws PasswordChangeNeedsProof without a live fresh-auth proof or a
     *   three-word check passed in the last ten minutes. Nothing was sent.
     */
    public suspend fun replacePassword(newPassword: ByteArray) {
        val session = mutableState.value as? AuthState.Session
        val secrets = mutableIdentitySecrets.value
        if (session == null || secrets == null || !canReplacePassword()) {
            throw AuthClientArgError(
                "no session that can replace the password",
                me.lakko.app.l10n.UiText("common.error.session_not_ready"),
            )
        }
        val accountIdB64 = session.account.accountIdB64
        // UX 17.8: a bare session may not set a password (whoever holds the
        // unlocked phone could, and then pass every proof).
        if (!passwordChangeUnlocked()) throw PasswordChangeNeedsProof()
        // A sign-out or a Forget device while the reset is out wins: nothing
        // of this session is written or installed after it (ADR-0077
        // decisions 2 and 4).
        val bound = accountBinding.capture()
        val wipes = me.lakko.app.account.AccountStoreGate.wipeMark()
        val named = resolveNamedSignIn(null, session.account.username, loginHandleSource)
        // A copy: the in-memory secret is never the buffer that is wiped.
        val seed = secrets.accountIdentitySeed.copyOf()
        try {
            val result = authClientFactory().use { client ->
                signInByName(
                    named = named,
                    call = {
                        client.recover(it.handle, seed, newPassword, landingDeviceId(session.account.accountIdB64, wipes))
                    },
                    sessionTokenOf = { it.sessionToken },
                    rebind = ::rebindLoginHandleInBackground,
                )
            }
            try {
                if (!result.accountId.contentEquals(secrets.accountId)) {
                    // The name's handle answered for another account. The
                    // proof was made from this account's seed, so this cannot
                    // verify; refuse rather than adopt another account's
                    // session.
                    throw AuthClientArgError("the password reset answered for another account")
                }
                bound.ensureCurrent()
                try {
                    SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                        ExportKeyStore.putExportKey(applicationContext, accountIdB64, result.exportKey)
                    }
                } catch (cause: Throwable) {
                    Log.w("lakko-auth", "export-key persist (password change) failed", cause)
                }
                // Same account, same seed, same device key: only the token
                // and the export key change.
                installIdentitySecrets(
                    accountIdB64,
                    IdentitySecrets(
                        accountId = secrets.accountId.copyOf(),
                        exportKey = result.exportKey.copyOf(),
                        accountIdentitySeed = secrets.accountIdentitySeed.copyOf(),
                        session = result.session,
                    ),
                    wipes = wipes,
                )
                mutableNewPasswordOwed.value = false
                // ADR-0101 sections 7 and 10: the password seal and the
                // owned-channels password lock follow the new password.
                announceSealsBestEffort("password-changed")
            } finally {
                result.exportKey.fill(0)
            }
        } finally {
            seed.fill(0)
        }
    }

    /**
     * ADR-0054 S5 - re-`PUT` the login handle after a successful sign-in by
     * name, in the background (idempotent: keeps a device that bound before a
     * rename in step). Never fails the sign-in; a `409` (another account holds
     * the handle) or any other failure is only logged, by status. Shares the
     * per-process (session, handle) dedup of [loginHandleRebinder], so the
     * session landing that follows does not bind the same pair again.
     */
    private fun rebindLoginHandleInBackground(sessionToken: String, handle: ByteArray) {
        loginHandleRebinder.bind(sessionToken, handle)
    }

    /**
     * The shared landing of every route that only signs in: the
     * authenticator code, a passkey, and the sign-in that follows the local
     * three-word check. "This device holds the keys" is decided here.
     * Mirror of `apps/web/src/auth/AuthContext.tsx::landAfterAccessRecovery`.
     *
     *   * persist the account marker (important on a fresh device);
     *   * **WARM same-device case** — a cached AccountIdentity (phrase)
     *     seed exists: bootstrap the [DeviceKeyStore] existence-gate
     *     from it ([bootstrapDeviceKeyFromSeedBestEffort], no password
     *     => no exportKey-derived key), build the live [IdentitySecrets]
     *     (exportKey EMPTY — these factors carry no password), clear any
     *     pending recovery, flip to [AuthState.Session];
     *   * **COLD fresh-device case** — no cached seed: park a
     *     [PendingRecovery] (exportKey EMPTY) and flip to
     *     [AuthState.NeedsRecoveryPhrase], where [provideRecoveryPhrase]
     *     / [completeFromPairing] complete the identity restore.
     *
     * Always issues a best-effort push subscribe (the ACCESS factor
     * succeeded; same posture as login / passkey), tagged with
     * [pushContext].
     *
     * FAIL-CLOSED note: the warm branch only fires for a seed read back
     * from THIS device's own [AccountIdentitySeedStore] (already
     * trusted), never a freshly-supplied one — so verify-before-persist
     * stays untouched.
     */
    private suspend fun landAfterAccessRecovery(
        username: String,
        accountIdBytes: ByteArray,
        accountIdB64: String,
        session: SessionPair,
        pushContext: String,
        /** The calling route's wipe mark, taken when it began: its key
         *  writes are refused when the account was wiped after it
         *  ([SignInKeyWrites]). */
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark,
        /** The passkey route's hook for the COLD case: it runs after the
         *  recovery context is parked and before the restore prompt is
         *  shown, and returns `true` when it landed the session itself (the
         *  passkey carried the keys). */
        restoreKeys: (suspend () -> Boolean)? = null,
    ) {
        openStoresFor(accountIdB64)
        // Persist the account marker — important on a fresh device
        // where no row existed (idempotent upsert otherwise).
        SignInKeyWrites.required(wipes, accountIdB64) {
            sessionStore.save(
                PersistedSession(
                    accountIdB64 = accountIdB64,
                    username = username,
                ),
            )
        }

        // ADR-0017 identity acquisition. These factors carried NO
        // password, so the ONLY same-device shortcut is a cached
        // AccountIdentity (phrase) seed.
        val accountIdentitySeed: ByteArray? = try {
            AccountIdentitySeedStore.getAccountIdentitySeed(
                applicationContext,
                accountIdB64,
            )
        } catch (cause: Throwable) {
            // Decrypt / store failure — treat as "no cached seed" and
            // fall into the fail-safe rather than the wrong-identity
            // branch.
            Log.w(
                "lakko-auth",
                "account-identity-seed read failed (access recover)",
                cause,
            )
            null
        }

        if (accountIdentitySeed != null) {
            // Warm same-device case. Ensure the DeviceKeyStore
            // rehydration gate passes: no password => no exportKey-
            // derived device root key; if none exists, bootstrap it
            // from the cached (already-trusted) identity seed.
            bootstrapDeviceKeyFromSeedBestEffort(
                accountIdB64 = accountIdB64,
                accountIdentitySeed = accountIdentitySeed,
                context = "access recover",
                wipes = wipes,
            )
            // These routes involve no password, so the export key is whatever
            // an earlier password sign-in cached on this device, else empty.
            val cachedExportKey: ByteArray? = try {
                ExportKeyStore.getExportKey(applicationContext, accountIdB64)
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "export-key cache read failed (access recover)", cause)
                null
            }
            val landing = IdentitySecrets(
                accountId = accountIdBytes,
                exportKey = cachedExportKey ?: ByteArray(0),
                accountIdentitySeed = accountIdentitySeed,
                session = session,
            )
            markSignedInNow(accountIdB64)
            // G-56: a device without the account's earlier keys parks.
            clearParkedEarlierKeys()
            if (parkIfEarlierKeysMissing(SessionAccount(accountIdB64, username), landing, wipes = wipes)) return
            installIdentitySecrets(
                accountIdB64,
                landing,
                wipes = wipes,
            )
            pendingRecovery.set(null)
            mutableRestoreNotice.value = null
            landedState = AuthState.Session(
                account = SessionAccount(
                    accountIdB64 = accountIdB64,
                    username = username,
                ),
            )
            // ADR-0073 section 4.2 - read the directory before any write (same
            // as a password login): stale keys land the signed-out screen.
            refreshPublishedIdentityInBackground(
                landing = IdentityLanding.SIGN_IN,
                accountIdB64 = accountIdB64,
                accountIdBytes = accountIdBytes,
                accountIdentitySeed = accountIdentitySeed,
            )
            // 1.20d — best-effort push subscribe (the ACCESS factor
            // succeeded; same posture as login / passkey).
            subscribePushBestEffort(pushContext)
            return
        }

        // Fresh-device fail-safe (ADR-0017): ACCESS succeeded,
        // identity restore is pending the phrase / a paired device.
        // exportKey EMPTY — there is no password on this path; the
        // completion paths bootstrap the device key from the VERIFIED
        // seed.
        pendingRecovery.set(
            PendingRecovery(
                accountIdBytes = accountIdBytes,
                accountIdB64 = accountIdB64,
                exportKey = ByteArray(0),
                session = session,
                username = username,
            ),
        )
        installPendingSessionPair(accountIdB64, session)
        markSignedInNow(accountIdB64)
        if (restoreKeys != null && restoreKeys()) {
            // The passkey carried the keys and the session has landed (or,
            // G-56, parked for the earlier keys: no push registration then).
            if (mutableState.value !is AuthState.NeedsEarlierKeys) subscribePushBestEffort(pushContext)
            return
        }
        landedState = AuthState.NeedsRecoveryPhrase(
            account = SessionAccount(
                accountIdB64 = accountIdB64,
                username = username,
            ),
        )
        subscribePushBestEffort(pushContext)
    }

    /**
     * ADR-0018 factor (c) — ensure the [DeviceKeyStore] rehydration
     * existence-gate passes on a no-password path: when NO device
     * root key exists for this account, derive one from the
     * AccountIdentity (phrase) seed via
     * [deriveDeviceRootKeyFromIdentitySeed] and persist it. A device
     * key that already exists is NEVER overwritten (a password login
     * may have derived it from the export key; replacing it is
     * pointless churn).
     *
     * MUST only be called with a seed that is already trusted: either
     * read back from this device's own [AccountIdentitySeedStore]
     * (warm TOTP case) or freshly verified against the published
     * bundle via [verifySeedAgainstPublishedIdentity] (the completion
     * paths) — NEVER before the fail-closed verification, so a
     * refusal leaves this device untouched.
     *
     * Best-effort (mirror of the web bootstrap, Android posture): on
     * Android nothing is wrapped under the device key (the encrypted
     * stores ride the Keystore master key), so the key is purely the
     * `rehydrate()` existence signal; a persistence failure just
     * means the next cold start asks the user to authenticate again.
     */
    private fun bootstrapDeviceKeyFromSeedBestEffort(
        accountIdB64: String,
        accountIdentitySeed: ByteArray,
        context: String,
        /** The calling route's wipe mark: the key is not written for an
         *  account wiped after the route began ([SignInKeyWrites]). */
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark,
    ) {
        try {
            val existing =
                deviceKeyStore.getDeviceKey(applicationContext, accountIdB64)
            if (existing != null) {
                // Only the existence signal matters — wipe immediately.
                existing.fill(0)
                return
            }
            val deviceRootKey = deriveDeviceRootKeyFromIdentitySeed(
                accountIdentitySeed,
                accountIdB64,
            )
            try {
                SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                    deviceKeyStore.putDeviceKey(
                        context = applicationContext,
                        accountIdB64 = accountIdB64,
                        rootKey = deviceRootKey,
                    )
                }
            } finally {
                deviceRootKey.fill(0)
            }
        } catch (cause: Throwable) {
            Log.w(
                "lakko-auth",
                "device-key bootstrap from identity seed ($context) failed",
                cause,
            )
        }
    }

    /**
     * ADR-0017 fresh-device fail-safe completion. Only valid while the
     * state is [AuthState.NeedsRecoveryPhrase]: the user typed their
     * recovery phrase, we derive the BIP39 seed, HARD-BLOCK verify it
     * against the account's published bundle, cache it under the device
     * key, build the canonical AccountIdentity from it (downstream via
     * `Identity.fromSeed`), and flip to a full [AuthState.Session].
     *
     * Mirror of `apps/web/src/auth/AuthContext.tsx::provideRecoveryPhrase`.
     *
     * FAIL CLOSED (lakko-security finding #1): the supplied phrase MUST
     * reproduce the account's PUBLISHED AccountIdentity key. This path
     * only runs on a fresh-device login of an ALREADY-ESTABLISHED
     * account, so the bundle must exist — a missing bundle (404) or an
     * unreachable directory is an anomaly, NOT a first-publish. We
     * therefore HARD-BLOCK on any failure-to-verify (mismatch, 404, or
     * network) rather than trust-on-first-use a possibly-wrong phrase: a
     * server-forced 404 must not let a socially-engineered wrong phrase
     * overwrite the published identity. On every refusal the derived
     * seed is zeroized.
     *
     * @throws PhraseMismatch when the derived pubkey does not match the
     *         account's published bundle.
     * @throws IdentityVerificationUnavailable when the bundle could not
     *         be fetched (404 / network) so the phrase cannot be
     *         verified — retryable, not a dead end.
     * @throws AuthClientArgError when there is no pending recovery.
     * @throws me.lakko.app.auth.FfiException via
     *         [RecoveryMnemonic.fromPhrase] when the BIP39 checksum
     *         fails.
     */
    public suspend fun provideRecoveryPhrase(mnemonicPhrase: String): Unit =
        restoreFromPhrase(mnemonicPhrase, phraseHeldByPerson = true)

    /**
     * [provideRecoveryPhrase], with who supplied the phrase: the person, on
     * the restore prompt, or this device, from the keys a passkey carried.
     * Typing the phrase proves the person holds it, so it is no longer owed
     * and is not shown back; a phrase they have not seen is still shown.
     */
    private suspend fun restoreFromPhrase(
        mnemonicPhrase: String,
        phraseHeldByPerson: Boolean,
        /** Taken before the parked context is read, or by the route that
         *  calls this (a passkey sign-in, from its start): a Forget device
         *  after it refuses the key and phrase rows written below. */
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark = me.lakko.app.account.AccountStoreGate.wipeMark(),
    ) {
        // G-56: one landing at a time for a parked account.
        parkedLanding.runIfParked(::completionStillPending) {
            val pending = pendingRecovery.get()
                ?: throw AuthClientArgError("no pending identity recovery — sign in first")
            // A sign-out while the checks below are out wins: it wiped `pending`
            // in place, and nothing of this account is written or landed after it.
            val bound = accountBinding.capture()

            // Parse the phrase -> derive the BIP39 seed -> derive the
            // canonical AccountIdentity pubkey from it. `fromPhrase` throws
            // a typed FfiException on a bad checksum / unknown word
            // (preserves BIP39's no-probing property).
            // The canonical form (12 lower-case words, single spaces) is what the
            // device stores once the check below has passed.
            val (canonicalPhrase, accountIdentitySeed) =
                RecoveryMnemonic.fromPhrase(mnemonicPhrase).use { it.phrase() to it.toSeed() }
            var seedHandedOff = false
            try {
                val link = verifySeedAgainstPublishedIdentity(
                    accountIdBytes = pending.accountIdBytes,
                    sessionToken = pending.sessionToken,
                    accountIdentitySeed = accountIdentitySeed,
                )
                bound.ensureCurrent()

                // ADR-0018 factor (c): a TOTP-recovered fresh device parked
                // with NO device root key (no password => no export key to
                // derive one from). Bootstrap it from the VERIFIED identity
                // seed — and ONLY here, strictly AFTER the fail-closed
                // verification above: a refusal must leave this device
                // untouched. No-op when a key already exists (password /
                // passkey paths).
                bootstrapDeviceKeyFromSeedBestEffort(
                    accountIdB64 = pending.accountIdB64,
                    accountIdentitySeed = accountIdentitySeed,
                    context = "provideRecoveryPhrase",
                    wipes = wipes,
                )

                // Cache the phrase seed under EncryptedSharedPreferences so
                // future warm logins skip the prompt. Best-effort.
                try {
                    SignInKeyWrites.ifNotWiped(wipes, pending.accountIdB64) {
                        AccountIdentitySeedStore.putAccountIdentitySeed(
                            applicationContext,
                            pending.accountIdB64,
                            accountIdentitySeed,
                        )
                    }
                } catch (cause: Throwable) {
                    Log.w(
                        "lakko-auth",
                        "account-identity-seed persist (provideRecoveryPhrase) failed",
                        cause,
                    )
                }
                // The device holds the keys now, so it holds the phrase (this is
                // also where a passkey that carried the keys ends).
                DevicePhrase.store(
                    applicationContext,
                    pending.accountIdB64,
                    canonicalPhrase,
                    DevicePhrase.LandingPath.ProvidePhrase,
                    wipes,
                )

                // The phrase is in hand, so this route restores the account
                // backup exactly as the restore screen does (one shared function):
                // contacts, the synced state and the conversations' ids - never
                // MLS state. Strictly AFTER the fail-closed verification above (a
                // refused phrase must leave this device untouched) and BEFORE the
                // flip below, whose session bootstrap reads what this writes.
                // Never fails the sign-in: no backup is an ordinary outcome, and a
                // failed fetch stays pending and is tried again at each landing
                // until it gets a definitive answer. Also where a passkey that
                // carried the keys ends, so that route restores the backup too.
                val restoreOutcome = restoreBackupOnPhraseRoute(
                    route = "provideRecoveryPhrase",
                    sessionToken = sessionTokenProvider.current() ?: pending.sessionToken,
                    accountId = pending.accountIdBytes.copyOf(),
                    accountIdB64 = pending.accountIdB64,
                    phrase = canonicalPhrase,
                )
                bound.ensureCurrent()
                if (phraseHeldByPerson) owedStore.clearPhraseOwed(pending.accountIdB64)

                // Finish the session: hand the verified phrase seed into the
                // live IdentitySecrets and flip to a full Session.
                val landing = IdentitySecrets(
                    accountId = pending.accountIdBytes,
                    exportKey = pending.exportKey.copyOf(),
                    accountIdentitySeed = accountIdentitySeed,
                    session = pendingRecovery.get()?.session ?: pending.session,
                )
                // G-56: the backup above brings the earlier keys when it holds
                // them; when it could not be read and the link names a key this
                // device lacks, the device parks and tries again by itself.
                clearParkedEarlierKeys()
                if (parkIfEarlierKeysMissing(
                        SessionAccount(accountIdB64 = pending.accountIdB64, username = pending.username),
                        landing,
                        prefetched = link,
                        wipes = wipes,
                    )
                ) {
                    seedHandedOff = true
                    mutableRestoreNotice.value = null
                    return@runIfParked
                }
                installIdentitySecrets(
                    pending.accountIdB64,
                    landing,
                    // This route ran the restore itself, just above.
                    retryBackupRestore = false,
                    wipes = wipes,
                )
                seedHandedOff = true
                pendingRecovery.set(null)
                // The keys are on this device now; nothing is left to explain.
                mutableRestoreNotice.value = null
                landedState = AuthState.Session(
                    account = SessionAccount(
                        accountIdB64 = pending.accountIdB64,
                        username = pending.username,
                    ),
                )
                // The keys are on this device (typed, or carried by a passkey):
                // its backup is due, uploaded by the automatic backup of the
                // session that just landed. NOT after a failed fetch: the server
                // may hold a backup this device has not seen yet.
                if (restoreOutcome != me.lakko.app.backup.BackupRestoreOutcome.FETCH_FAILED) {
                    markBackupDueBestEffort(pending.accountIdB64, "provideRecoveryPhrase")
                }
            } finally {
                // On every refusal (mismatch, 404, network, FFI throw) the
                // seed never reached the live IdentitySecrets — zeroize it.
                if (!seedHandedOff) {
                    accountIdentitySeed.fill(0)
                }
            }
        } ?: Log.i("lakko-auth", "G-56: the account landed meanwhile; this restore stands down")
    }

    /**
     * ADR-0073 "Reset account keys" (the successor of the ADR-0017
     * lost-everything fallback): give the account new keys and a new 12-word
     * phrase when the person recovered ACCESS via an ADR-0018 factor but has
     * NO recovery phrase and NO other device. The reset signs every other
     * device of the account out, deletes its passkeys, and is the ONLY path
     * that publishes a CHANGED AccountIdentity key — attested by auth, never
     * with a supersession proof (there is genuinely no old seed to sign
     * with). Contacts see a changed key and re-verify out of band.
     *
     * Reachable ONLY while a [PendingRecovery] is parked (post-ACCESS, from
     * [AuthState.NeedsRecoveryPhrase]) and ONLY via the explicit, typed
     * confirmation. Mirror of the web `AuthContext.mintFreshIdentity`.
     *
     * Order (ADR section 2.3, [KeyReset]):
     *   1. generate the phrase and the seed, derive the new identity;
     *   2. `reset/start` + `reset/finish`: the server step, one transaction,
     *      the point of no return. A failure here changes nothing and the
     *      generated phrase is discarded ([AuthHttpError] / [AuthNetworkError]
     *      propagate to the panel);
     *   3. persist immediately: the new pair (the old one is superseded), the
     *      seed, the phrase, the attestation ([KeyResetOwedStore]) and the
     *      `publish-owed` marker; the DeviceGroup of the old seed is dropped
     *      and the device binding re-minted at the next chat bootstrap;
     *   4. verify the attestation locally against the pinned attest key
     *      (fail closed: an attestation that does not verify is never sent);
     *   5. the directory upload with the attestation, then the DeviceGroup
     *      re-root with it. A step that fails is recorded on
     *      [freshPublishOwed] and retried ([retryFreshPublish], the next
     *      session landing) with the SAME attestation; nothing is minted again;
     *   6. park the phrase ([AuthState.SaveFreshPhrase]); the words are shown
     *      only once both steps landed.
     *
     * This device's own KeyPackage is re-published by the chat bootstrap of
     * the session landing that follows the phrase screen, with a device
     * binding re-signed by the NEW account key
     * ([SessionIdentities.deviceIdentity]).
     *
     * Proven now (ADR-0073 amended 2026-11-26, UX 15.1b): both server calls
     * carry the reset factor grant: the password AND one second factor the
     * account has (authenticator code, mailed code, passkey). This function
     * never obtains one: the warning screen's factor section does
     * ([resetConfirmTotp] / [resetEmailFinish] / [resetConfirmPasskey])
     * before it is called. With no live confirmation nothing is sent.
     *
     * Sealed or not (ADR-0101 section 10, UX 15.1c): when one of this
     * device's seal keys is announced by the account, the reset carries a
     * reset seal and contacts bring the chats back; otherwise it is unsealed
     * and starts the account over. The screen said which before the word.
     *
     * @throws AuthClientArgError when there is no pending recovery.
     * @throws ResetFactorRequired no live confirmation, or the server
     *   refused it (`403 reset-factor-required`). Nothing was reset.
     */
    public suspend fun mintFreshIdentity(): String {
        // The new phrase is staged in the account's row before the server
        // step and written again after it; a Forget device of the account
        // from here on refuses both (the stage refuses the reset).
        val wipes = me.lakko.app.account.AccountStoreGate.wipeMark()
        val pending = pendingRecovery.get()
            ?: throw AuthClientArgError("no pending identity recovery — sign in first")
        // ADR-0073, amended 2026-11-26: the password AND one second factor,
        // confirmed on the warning screen. With no live confirmation nothing
        // is sent.
        val factor = resetFactor.get()
            ?.takeIf { it.accountIdB64 == pending.accountIdB64 && resetFactorLive(it.confirmed, System.currentTimeMillis()) }
            ?: throw ResetFactorRequired()
        // Brief 5: whether this reset will be sealed was not read. Nothing is
        // minted: a failed read never makes a reset unsealed.
        if (!resetSealKnown(factor.confirmed)) {
            throw AuthClientArgError(
                "the account's published protection was not read; the reset is refused",
                me.lakko.app.l10n.UiText("restore_identity.reset.seal_unreadable"),
            )
        }
        val bound = accountBinding.capture()
        // Own copies: the reset below must name this account whatever
        // happens to the parked context meanwhile (a sign-out drops it).
        val accountIdBytes = pending.accountIdBytes.copyOf()
        val accountIdB64 = pending.accountIdB64
        val username = pending.username
        // After a reset the new phrase is not saved (ADR-0101 section 10):
        // no words are shown; the person saves a phrase from Settings.
        protectionStore.setPhraseSaved(accountIdB64, false)

        // Generate a fresh 12-word recovery phrase + its seed (same client-
        // side generation signup uses), and the identity it seeds.
        val (phrase, seed) = RecoveryMnemonic.generate().use { mnemonic ->
            mnemonic.phrase() to mnemonic.toSeed()
        }
        val newSignaturePubkey = try {
            Identity.fromSeed(seed).use { it.signaturePublicKey() }
        } catch (cause: Throwable) {
            seed.fill(0)
            throw cause
        }
        // ADR-0101 sections 7 and 8: the account key of before the reset,
        // read now, while the directory and the log still name it. Without it
        // nothing a peer returns is accepted silently.
        val previousKeyB64 = readPreviousOwnKey(accountIdBytes, base64Encode(newSignaturePubkey))

        // ADR-0101 section 10: the reset seal, signed BEFORE the server step
        // by a seal key the account announced under its old keys (the
        // password just proven, the passkey just used, or the phrase). None
        // listed: the reset is unsealed and starts the account over, which
        // the screen said before the word was typed (UX 15.1c).
        val sealOption = chosenSealOption(factor.confirmed.prediction, factor.options)
        val announced = factor.announcement
        val resetSeal: ByteArray? = if (sealOption != null && announced != null) {
            try {
                sealCore.signResetSeal(
                    secret = sealOption.secret,
                    accountId = accountIdBytes,
                    announcementSeq = announced.seq,
                    fromGeneration = announced.keyGeneration,
                    newSignaturePubkey = newSignaturePubkey,
                )
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "the reset seal was not signed; the reset is unsealed: ${cause.javaClass.simpleName}")
                null
            }
        } else {
            null
        }
        // ADR-0101 section 7 item 8: before the reset spends the factor
        // grant, the server half of the owned-channels lock, then the lock
        // of what sealed the reset and the list. Kept for the channel pass
        // of the session that follows. An unsealed reset opens nothing.
        if (resetSeal != null && sealOption != null) {
            try {
                val serverHalf = authClientFactory().use {
                    it.ownedChannelsSecret(sessionTokenProvider.current() ?: pending.sessionToken, factor.grant.grant)
                }
                try {
                    me.lakko.app.channels.OwnedChannelsRetake.prepare(
                        context = applicationContext,
                        accountIdB64 = accountIdB64,
                        sealedBy = sealOption.secret,
                        serverHalf = serverHalf,
                    )
                } finally {
                    serverHalf.fill(0)
                }
            } catch (cause: Throwable) {
                if (cause is kotlinx.coroutines.CancellationException) throw cause
                // The channels then stay where they are; the reset goes on.
                Log.w("lakko-auth", "the owned channels were not prepared for the reset: ${cause.javaClass.simpleName}")
            }
        }

        // The phrase goes into this account's own protected row BEFORE the
        // server step. From that step on it is the account's only way back,
        // and it must not exist in this call alone: the app can be killed
        // right after the answer, the session can change underneath. A row
        // that cannot be written refuses the reset here, where nothing
        // irreversible has happened; a failed server step puts the row back.
        val staged = StagedPhrase(phraseRow(accountIdB64, wipes), phrase)
        try {
            staged.stage()
        } catch (cause: Throwable) {
            seed.fill(0)
            staged.close()
            Log.w("lakko-auth", "key reset refused: the new phrase could not be stored on this device", cause)
            throw AuthClientArgError(
                "The new recovery phrase could not be stored on this device. Nothing was changed.",
                me.lakko.app.l10n.UiText("restore_identity.lost.error.phrase_not_stored"),
            )
        }
        // The server step. Nothing else local has changed before it; a
        // failure discards the phrase.
        val reset = try {
            // Signed out (or another landing) meanwhile: stop here, with the
            // old keys still the account's.
            bound.ensureCurrent()
            val seedCopy = seed.copyOf()
            try {
                authClientFactory().use {
                    it.resetAccountKeys(
                        sessionToken = sessionTokenProvider.current() ?: pending.sessionToken,
                        resetGrant = factor.grant.grant,
                        seed = seedCopy,
                        newSignaturePubkey = newSignaturePubkey,
                        // ADR-0099 F3: the NEW key proves itself for this account.
                        identityProof = identityProofFor(seedCopy, accountIdBytes),
                    )
                }
            } finally {
                seedCopy.fill(0)
            }
        } catch (cause: Throwable) {
            seed.fill(0)
            if (!staged.rollback()) {
                Log.w("lakko-auth", "account keys not reset, and the phrase row could not be put back")
            }
            staged.close()
            me.lakko.app.channels.OwnedChannelsRetake.discard(applicationContext, accountIdB64)
            if (isResetFactorRequired(cause)) {
                // The confirmation ran out between opening the screen and
                // pressing the button: nothing was reset; the section opens
                // again as it was.
                dropResetFactor()
                throw ResetFactorRequired()
            }
            throw cause
        }
        staged.close()
        // The password the reset was made with is the account's password
        // after it (the envelope is kept): its export key is what the new
        // keys' announcement and password lock are made from.
        val proven = proofExportKey.get()?.takeIf { it.accountIdB64 == accountIdB64 }?.exportKey
        // Walk of 2026-11-28: a reset proven by the password of THIS run's
        // sign-in (not typed into the proof block again) kept that key but
        // wrote it back as cached, which dropped its "produced this run"
        // mark, and the new keys then published no announcement at all (the
        // next reset was unsealed). The stored key of this run's password
        // ceremony is kept as it is.
        when (resetExportKeySource(
            proofPresent = proven != null,
            storedProducedThisRun = ExportKeyStore.producedThisRun(accountIdB64),
            parkedPresent = pending.exportKey.size == ExportKeyStore.EXPORT_KEY_LENGTH,
        )) {
            ResetExportKeySource.PROOF -> proven
            ResetExportKeySource.STORED_THIS_RUN -> null
            ResetExportKeySource.PARKED -> pending.exportKey
            ResetExportKeySource.NONE -> null
        }?.let { exportKey ->
            try {
                SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                    // Only a password ceremony of this run may put a password
                    // seal forward (ADR-0101 section 10).
                    ExportKeyStore.putExportKey(applicationContext, accountIdB64, exportKey, producedNow = proven != null)
                }
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "the export key was not kept after the reset: ${cause.javaClass.simpleName}")
            }
        }
        // A key reset spends every proof and every confirmation of the old
        // generation, and the pair it returns carries none.
        freshAuth.clear()
        proofExportKey.getAndSet(null)?.wipe()
        resetFactor.getAndSet(null)?.wipe()
        sealStateStore.dropView(accountIdB64)
        // The reset cannot be taken back. What follows is decided by where
        // the device is NOW: the reset's screen is never put over another
        // account's session; then everything the account needs to finish
        // (the pair, the seed, the phrase, the attestation, the owed
        // markers) is persisted and its next sign-in on this device goes on.
        val after = freshIdentityAfterPublish(
            stillBound = bound.isCurrent,
            now = mutableState.value,
            accountIdB64 = accountIdB64,
        )
        landKeyReset(
            accountIdB64 = accountIdB64,
            accountIdBytes = accountIdBytes,
            username = username,
            seed = seed,
            phrase = phrase,
            newSignaturePubkey = newSignaturePubkey,
            reset = reset,
            context = "mintFreshIdentity",
            wipes = wipes,
            landHere = after != FreshIdentityAfterPublish.KEEP_OWED,
            previousKeyB64 = previousKeyB64,
            resetSeal = resetSeal,
            previousSealSeq = announced?.seq,
        )
        return phrase
    }

    /**
     * Everything a key reset does on this device AFTER its server step
     * answered (ADR-0073 section 2.3 steps 3 to 6): the point of no return.
     * Shared by [mintFreshIdentity] (`reset/finish`) and by the recall
     * ([recallSubmit], `recall/finish`, ADR-0074 section 1.2: "from the
     * reset's client order onward the recall IS a reset"), so there is one
     * such path.
     *
     * Persists the new pair, seed, phrase, attestation and the publish-owed
     * marker before any further network call; drops the DeviceGroup and the
     * device binding of the old key; runs the attested publish (each step
     * recorded, retried from the owed record with the SAME attestation);
     * parks the phrase and flips to [AuthState.SaveFreshPhrase]. The words
     * are shown only once the publish landed. [seed] is owned by the parked
     * phrase from here on.
     */
    /** [accountIdB64]'s row of the cached recovery phrase, written under the
     *  wipe mark [wipes] of the work that writes it. */
    private fun phraseRow(
        accountIdB64: String,
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark,
    ): PhraseRow = object : PhraseRow {
        override fun read(): ByteArray? =
            me.lakko.app.backup.PhraseStore.getPhrase(applicationContext, accountIdB64)

        // Refused (a wipe since [wipes]) is a write that did not happen: the
        // stage then refuses the reset, a rollback reports it was not put back.
        override fun write(phrase: ByteArray) {
            if (!me.lakko.app.backup.PhraseStore.putPhrase(applicationContext, accountIdB64, phrase, wipes)) {
                throw me.lakko.app.backup.PhraseWriteRefused()
            }
        }

        override fun delete() =
            me.lakko.app.backup.PhraseStore.deletePhrase(applicationContext, accountIdB64)
    }

    /** A recall is irreversible once the server answered, so it is not
     *  stood down; but its screen is never put over ANOTHER account's
     *  session that landed while it was out ([landKeyReset] `landHere`). */
    private fun deviceFreeFor(accountIdB64: String): Boolean =
        signedInAccountIdB64().let { it == null || it == accountIdB64 }

    private suspend fun landKeyReset(
        accountIdB64: String,
        accountIdBytes: ByteArray,
        username: String,
        seed: ByteArray,
        phrase: String,
        newSignaturePubkey: ByteArray,
        reset: KeyResetResult,
        context: String,
        /** The wipe mark the caller took when it began: the phrase row is
         *  not written back over a Forget device that ran after it. A recall
         *  begins on a device its staged wipe already cleared, which this
         *  does not refuse. */
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark,
        /** `false` when another account holds the device by now: everything
         *  is persisted for this account's next sign-in, nothing is installed
         *  or landed over the other one, and the call ends as a stale
         *  binding. */
        landHere: Boolean = true,
        /** ADR-0101 sections 7 and 8: the account key of before the reset
         *  (standard base64), or `null` when it could not be established. */
        previousKeyB64: String? = null,
        /** ADR-0101 section 10: the reset seal signed before the server
         *  step, `null` for an unsealed reset and for a recall. */
        resetSeal: ByteArray? = null,
        /** The number of the announcement the device read before the reset. */
        previousSealSeq: Long? = null,
    ) {
        // Its stores are written from here on, whatever sealed them before.
        openStoresFor(accountIdB64)
        // ---- the point of no return: persist before any further network call
        // The caller's old pair is superseded with everyone else's; install
        // the new one before the next request goes out.
        // Every key write below is refused when the account was wiped after
        // the route began ([SignInKeyWrites]).
        persistSessionPairBestEffort(accountIdB64, reset.session, wipes)
        if (landHere) installSessionPair(accountIdB64, reset.session)
        bootstrapDeviceKeyFromSeedBestEffort(
            accountIdB64 = accountIdB64,
            accountIdentitySeed = seed,
            context = context,
            wipes = wipes,
        )
        try {
            SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                AccountIdentitySeedStore.putAccountIdentitySeed(applicationContext, accountIdB64, seed)
            }
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "fresh-identity seed persist failed", cause)
        }
        DevicePhrase.store(applicationContext, accountIdB64, phrase, DevicePhrase.LandingPath.FreshIdentity, wipes)
        keyResetOwedStore.save(
            accountIdB64,
            KeyResetOwed(
                attestationB64 = base64Encode(reset.attestation),
                keyGeneration = reset.keyGeneration,
                // The mint time as the attestation carries it, read when it is
                // verified below; the response time is the fallback.
                signedAtMs = System.currentTimeMillis(),
                newSignaturePubkeyB64 = base64Encode(newSignaturePubkey),
                resetSealB64 = resetSeal?.let { base64Encode(it) },
                previousSealSeq = previousSealSeq,
            ),
        )
        // ADR-0101: the continuity announcement owed after the publish, the
        // window it opens and the previous key a returned profile or channel
        // is checked against. The window starts at the attestation's mint
        // time, corrected once it is verified ([runOwedPublish]).
        resetContinuityStore.save(
            accountIdB64,
            ResetContinuity(
                expiresAtMs = resetContinuityExpiryMs(System.currentTimeMillis()),
                previousKeyB64 = previousKeyB64,
                keyGeneration = reset.keyGeneration.toString(),
                announced = false,
                // ADR-0101 section 11: an unsealed reset gets nothing back.
                sealed = resetSeal != null,
            ),
        )
        owedStore.markPhraseOwed(accountIdB64, OwedPhraseOrigin.FreshIdentity)
        owedStore.markPublishOwed(accountIdB64)
        // ADR-0073 phase 2 / UX 16.6 — the channels this account owned under
        // the OLD keys are orphaned by the reset (their owner key derives from
        // the seed that just changed): recorded here, the one moment this
        // device knows, so the channels list says so before the person tries
        // to post. Best-effort.
        me.lakko.app.channels.OrphanedChannelsStore.recordAtReset(applicationContext, accountIdB64)
        // The DeviceGroup this device holds was founded under the OLD seed
        // and its chain on the DS belongs to the old root; the device binding
        // stored for the conversation identity was signed by the old key.
        me.lakko.app.devices.DeviceGroupLifecycle.discardForKeyReset(applicationContext, accountIdB64)
        // ADR-0074 section 3.5: a reset makes every predecessor, proven or
        // not, a superseded key. ADR-0078 section 6: the DeviceGroup the
        // re-founding below names is then the NEW seed's.
        try {
            ownPredecessorStore.clear(accountIdB64)
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "own predecessors not cleared after a reset", cause)
        }
        // G-56: the link read before names the old key (and no longer
        // verifies); a parked landing of the old keys is over.
        ownConversationKeyStore.clear(accountIdB64)
        // The DeviceGroup this device joined is the old seed's.
        me.lakko.app.devices.JoinedDeviceGroupIdStore.onDevice(applicationContext).clear(accountIdB64)
        clearParkedEarlierKeys()
        try {
            DeviceIdentityStore.deleteDeviceBinding(applicationContext, accountIdB64)
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "stale device binding not deleted (re-minted on the next bootstrap)", cause)
        }
        // A conversation-group snapshot of the old identity is unreadable to
        // the new one (MLS forward secrecy); chats come back only from the
        // account's other devices, which the reset just signed out.
        markSignedInNow(accountIdB64)
        // The keys are new: the account's backup is due under the new phrase.
        markBackupDueBestEffort(accountIdB64, context)
        if (!landHere) {
            Log.w(
                "lakko-auth",
                "account keys reset while another account holds the device; " +
                    "the publish and the phrase are owed to the account's next sign-in here",
            )
            seed.fill(0)
            throw me.lakko.app.StaleBindingException()
        }

        mutableResetThisSession.value = true

        // ---- the publish, with the attestation; each step recorded.
        var publishOwed = true
        try {
            runOwedPublish(accountIdB64, accountIdBytes, seed)
            publishOwed = owedStore.isPublishOwed(accountIdB64)
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w(
                "lakko-auth",
                "publishing the reset keys did not finish: " +
                    ((cause as? AuthHttpError)?.status?.toString()
                        ?: (cause as? me.lakko.app.discovery.DiscoveryHttpError)?.status?.toString()
                        ?: cause.javaClass.simpleName),
            )
        }

        // Stash the completion + phrase; flip to the save-phrase state.
        pendingFreshPhrase.getAndSet(
            PendingFreshPhrase(
                seed = seed,
                accountIdBytes = accountIdBytes,
                accountIdB64 = accountIdB64,
                session = reset.session,
                username = username,
                phrase = phrase,
                publishOwed = publishOwed,
            ),
        )?.seed?.fill(0)
        clearParkedRecovery()
        mutableRestoreNotice.value = null
        landedState = AuthState.SaveFreshPhrase(
            account = SessionAccount(
                accountIdB64 = accountIdB64,
                username = username,
            ),
        )
    }

    // -----------------------------------------------------------------
    // The fresh-auth proof (UX section 17)
    // -----------------------------------------------------------------

    /** The account a proof would be for: the signed-in one, or the one
     *  parked without its keys ([AuthState.NeedsRecoveryPhrase]). */
    private class ProofTarget(val accountIdBytes: ByteArray, val accountIdB64: String, val username: String)

    private fun proofTarget(): ProofTarget? {
        pendingRecovery.get()?.let { return ProofTarget(it.accountIdBytes, it.accountIdB64, it.username) }
        val session = mutableState.value as? AuthState.Session ?: return suspendedProofTarget()
        val secrets = mutableIdentitySecrets.value ?: return null
        if (base64Encode(secrets.accountId) != session.account.accountIdB64) return null
        return ProofTarget(secrets.accountId, session.account.accountIdB64, session.account.username)
    }

    /** Whether a fresh-auth proof is live for this device's account: the
     *  surfaces of UX section 17 draw no proof block while it is. */
    public fun freshProofLive(): Boolean {
        val target = proofTarget() ?: return false
        return freshAuth.hasLive(target.accountIdB64, System.currentTimeMillis())
    }

    /** The live proof's opaque grant for this device's account, or `null`.
     *  Sent on the gated routes; never stored, never logged. */
    public fun freshGrant(): String? {
        val target = proofTarget() ?: return null
        return freshAuth.live(target.accountIdB64, System.currentTimeMillis())?.grant
    }

    /** The server refused the proof (`403 fresh-auth-required`): it is gone. */
    public fun dropFreshProof() {
        freshAuth.clear()
        proofExportKey.getAndSet(null)?.wipe()
    }

    /** The export key of the password a proof was made with
     *  ([proveWithPassword]), for the account it was made for. Memory only. */
    private class ProofExportKey(val accountIdB64: String, val exportKey: ByteArray) {
        fun wipe() = exportKey.fill(0)
    }

    private val proofExportKey: AtomicReference<ProofExportKey?> = AtomicReference(null)

    /** How this session was landed (UX 17.6). */
    public fun sessionLanding(): SessionLanding = sessionLandingKind

    /** Whether this device knows the username of the account a proof is for
     *  (a passkey sign-in that named no account does not): without it the
     *  proof block shows the sign-in screen's username field too. */
    public fun proofUsernameKnown(): Boolean = proofTarget()?.username?.isNotBlank() == true

    /** The username of the account a proof would be for, when this device
     *  knows it. */
    public fun proofUsername(): String? = proofTarget()?.username?.takeIf { it.isNotBlank() }

    /** Whether the reset warning screen must show the proof block (UX
     *  17.2): no live fresh-auth proof is held for the parked account. */
    public fun resetNeedsProof(): Boolean = !freshProofLive()

    /**
     * Whether the account has at least one passkey, asked with the current
     * session; `null` when the server could not say. The proof block offers
     * `Use a passkey instead` only on `true`.
     */
    public suspend fun accountHasPasskey(): Boolean? {
        val token = sessionTokenProvider.current()
            ?: pendingRecovery.get()?.sessionToken
            ?: mutableIdentitySecrets.value?.sessionToken
            ?: suspensionController.credentials()?.restrictedToken
            ?: return null
        return try {
            WebauthnClient().use { client ->
                client.setSessionToken(token)
                client.listCredentials().credentials.isNotEmpty()
            }
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "could not list the account's passkeys: ${cause.javaClass.simpleName}")
            null
        }
    }

    /**
     * Prove who is asking with the account password (UX 17.1): the same
     * `/login/start` + `/login/finish` the sign-in screen runs, by the login
     * handle of the account's username (or, when this device does not know
     * it, of [typedUsername]). The pair it returns belongs to the same
     * account at the same generation and replaces the live (or parked) one;
     * NO other effect of a sign-in runs: no state change, no landing rule,
     * no wipe, no handle re-bind, no device-key rewrite, no push subscribe.
     * A name that signs in to a DIFFERENT account is answered as a wrong
     * password and nothing of that sign-in is installed.
     *
     * @throws FreshAuthWrongPassword the password is wrong. Nothing changed.
     * @throws AuthClientArgError no account to prove for, or no usable name.
     * @throws AuthHttpError a limit (`429`), an outage.
     * @throws AuthNetworkError offline.
     */
    public suspend fun proveWithPassword(password: ByteArray, typedUsername: String? = null) {
        val target = proofTarget() ?: throw AuthClientArgError(
            "no account to prove for",
            me.lakko.app.l10n.UiText("common.error.session_not_ready"),
        )
        if (password.isEmpty()) throw FreshAuthRequired()
        val parked = pendingRecovery.get()
        val named = resolveNamedSignIn(null, proofSignInName(target.username, typedUsername), loginHandleSource)
        val result = try {
            // The proof's sign-in replaces the session pair, so it must name
            // this device like the pair it replaces.
            authClientFactory().use { it.login(named.handle, password, landingDeviceId(target.accountIdB64)) }
        } catch (cause: PasswordLoginRejected) {
            // The OPAQUE finish refused the server's answer on this device:
            // the password does not open the envelope.
            throw FreshAuthWrongPassword()
        } catch (cause: AuthHttpError) {
            // ADR-0099 - a suspended account's password sign-in answers the
            // restricted session and a fresh grant: that is the proof.
            cause.suspended?.let { credentials ->
                proofWhileSuspended(target.accountIdB64, credentials)
                return
            }
            if (isWrongPasswordFailure(cause, localOpaqueFailure = false)) throw FreshAuthWrongPassword()
            throw cause
        }
        try {
            val accountIdB64 = base64Encode(result.accountId)
            if (accountIdB64 != target.accountIdB64) {
                // The name signs in to another account: that is not this
                // account's password. Its session is not installed and its
                // proof is not kept.
                Log.w("lakko-auth", "the proof's password sign-in named another account; refused")
                throw FreshAuthWrongPassword()
            }
            installProofSessionPair(accountIdB64, parked, result.session)
            freshAuth.put(accountIdB64, result.freshGrant, result.freshGrantExpiresAtMs, System.currentTimeMillis())
            if (!freshAuth.hasLive(accountIdB64, System.currentTimeMillis())) {
                throw AuthHttpError(200, "/login/finish", "no fresh-auth proof in the password login's answer")
            }
            // ADR-0101 sections 7 and 10: the password just proven is what
            // seals a reset and locks the owned channels. Its export key is
            // kept for this account while the proof lasts, in memory only.
            proofExportKey.getAndSet(ProofExportKey(accountIdB64, result.exportKey.copyOf()))?.wipe()
        } finally {
            result.exportKey.fill(0)
            result.sessionKey.fill(0)
        }
    }

    /**
     * Prove who is asking with a passkey (UX 17.1): the passkey sign-in
     * ceremony run again, limited to this account's passkeys. The pair it
     * returns replaces the live (or parked) one for the SAME account, with
     * no other effect of a sign-in. A passkey of another account installs
     * nothing.
     *
     * @throws PasskeyCancelled the person dismissed the sheet (not an error).
     * @throws FreshAuthOtherAccount the passkey belongs to another account.
     * @throws AuthClientArgError any other failure of the ceremony.
     */
    public suspend fun proveWithPasskey(activityContext: Context) {
        val target = proofTarget() ?: throw AuthClientArgError(
            "no account to prove for",
            me.lakko.app.l10n.UiText("common.error.session_not_ready"),
        )
        val parked = pendingRecovery.get()
        val assertion = try {
            runPasskeyCeremony(
                activityContext,
                accountIdB64Url = me.lakko.app.webauthn.passkeyStartAccountId(target.accountIdBytes),
                wipes = me.lakko.app.account.AccountStoreGate.wipeMark(),
            )
        } catch (cause: me.lakko.app.webauthn.WebauthnHttpError) {
            // ADR-0099 - as for the password proof above.
            val credentials = cause.suspended ?: throw cause
            if (credentials.accountIdB64 != target.accountIdB64) throw FreshAuthOtherAccount()
            proofWhileSuspended(target.accountIdB64, credentials)
            return
        }
        try {
            if (!accountIdOfAssertion(assertion).contentEquals(target.accountIdBytes)) {
                Log.w("lakko-auth", "the proof's passkey belongs to another account; refused")
                throw FreshAuthOtherAccount()
            }
            installProofSessionPair(target.accountIdB64, parked, assertion.session)
            freshAuth.put(
                target.accountIdB64,
                assertion.freshGrant,
                assertion.freshGrantExpiresAtMs,
                System.currentTimeMillis(),
                byPassword = false,
            )
            if (!freshAuth.hasLive(target.accountIdB64, System.currentTimeMillis())) {
                throw AuthClientArgError(
                    "no fresh-auth proof in the passkey sign-in's answer",
                    me.lakko.app.l10n.UiText("proof.passkey.failed"),
                )
            }
        } finally {
            assertion.prfOutput?.fill(0)
        }
    }

    /**
     * ADR-0099 - a proof's sign-in of a suspended account: the refusal carries
     * fresh restricted credentials and the fresh-auth grant. Served like a
     * probe's answer; the grant becomes the proof.
     */
    private fun proofWhileSuspended(accountIdB64: String, credentials: SuspendedCredentials) {
        if (credentials.accountIdB64 != accountIdB64) throw FreshAuthWrongPassword()
        val ui = suspensionController.ui.value
        suspensionController.enter(
            credentials,
            canRead = ui?.canRead ?: (mutableState.value is AuthState.Session && signedInAccountIdB64() == accountIdB64),
        )
        if (!freshAuth.hasLive(accountIdB64, System.currentTimeMillis())) {
            throw AuthHttpError(403, "/login/finish", "no fresh-auth proof in the suspended sign-in's answer")
        }
    }

    /**
     * Swap in the session pair a proof's sign-in returned, for the same
     * account: the parked pair while the device waits for its keys, else the
     * live session's. If the context changed meanwhile (sign-out, a landing,
     * another account), nothing is installed and the proof is refused.
     */
    private fun installProofSessionPair(accountIdB64: String, parked: PendingRecovery?, pair: SessionPair) {
        if (parked != null) {
            if (!pendingRecovery.compareAndSet(parked, parked.copy(session = pair))) {
                val current = pendingRecovery.get()
                if (current == null || current.accountIdB64 != accountIdB64) {
                    throw AuthClientArgError("no pending identity recovery — sign in first")
                }
                pendingRecovery.set(current.copy(session = pair))
            }
            installPendingSessionPair(accountIdB64, pair)
            return
        }
        val live = mutableIdentitySecrets.value
        if (live == null || base64Encode(live.accountId) != accountIdB64 || signedInAccountIdB64() != accountIdB64) {
            throw AuthClientArgError(
                "the session changed while the proof was checked",
                me.lakko.app.l10n.UiText("common.error.session_not_ready"),
            )
        }
        persistSessionPairBestEffort(accountIdB64, pair)
        installSessionPair(accountIdB64, pair)
        mutableIdentitySecrets.value = live.copy(session = pair)
    }

    // -----------------------------------------------------------------
    // The reset's second factor (ADR-0073 amended 2026-11-26, UX 15.1b/c)
    // -----------------------------------------------------------------

    /** What the reset holds between the confirmed factor and the button.
     *  Memory only; wiped when it is used, replaced or dropped. */
    private class ResetFactorHeld(
        val accountIdB64: String,
        val grant: ResetFactorGrant,
        val confirmed: ResetFactorConfirmed,
        /** The account's announcement the prediction was made from. */
        val announcement: SealAnnouncementView?,
        /** The seal keys this device can sign with, in order. */
        val options: List<ResetSealOption>,
    ) {
        fun wipe() = options.forEach { it.secret.wipe() }
    }

    private val resetFactor: AtomicReference<ResetFactorHeld?> = AtomicReference(null)

    /** The confirmed factor of the parked account while it stands, else
     *  `null` (never confirmed, run out, or another account). */
    public fun resetFactorConfirmed(): ResetFactorConfirmed? {
        val target = proofTarget() ?: return null
        val held = resetFactor.get() ?: return null
        if (held.accountIdB64 != target.accountIdB64) return null
        return held.confirmed.takeIf { resetFactorLive(it, System.currentTimeMillis()) }
    }

    /** The account's published seal announcement, as the reset needs it:
     *  read (present or absent), or not read (brief 5). */
    private suspend fun readSealsForReset(accountIdBytes: ByteArray): SealRead = try {
        SealRead.Read(readPublishedSeals(accountIdBytes)?.second)
    } catch (cause: Throwable) {
        if (cause is kotlinx.coroutines.CancellationException) throw cause
        Log.w("lakko-auth", "the account's published protection was not read: ${cause.javaClass.simpleName}")
        SealRead.NotRead
    }

    /**
     * `Try again` under [SealPrediction.Unreadable] (brief 5): read the
     * account's published protection again for the held factor, which is
     * kept while it is valid. Returns the confirmation with the new
     * prediction (still [SealPrediction.Unreadable] when the read failed
     * again), or `null` when no factor is held any more.
     */
    public suspend fun retryResetSealRead(): ResetFactorConfirmed? {
        val held = resetFactor.get() ?: return null
        if (!resetFactorLive(held.confirmed, System.currentTimeMillis())) return null
        val accountIdBytes = proofTarget()?.takeIf { it.accountIdB64 == held.accountIdB64 }?.accountIdBytes ?: return null
        val (read, prediction) = readSealPrediction(
            { readSealsForReset(accountIdBytes) },
            held.options.map { SealCandidate(it.entry) },
        )
        val confirmed = ResetFactorConfirmed(
            factor = held.confirmed.factor,
            expiresAtMs = held.confirmed.expiresAtMs,
            prediction = prediction,
        )
        val next = ResetFactorHeld(held.accountIdB64, held.grant, confirmed, (read as? SealRead.Read)?.announcement, held.options)
        // The options move to the new holder: the old one is not wiped.
        if (!resetFactor.compareAndSet(held, next)) return resetFactor.get()?.confirmed
        return confirmed
    }

    /** The reset panel closed, or the server refused the confirmation: it is
     *  gone. */
    public fun dropResetFactor() {
        resetFactor.getAndSet(null)?.wipe()
    }

    /** Whether a PASSWORD proof is live for the account a reset would be
     *  for: the factor section then draws no password block (UX 15.1b). A
     *  passkey sign-in does not stand in for the password here. */
    public fun resetPasswordProofLive(): Boolean {
        val target = proofTarget() ?: return false
        return freshAuth.livePassword(target.accountIdB64, System.currentTimeMillis()) != null
    }

    /**
     * The three second ways in of the account a reset would be for (UX
     * 15.1b: "the rows are the factors this account has; the device is
     * signed in and asks the server"), read with its session. `null` when
     * the server could not be asked.
     */
    public suspend fun resetAccountFactors(): AccountFactors? {
        val token = sessionTokenProvider.current() ?: pendingRecovery.get()?.sessionToken ?: return null
        val status = try {
            authClientFactory().use { it.recoveryEmailStatus(token) }
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "the account's factors were not read: ${cause.javaClass.simpleName}")
            return null
        }
        return accountFactors(status, accountHasPasskey())
    }

    /**
     * The password, checked FIRST (UX 15.1b): a live password proof, else a
     * sign-in with [password] (which makes one). A wrong password stops
     * here: the factor is not tried and an authenticator code is not used
     * up. Returns the account and the password proof's grant.
     *
     * @throws FreshAuthWrongPassword wrong password.
     * @throws FreshAuthRequired no live password proof and no password typed.
     */
    private suspend fun resetPasswordGrant(password: ByteArray?, typedUsername: String?): Pair<ProofTarget, String> {
        val target = proofTarget() ?: throw AuthClientArgError(
            "no account to reset",
            me.lakko.app.l10n.UiText("common.error.session_not_ready"),
        )
        freshAuth.livePassword(target.accountIdB64, System.currentTimeMillis())?.let { return target to it.grant }
        if (password == null || password.isEmpty()) throw FreshAuthRequired()
        proveWithPassword(password, typedUsername)
        val proof = freshAuth.livePassword(target.accountIdB64, System.currentTimeMillis()) ?: throw FreshAuthRequired()
        return target to proof.grant
    }

    private suspend fun resetSessionToken(): String =
        sessionTokenProvider.current() ?: pendingRecovery.get()?.sessionToken
            ?: throw AuthClientArgError("no session", me.lakko.app.l10n.UiText("common.error.session_not_ready"))

    /**
     * A factor was confirmed: decide on THIS device whether the reset would
     * be sealed (UX 15.1c, ADR-0101 section 10) and hold everything the
     * reset needs. The account's current announcement is read from the
     * directory (public); the server is never asked whether the reset will
     * be sealed. A directory that cannot be read predicts NOTHING (brief 5,
     * 2026-11-28): [SealPrediction.Unreadable], the reset refused until a
     * read succeeds ([retryResetSealRead]). Never an unsealed fallback.
     */
    private suspend fun holdResetFactor(
        target: ProofTarget,
        grant: ResetFactorGrant,
        factor: FactorKind,
        passkey: SealSecret.Passkey?,
    ): ResetFactorConfirmed {
        val exportKey = proofExportKey.get()?.takeIf { it.accountIdB64 == target.accountIdB64 }?.exportKey?.copyOf()
            ?: pendingRecovery.get()?.takeIf { it.accountIdB64 == target.accountIdB64 }?.exportKey
                ?.takeIf { it.size == ExportKeyStore.EXPORT_KEY_LENGTH }?.copyOf()
            ?: try {
                ExportKeyStore.getExportKey(applicationContext, target.accountIdB64)
            } catch (_: Throwable) {
                null
            }
        val phrase = try {
            DevicePhrase.read(applicationContext, target.accountIdB64)
        } catch (_: Throwable) {
            null
        }
        val options = resetSealOptions(sealCore, exportKey, passkey, phrase)
        val (read, prediction) = readSealPrediction(
            { readSealsForReset(target.accountIdBytes) },
            options.map { SealCandidate(it.entry) },
        )
        val announcement = (read as? SealRead.Read)?.announcement
        val confirmed = ResetFactorConfirmed(factor = factor, expiresAtMs = grant.expiresAtMs, prediction = prediction)
        resetFactor.getAndSet(ResetFactorHeld(target.accountIdB64, grant, confirmed, announcement, options))?.wipe()
        return confirmed
    }

    /**
     * Confirm the reset with the authenticator's six digits. The password is
     * checked first ([resetPasswordGrant]).
     *
     * @throws FreshAuthWrongPassword / [FreshAuthRequired] the password.
     * @throws AuthHttpError `401 factor-refused` (a wrong code), `429`.
     */
    public suspend fun resetConfirmTotp(
        code: String,
        password: ByteArray? = null,
        typedUsername: String? = null,
    ): ResetFactorConfirmed {
        val (target, passwordGrant) = resetPasswordGrant(password, typedUsername)
        val grant = try {
            authClientFactory().use { it.resetFactorTotp(resetSessionToken(), passwordGrant, code) }
        } catch (err: AuthHttpError) {
            if (isFreshAuthRequired(err)) dropFreshProof()
            throw err
        }
        return holdResetFactor(target, grant, FactorKind.Totp, passkey = null)
    }

    /** `Send code` of the reset's email row: the same answer whether or not
     *  [address] is the account's (UX 15.1b). The password is checked first. */
    public suspend fun resetEmailStart(
        address: String,
        password: ByteArray? = null,
        typedUsername: String? = null,
    ): EmailRecoverStartResponse {
        val (target, passwordGrant) = resetPasswordGrant(password, typedUsername)
        val named = resolveNamedSignIn(null, proofSignInName(target.username, typedUsername), loginHandleSource)
        return try {
            authClientFactory().use {
                it.resetFactorEmailStart(resetSessionToken(), passwordGrant, named.handle, address, deviceLanguageTag())
            }
        } catch (err: AuthHttpError) {
            if (isFreshAuthRequired(err)) dropFreshProof()
            throw err
        }
    }

    /** The mailed code of the reset's email row (five tries per code). */
    public suspend fun resetEmailFinish(challengeId: String, code: String): ResetFactorConfirmed {
        val (target, passwordGrant) = resetPasswordGrant(null, null)
        val grant = try {
            authClientFactory().use { it.resetFactorEmailFinish(resetSessionToken(), passwordGrant, challengeId, code) }
        } catch (err: AuthHttpError) {
            if (isFreshAuthRequired(err)) dropFreshProof()
            throw err
        }
        return holdResetFactor(target, grant, FactorKind.Email, passkey = null)
    }

    /**
     * Confirm the reset with one of the account's passkeys: the action
     * ceremony bound to "reset this account's keys", asking the passkey for
     * its reset-seal secret in the same gesture (ADR-0101 section 10). A
     * passkey that gives none still confirms the reset; it then does not
     * seal it (on Android below API 34 the request for the secret is dropped
     * by the system at creation, so such a passkey never does).
     *
     * @throws PasskeyCancelled the sheet was dismissed.
     */
    public suspend fun resetConfirmPasskey(
        activityContext: Context,
        password: ByteArray? = null,
        typedUsername: String? = null,
    ): ResetFactorConfirmed {
        val (target, passwordGrant) = resetPasswordGrant(password, typedUsername)
        val token = resetSessionToken()
        val extras = try {
            WebauthnClient().use { client ->
                client.setSessionToken(token)
                client.assertResetKeys(activityContext, target.accountIdBytes)
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: WebauthnUserCancelledError) {
            throw PasskeyCancelled()
        }
        val secret = extras.sealPrfOutput?.let { prf ->
            me.lakko.app.webauthn.base64UrlOrNull(extras.credentialIdB64)?.let { SealSecret.Passkey(prf, it) }
        }
        val grant = try {
            authClientFactory().use { it.resetFactorPasskey(token, passwordGrant) }
        } catch (err: Throwable) {
            secret?.wipe()
            if (err is AuthHttpError && isFreshAuthRequired(err)) dropFreshProof()
            throw err
        }
        return holdResetFactor(target, grant, FactorKind.Passkey, passkey = secret)
    }

    // -----------------------------------------------------------------
    // Changing the password needs a proof too (UX 17.8, first bullet)
    // -----------------------------------------------------------------

    /**
     * Whether the password may be replaced now: a live fresh-auth proof, or
     * the local three-word check passed in the last ten minutes
     * ([passwordChangeAllowed]). A bare session is not enough.
     */
    public fun passwordChangeUnlocked(): Boolean {
        val accountIdB64 = signedInAccountIdB64() ?: return false
        val now = System.currentTimeMillis()
        // UX 19.6 - "It was not me" on a device that holds the keys.
        if ((noticePasswordUnlockUntilMs[accountIdB64] ?: 0L) > now) return true
        // A guest that just chose a username sets its FIRST password: the
        // account has no known password to prove.
        if (protectionStore.firstPasswordOwed(accountIdB64)) return true
        return passwordChangeAllowed(
            proofLive = freshAuth.hasLive(accountIdB64, now),
            wordsCheckedAtMs = wordsCheckedAtMs[accountIdB64],
            nowMs = now,
        )
    }

    /**
     * The local three-word check as the gate of a password change, for the
     * person who forgot the password: the words are compared with the phrase
     * this device holds; no server takes part. `true` unlocks the change for
     * ten minutes and clears the budget; `false` is a miss (the caller counts
     * it with [recordThreeWordsMiss]); `null` when this device holds no
     * phrase for the signed-in account. Reads Keystore-backed storage: call
     * it off the main thread.
     */
    public fun checkThreeWordsForPasswordChange(positions: ByteArray, words: List<String>): Boolean? {
        val accountIdB64 = (mutableState.value as? AuthState.Session)?.account?.accountIdB64 ?: return null
        if (!protectionStore.phraseSaved(accountIdB64)) return null
        val phrase = DevicePhrase.read(applicationContext, accountIdB64) ?: return null
        val matched = RecoveryMnemonic.fromPhrase(phrase).use { phraseCheckWords(it, positions, words) }
        if (matched) {
            wordsCheckedAtMs[accountIdB64] = System.currentTimeMillis()
            threeWordsBudgetStore.clear(accountIdB64)
        }
        return matched
    }

    /** Whether this device holds the recovery phrase of the signed-in
     *  account (so the three-word check can be offered). Off the main thread. */
    public fun holdsPhraseForPasswordChange(): Boolean {
        val accountIdB64 = (mutableState.value as? AuthState.Session)?.account?.accountIdB64 ?: return false
        // ADR-0075 - three words exist only for a phrase-protected account.
        if (!threeWordsSurfaceOffered(protectionStore.phraseSaved(accountIdB64))) return false
        return DevicePhrase.read(applicationContext, accountIdB64) != null
    }

    /**
     * Verify a key-reset attestation on this device before it is handed to
     * discovery or the DS (ADR-0073 section 2.2): the signature under the
     * attest verifying key, and its binding to THIS account and the NEW key.
     * The build-time pinned key ([DeviceAttestKey.pinnedKey]) is used when
     * present — fail closed; when no key is pinned the JWKS endpoint is
     * consulted, as every other verifier of that key does, and a fetch that
     * fails leaves the attestation unused ([PublishOwedReason.Unverified],
     * retried later). Freshness is NOT checked here: the 30-day bound is
     * [attestationAgeAt]'s, and the server side checks none.
     *
     * Returns `null` when the attestation is usable, else the reason it is
     * not.
     */
    private suspend fun verifyResetAttestationLocally(
        attestation: ByteArray,
        accountIdBytes: ByteArray,
        newSignaturePubkey: ByteArray,
    ): ResetAttestationVerdict {
        val key = me.lakko.app.devices.DeviceAttestKey.pinnedKey() ?: try {
            me.lakko.app.devices.DeviceAttestKey.fetch()
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "no pinned attest key and the JWKS could not be fetched; the reset attestation is unused")
            return ResetAttestationVerdict.Unusable(PublishOwedReason.Unverified(cause))
        }
        return try {
            val verified = uniffi.lakko_ffi_uniffi.verifyKeyResetAttestation(
                attestation = attestation,
                attestVerifyingKey = key,
                expectedAccountId = accountIdBytes,
                expectedPubkey = newSignaturePubkey,
            )
            ResetAttestationVerdict.Usable(signedAtMs = verified.signedAtMillis)
        } catch (cause: FfiException) {
            Log.w("lakko-auth", "the key-reset attestation does not verify on this device: ${cause.javaClass.simpleName}")
            ResetAttestationVerdict.Unusable(PublishOwedReason.Refused(cause))
        }
    }

    private sealed interface ResetAttestationVerdict {
        class Usable(val signedAtMs: Long) : ResetAttestationVerdict

        class Unusable(val reason: PublishOwedReason) : ResetAttestationVerdict
    }

    /**
     * ADR-0073 section 2.3 step 3: `POST /discovery/identity` with the new
     * bundle, the genesis self-signature and attestation as a first publish
     * carries, AND the key-reset attestation. `409 key-generation-not-newer`
     * on a retry means the upload already landed.
     */
    private suspend fun uploadResetBundle(
        accountIdBytes: ByteArray,
        accountIdentitySeed: ByteArray,
        attestation: ByteArray,
        resetSeal: ByteArray? = null,
    ): KeyResetStepOutcome {
        val sessionToken = sessionTokenProvider.current()
            ?: mutableIdentitySecrets.value?.sessionToken
            ?: pendingFreshPhrase.get()?.sessionToken
            ?: return KeyResetStepOutcome.Retry(AuthClientArgError("no session to publish with"))
        val error: Throwable? = try {
            val discovery = discoveryClientFactory()
            try {
                discovery.setSessionToken(sessionToken)
                Identity.fromSeed(accountIdentitySeed).use { identity ->
                    val signaturePubkey = identity.signaturePublicKey()
                    discovery.uploadIdentityBundle(
                        accountId = accountIdBytes,
                        signaturePubkey = signaturePubkey,
                        x25519Pubkey = identity.x25519PublicKey(),
                        x25519Binding = uniffi.lakko_ffi_uniffi.signX25519Binding(identity),
                        supersessionProofB64 = null,
                        leafAuth = signLeafGenesis(identity.ed25519Seed(), transparencyAccountKey(accountIdBytes)),
                        genesisAttest = mintGenesisAttestBestEffort(sessionToken, identity, accountIdBytes),
                        keyResetAttest = attestation,
                        resetSeal = resetSeal,
                    )
                }
            } finally {
                discovery.close()
            }
            null
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            cause
        }
        return discoveryResetOutcome(error)
    }

    /**
     * ADR-0073 section 2.3 step 4: found the DeviceGroup anew under the id
     * the NEW seed derives and claim its journal
     * ([me.lakko.app.devices.DeviceGroupJournalAccess.refoundAfterKeyReset]).
     */
    private suspend fun reRootDeviceGroup(
        accountIdBytes: ByteArray,
        accountIdB64: String,
        accountIdentitySeed: ByteArray,
    ): KeyResetStepOutcome =
        try {
            me.lakko.app.ds.DsClient().use { ds ->
                me.lakko.app.devices.DeviceGroupJournalAccess.refoundAfterKeyReset(
                    context = applicationContext,
                    accountIdBytes = accountIdBytes,
                    accountIdB64 = accountIdB64,
                    accountIdentitySeed = accountIdentitySeed,
                    ds = ds,
                )
            }
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            KeyResetStepOutcome.Retry(cause)
        }

    /**
     * "Try again" on the phrase screen while the publish of the reset is
     * owed (UX 15.4): repeats only the publishing steps that did not land,
     * with the stored attestation, and never resets the keys a second time.
     * Throws what the failing step threw (offline, `429`, `503`); on success
     * the phrase screen shows the words.
     */
    public suspend fun retryFreshPublish() {
        val pending = pendingFreshPhrase.get()
            ?: throw AuthClientArgError("no pending fresh-identity phrase")
        if (!pending.publishOwed) return
        val seed = pending.seed.copyOf()
        try {
            runOwedPublish(pending.accountIdB64, pending.accountIdBytes, seed)
        } finally {
            seed.fill(0)
        }
        if (owedStore.isPublishOwed(pending.accountIdB64)) return
        // Only clear the flag on the stash this call started from.
        pendingFreshPhrase.compareAndSet(pending, pending.copy(publishOwed = false))
    }

    /**
     * ADR-0017 lost-everything fallback — finish the session once the user
     * has acknowledged the new recovery phrase. Valid ONLY while a
     * [PendingFreshPhrase] is parked. Hands the fresh seed into the live
     * [IdentitySecrets] (empty exportKey — ACCESS-only) and flips to
     * [AuthState.Session]. Mirror of the web `confirmFreshPhraseSaved`.
     */
    /** The just-minted fresh recovery phrase, for the
     *  [AuthState.SaveFreshPhrase] screen to display. `null` outside that
     *  flow. Kept off the [AuthState] object so it is not threaded through
     *  the router (mirror of the web `freshPhrase()` accessor). */
    public fun freshPhrase(): String? = pendingFreshPhrase.get()?.phrase

    /**
     * ADR-0037 §6 (G-11) — suspend until the user decides whether to accept a
     * STALE backup head. Publishes the prompt on [staleOverridePrompt] and awaits
     * the UI's [resolveStaleOverride]. Returns `true` only on an explicit accept.
     * The `finally` clears the prompt so a cancelled coroutine never leaves a
     * dangling dialog. Mirror of the web `defaultStaleConfirm` seam — but never a
     * silent default: with no UI wired the deferred never completes, so the
     * restore stays blocked rather than auto-accepting (invariant #4).
     */
    private suspend fun awaitStaleOverride(reason: me.lakko.app.backup.RestoreReason): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        staleOverrideDeferred.set(deferred)
        mutableStaleOverridePrompt.value = StaleOverridePrompt(reason)
        return try {
            deferred.await()
        } finally {
            mutableStaleOverridePrompt.value = null
            staleOverrideDeferred.compareAndSet(deferred, null)
        }
    }

    /**
     * ADR-0037 §6 (G-11) — resolve the pending stale-override decision from the
     * UI's destructive confirm dialog. `accepted = true` proceeds with the older
     * (verified-authentic) backup; `false` aborts the restore. No-op when no
     * decision is pending.
     */
    public fun resolveStaleOverride(accepted: Boolean) {
        val deferred = staleOverrideDeferred.getAndSet(null) ?: return
        mutableStaleOverridePrompt.value = null
        deferred.complete(accepted)
    }

    /** Dismiss the backup-rollback hard-refusal alarm banner (ADR-0037 §6). */
    public fun dismissRollbackAlert() {
        mutableRollbackAlert.value = null
    }

    /**
     * ADR-0073 section 4.2 — the directory check of a landing that holds the
     * phrase seed, fire-and-forget: read the published bundle BEFORE any
     * upload; equal keys re-publish ours (where the landing did before),
     * other keys at a higher generation sign this device out
     * ([onKeysSuperseded]), other keys at the same generation show the
     * blocking screen ([onPublishedKeyMismatch]). Never while a reset's
     * publish is owed on this device: the owed retry publishes then.
     *
     * The coroutine owns its copies of [accountIdBytes] and
     * [accountIdentitySeed] and zeroizes the seed. A logout (or a sign-in to
     * another account) while the read is out makes it stand down.
     */
    private fun refreshPublishedIdentityInBackground(
        landing: IdentityLanding,
        accountIdB64: String,
        accountIdBytes: ByteArray,
        accountIdentitySeed: ByteArray,
    ) {
        if (owedStore.isPublishOwed(accountIdB64)) return
        // A rotation this device runs publishes the identity itself, with
        // the proof and the attestation.
        if (rotationOwedStore.load(accountIdB64)?.let { it.commitSent || it.committed } == true) return
        val accountId = accountIdBytes.copyOf()
        val seed = accountIdentitySeed.copyOf()
        pushScope.launchBound(accountBinding, start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            try {
                publishIdentityFor(
                    landing = landing,
                    accountIdB64 = accountIdB64,
                    accountId = accountId,
                    accountIdentitySeed = seed,
                )
            } catch (cause: Throwable) {
                if (cause is kotlinx.coroutines.CancellationException) throw cause
                // The refresh modes never throw on a directory failure; this
                // covers deriving the identity itself.
                Log.w("lakko-auth", "identity bundle refresh failed", cause)
            } finally {
                seed.fill(0)
            }
        }
    }

    /**
     * The silent restore's half (ADR-0073 section 3.3 and 4.2): refresh the
     * access token first - a reset the server already knows about is then
     * learned from the refresh refusal, before anything is read or written -
     * then run the same directory check a sign-in runs. Offline, the refresh
     * fails quietly and the check reads nothing (nothing is uploaded).
     */
    private fun refreshThenCheckPublishedIdentityInBackground(
        accountIdB64: String,
        accountIdBytes: ByteArray,
        accountIdentitySeed: ByteArray,
    ) {
        val accountId = accountIdBytes.copyOf()
        val seed = accountIdentitySeed.copyOf()
        pushScope.launchBound(accountBinding) {
            try {
                sessionTokenProvider.refreshNow()
                if (mutableKeyResetSignOut.value != null) return@launchBound
                if (mutableIdentitySecrets.value?.accountId?.contentEquals(accountId) != true) return@launchBound
                if (owedStore.isPublishOwed(accountIdB64)) return@launchBound
                if (rotationOwedStore.load(accountIdB64)?.let { it.commitSent || it.committed } == true) {
                    return@launchBound
                }
                publishIdentityFor(
                    landing = IdentityLanding.SESSION_RESTORE,
                    accountIdB64 = accountIdB64,
                    accountId = accountId,
                    accountIdentitySeed = seed,
                )
            } catch (cause: Throwable) {
                if (cause is kotlinx.coroutines.CancellationException) throw cause
                Log.w("lakko-auth", "identity bundle check after restore failed", cause)
            } finally {
                seed.fill(0)
            }
        }
    }

    /**
     * Publish the identity bundle for [landing] (the policy lives on
     * [identityPublicationFor] / [publishIdentity]) from the canonical
     * AccountIdentity derived from [accountIdentitySeed]. The bearer is the
     * provider's current token for the account (the transport substitutes
     * it; the captured one only names the account).
     *
     * The short-lived `Identity` handle is safe HERE because the bundle carries
     * public keys only, and `Identity.fromSeed` is deterministic — the keys are
     * byte-identical to the long-lived Identity `ChatRepository` builds from
     * the same seed. Never mint a KeyPackage from this handle: its private keys
     * would die with it (`ChatRepository.republishKeyPackage` owns KeyPackages).
     *
     * Throws only for [IdentityPublication.GENESIS] (or when the identity cannot
     * be derived); the caller does not own [accountIdentitySeed]'s wipe here.
     */
    private suspend fun publishIdentityFor(
        landing: IdentityLanding,
        accountIdB64: String,
        accountId: ByteArray,
        accountIdentitySeed: ByteArray,
    ): IdentityPublicationResult {
        val pair = sessionTokenProvider.peek()
            ?: mutableIdentitySecrets.value?.session
            ?: throw AuthClientArgError("no session to publish with")
        val sessionToken = pair.accessToken
        val discovery = discoveryClientFactory()
        try {
            discovery.setSessionToken(sessionToken)
            return Identity.fromSeed(accountIdentitySeed).use { identity ->
                val ports = object : IdentityPublicationPorts {
                    override val signaturePubkey: ByteArray = identity.signaturePublicKey()
                    override val x25519Pubkey: ByteArray = identity.x25519PublicKey()
                    override val ownKeyGeneration: Long = pair.keyGeneration
                    override val ownPredecessors: List<ByteArray> = ownPredecessorKeys(accountIdB64)

                    // ADR-0073 "publish owed": the reset this device made and
                    // has not published yet is never read as another reset.
                    override val owedResetPublish: OwedResetPublish? =
                        keyResetOwedStore.load(accountIdB64)?.takeIf { !it.discoveryPublished }?.let {
                            OwedResetPublish(base64Decode(it.newSignaturePubkeyB64), it.keyGeneration)
                        }

                    override suspend fun fetchPublished(): PublishedIdentityKeys? =
                        discovery.identityFetch(accountId)?.let {
                            // G-56 (contract 2.1): a kept device keeps what it
                            // reads of its own conversation link; a key it
                            // lacks parks it at the next landing.
                            if (base64Decode(it.signature_pubkey).contentEquals(signaturePubkey)) {
                                recordOwnLinkBestEffort(accountIdB64, it.conversation_link, signaturePubkey)
                            }
                            PublishedIdentityKeys(
                                signaturePubkey = base64Decode(it.signature_pubkey),
                                x25519Pubkey = base64Decode(it.x25519_pubkey),
                                keyGeneration = it.key_generation,
                                x25519BindingValid = me.lakko.app.discovery.X25519Bindings.boundX25519Key(
                                    it.signature_pubkey,
                                    it.x25519_pubkey,
                                    it.x25519_binding,
                                ) != null,
                            )
                        }

                    override suspend fun upload(withGenesisAuth: Boolean) {
                        // G-30 #2 (ADR-0019): a publish that may be the account's
                        // first log entry authorises it with a genesis
                        // self-signature over the (account_key, pubkey) binding;
                        // ADR-0036 adds the auth attestation (best-effort, so a
                        // mint failure never blocks the publish).
                        val leafAuth = if (withGenesisAuth) {
                            signLeafGenesis(identity.ed25519Seed(), transparencyAccountKey(accountId))
                        } else {
                            null
                        }
                        val genesisAttest = if (withGenesisAuth) {
                            mintGenesisAttestBestEffort(sessionToken, identity, accountId)?.also {
                                // ADR-0074 - auth signed this key, so it is
                                // the recorded one.
                                genesisRecorded.markRecorded(accountIdB64, base64Encode(signaturePubkey))
                            }
                        } else {
                            null
                        }
                        discovery.uploadIdentityBundle(
                            accountId = accountId,
                            signaturePubkey = signaturePubkey,
                            x25519Pubkey = x25519Pubkey,
                            x25519Binding = uniffi.lakko_ffi_uniffi.signX25519Binding(identity),
                            supersessionProofB64 = null,
                            leafAuth = leafAuth,
                            genesisAttest = genesisAttest,
                        )
                    }

                    override fun isStillCurrent(): Boolean =
                        mutableIdentitySecrets.value?.accountId?.contentEquals(accountId) == true

                    override fun onStaleKeys(verdict: LandingVerdict) {
                        when (verdict) {
                            LandingVerdict.StaleKeys -> onKeysSuperseded(accountIdB64)
                            LandingVerdict.KeyMismatch -> onPublishedKeyMismatch(accountIdB64)
                            is LandingVerdict.Proceed,
                            LandingVerdict.OwnPredecessorPublished,
                            LandingVerdict.OwnResetPublishOwed,
                            -> Unit
                        }
                    }
                }
                publishIdentity(
                    publication = identityPublicationFor(landing),
                    ports = ports,
                    log = { message, cause -> Log.w("lakko-auth", "$landing: $message", cause) },
                )
            }
        } finally {
            discovery.close()
        }
    }

    public fun confirmFreshPhraseSaved() {
        val parked = pendingFreshPhrase.get()
            ?: throw AuthClientArgError("no fresh identity to confirm")
        if (parked.publishOwed) {
            // The new keys are not published yet; the phrase screen offers
            // "Try again" and does not show the words.
            throw AuthClientArgError(
                "the new keys of the reset are not published yet",
                me.lakko.app.l10n.UiText("recovery_phrase.fresh.publish_owed"),
            )
        }
        // CONSUME the stash so the parked seed cannot be replayed.
        val pending = pendingFreshPhrase.getAndSet(null)
            ?: throw AuthClientArgError("no fresh identity to confirm")
        // The phrase was shown and confirmed on this screen.
        owedStore.clearPhraseOwed(pending.accountIdB64)
        mutablePublishOwedReason.value = null
        // A guest account has no username and so no password to replace; a
        // fresh identity reached through "Forgot password?" keeps the offer
        // (its recovery credential now belongs to the new phrase).
        if (pending.username.isEmpty()) mutableNewPasswordOwed.value = false
        installIdentitySecrets(
            pending.accountIdB64,
            IdentitySecrets(
                accountId = pending.accountIdBytes,
                exportKey = ByteArray(0),
                accountIdentitySeed = pending.seed,
                // The provider may have refreshed the pair since it was parked.
                session = sessionTokenProvider.peek()?.takeIf {
                    accountSegmentOfAccessToken(it.accessToken) == accountSegmentOfAccessToken(pending.session.accessToken)
                } ?: pending.session,
            ),
        )
        sessionStore.save(
            PersistedSession(
                accountIdB64 = pending.accountIdB64,
                username = pending.username,
            ),
        )
        landedState = AuthState.Session(
            account = SessionAccount(
                accountIdB64 = pending.accountIdB64,
                username = pending.username,
            ),
        )
    }

    /**
     * ADR-0036 S6 (G-30 finding 2) — mint an auth-attested genesis
     * attestation for [pubkey] (bearer = [sessionToken]) via
     * `POST /auth/genesis/attest`, additive to the ADR-0019 self-signature.
     *
     * BEST-EFFORT: returns `null` on any failure so a genesis publish is
     * NEVER blocked. During rollout the transparency require-genesis-attest
     * flag defaults OFF — a genesis leaf without an attestation still
     * appends (the self-sig authorises it), and the attestation is attached
     * when the mint succeeds. Once every client mints, the operator can flip
     * the flag on. The bytes ride onto the identity-bundle upload next to the
     * self-sig.
     */
    private suspend fun mintGenesisAttestBestEffort(
        sessionToken: String,
        identity: Identity,
        accountId: ByteArray,
    ): ByteArray? =
        try {
            // ADR-0099 F3: the key being recorded proves itself for this account.
            val pubkey = identity.signaturePublicKey()
            val proof = uniffi.lakko_ffi_uniffi.signIdentityProof(identity, accountId)
            authClientFactory().use { it.genesisAttest(sessionToken, pubkey, proof) }
        } catch (cause: kotlinx.coroutines.CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            Log.w(
                "lakko-auth",
                "ADR-0036: genesis attestation mint failed (" +
                    ((cause as? AuthHttpError)?.code ?: cause.javaClass.simpleName) +
                    "); publishing the genesis bundle WITHOUT it (additive — the " +
                    "transparency require-genesis-attest flag defaults OFF during rollout)",
            )
            null
        }

    /**
     * Shared HARD-BLOCK verification (ADR-0017 + lakko-security
     * finding #1): the supplied AccountIdentity seed MUST reproduce
     * the account's PUBLISHED identity key. 404 (null bundle) or a
     * fetch error refuses ([IdentityVerificationUnavailable]); a
     * mismatch refuses ([PhraseMismatch]). Never trust-on-first-use.
     * Used by [provideRecoveryPhrase], [completeFromPairing] and
     * [completeFromDeviceRestore]; the CALLER owns zeroizing the
     * seed on refusal.
     */
    private suspend fun verifySeedAgainstPublishedIdentity(
        accountIdBytes: ByteArray,
        sessionToken: String?,
        accountIdentitySeed: ByteArray,
    ): uniffi.lakko_ffi_uniffi.FfiOwnLink {
        val derivedPubkey =
            Identity.fromSeed(accountIdentitySeed).use { it.signaturePublicKey() }
        val discovery = discoveryClientFactory()
        try {
            discovery.setSessionToken(sessionToken)
            val bundle = try {
                discovery.identityFetch(accountIdBytes)
            } catch (cause: Throwable) {
                // Could not reach the directory to verify
                // (network/parse). We cannot confirm the seed
                // reproduces the published key, so refuse rather
                // than cache a possibly-wrong identity.
                Log.w(
                    "lakko-auth",
                    "identity-seed verification fetch failed",
                    cause,
                )
                throw IdentityVerificationUnavailable(
                    "Could not reach the directory to verify the " +
                        "restored identity. Check your connection and " +
                        "try again.",
                )
            }
            if (bundle == null) {
                throw IdentityVerificationUnavailable(
                    "No published identity was found to verify against. " +
                        "Try again, or restore with your recovery phrase.",
                    missing = true,
                )
            }
            val published = base64Decode(bundle.signature_pubkey)
            if (!published.contentEquals(derivedPubkey)) {
                throw PhraseMismatch()
            }
            // G-56 (contract section 1.2): the account's own conversation
            // link, read from the same fetch, verified against THIS seed's key.
            return ownLinkOf(bundle.conversation_link, derivedPubkey, { link, current -> uniffi.lakko_ffi_uniffi.ownConversationKey(link, current) })
        } finally {
            discovery.close()
        }
    }

    /**
     * Another device, on a signed-in device: finish the pending
     * [AuthState.NeedsRecoveryPhrase] with the keys received from ANOTHER
     * DEVICE over the end-to-end encrypted pairing channel instead of a
     * typed phrase. Same fail-closed gate as [provideRecoveryPhrase];
     * prefers the freshly REDEEMED session token when the grant redeem
     * succeeded.
     *
     * Recovery payload v2: what arrives is the 16-byte entropy of the
     * recovery phrase. The phrase and the 64-byte seed are rebuilt from it,
     * the seed is checked against the published identity, and only then are
     * the seed AND the phrase stored on this device.
     *
     * CONSUMES [phraseEntropy] (zeroized here; the derived seed is zeroized
     * on every refusal).
     *
     * @throws PhraseMismatch / IdentityVerificationUnavailable — same
     *         semantics as [provideRecoveryPhrase].
     * @throws AuthClientArgError when there is no pending recovery.
     */
    public suspend fun completeFromPairing(
        phraseEntropy: ByteArray,
        /** The pair the grant redeem issued, when it did; else the parked one. */
        session: SessionPair? = null,
        /** The pairing flow's wipe mark, taken when the flow began
         *  ([PairingOrchestrator.JoinRecoveryOutcome.wipes]); its key writes
         *  are refused when the account was wiped after it
         *  ([SignInKeyWrites]). Taken here when the caller has none. */
        flowWipes: me.lakko.app.account.AccountStoreGate.WipeMark? = null,
        /** G-56 (recovery payload v3): the account's own earlier keys the
         *  row carried, oldest first. Consumed (zeroed) here. */
        predecessors: List<me.lakko.app.devices.StateBundle.OwnPredecessorSeed> = emptyList(),
    ) {
        // G-56: one landing at a time for a parked account; a completion
        // that finds the account already landed stands down.
        parkedLanding.runIfParked(::completionStillPending) {
            completeFromPairingLocked(phraseEntropy, session, flowWipes, predecessors)
        } ?: run {
            Log.i("lakko-auth", "G-56: the account landed meanwhile; this pairing stands down")
            phraseEntropy.fill(0)
            predecessors.forEach { it.seed.fill(0) }
        }
    }

    private suspend fun completeFromPairingLocked(
        phraseEntropy: ByteArray,
        session: SessionPair?,
        flowWipes: me.lakko.app.account.AccountStoreGate.WipeMark?,
        predecessors: List<me.lakko.app.devices.StateBundle.OwnPredecessorSeed>,
    ) {
        val wipes = flowWipes ?: me.lakko.app.account.AccountStoreGate.wipeMark()
        val pending = pendingRecovery.get()
        if (pending == null) {
            phraseEntropy.fill(0)
            predecessors.forEach { it.seed.fill(0) }
            throw AuthClientArgError("no pending identity recovery — sign in first")
        }
        // ADR-0074 - the grant redeem named no device (it learned its account
        // from the answer): bind before the pair is used.
        val bound = accountBinding.capture()
        @Suppress("NAME_SHADOWING")
        val session = session?.let { boundSession(pending.accountIdB64, it, wipes) }
        // Nothing is written before the check below.
        val keys = keysFromTransferredEntropy(phraseEntropy)
        val phraseSeed = keys.seed
        var seedHandedOff = false
        try {
            val link = verifySeedAgainstPublishedIdentity(
                accountIdBytes = pending.accountIdBytes,
                sessionToken = session?.accessToken ?: pending.sessionToken,
                accountIdentitySeed = phraseSeed,
            )
            // A sign-out while the check was out wins: nothing of this
            // account is written or landed after it.
            bound.ensureCurrent()
            // A device parked by a route without a password has NO device
            // root key. Bootstrap it from the VERIFIED transferred seed,
            // strictly AFTER the fail-closed verification above — a refusal
            // must leave this device untouched. No-op when a key exists.
            bootstrapDeviceKeyFromSeedBestEffort(
                accountIdB64 = pending.accountIdB64,
                accountIdentitySeed = phraseSeed,
                context = "completeFromPairing",
                wipes = wipes,
            )
            // G-56: the account's earlier keys FIRST, before the seed and
            // the landing (contract section 3.3 step 4).
            storeCarriedPredecessors(pending.accountIdB64, predecessors, wipes)
            try {
                SignInKeyWrites.ifNotWiped(wipes, pending.accountIdB64) {
                    AccountIdentitySeedStore.putAccountIdentitySeed(
                        applicationContext,
                        pending.accountIdB64,
                        phraseSeed,
                    )
                }
            } catch (cause: Throwable) {
                Log.w(
                    "lakko-auth",
                    "account-identity-seed persist (completeFromPairing) failed",
                    cause,
                )
            }
            // This device now holds the phrase like the one that confirmed it.
            DevicePhrase.store(
                applicationContext,
                pending.accountIdB64,
                keys.phrase,
                DevicePhrase.LandingPath.DevicePairing,
                wipes,
            )
            val landing = IdentitySecrets(
                accountId = pending.accountIdBytes,
                exportKey = pending.exportKey.copyOf(),
                accountIdentitySeed = phraseSeed,
                session = session ?: pendingRecovery.get()?.session ?: pending.session,
            )
            // A parked "earlier keys missing" landing of this account ends
            // here: this route lands (or parks again) on its own.
            clearParkedEarlierKeys()
            val account = SessionAccount(accountIdB64 = pending.accountIdB64, username = pending.username)
            if (parkIfEarlierKeysMissing(account, landing, prefetched = link, wipes = wipes)) {
                seedHandedOff = true
                return
            }
            installIdentitySecrets(
                pending.accountIdB64,
                landing,
                wipes = wipes,
            )
            seedHandedOff = true
            pendingRecovery.set(null)
            mutableRestoreNotice.value = null
            landedState = AuthState.Session(
                account = SessionAccount(
                    accountIdB64 = pending.accountIdB64,
                    username = pending.username,
                ),
            )
        } finally {
            predecessors.forEach { it.seed.fill(0) }
            if (!seedHandedOff) {
                phraseSeed.fill(0)
            }
        }
    }

    /** G-56: store the account's own earlier keys a recovery row carried,
     *  before the account seed and the landing. Never throws; a failure
     *  leaves the gate to park the device. */
    private fun storeCarriedPredecessors(
        accountIdB64: String,
        predecessors: List<me.lakko.app.devices.StateBundle.OwnPredecessorSeed>,
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark,
    ) {
        if (predecessors.isEmpty()) return
        if (SignInKeyWrites.isWiped(wipes, accountIdB64)) return
        val receipt = me.lakko.app.devices.StateBundle.storeOwnPredecessorSeeds(applicationContext, accountIdB64, predecessors)
        if (receipt == null) {
            Log.w("lakko-auth", "G-56: the earlier keys the other device sent were not stored")
        } else {
            Log.i("lakko-auth", "G-56: ${predecessors.size} earlier key(s) received, ${receipt.held} held")
        }
    }

    /**
     * ADR-0018 factor (a), path (b) — NO-PASSWORD restore: the fresh
     * device ran the anonymous pairing join and holds the transferred
     * phrase entropy (recovery payload v2; the phrase and the 64-byte seed
     * are rebuilt from it) + the REDEEMED session token (the only ACCESS on
     * this device — there is no password, hence no OPAQUE export key).
     *
     * FAIL CLOSED FIRST — the seed is verified against the published
     * identity BEFORE any persistence; a mismatched / unverifiable
     * seed leaves this device untouched.
     *
     * The device root key (the rehydration existence-gate) is derived
     * from the identity seed via [deriveDeviceRootKeyFromIdentitySeed]
     * — distinct HKDF domain from the exportKey-derived variant.
     * Unlike web, nothing is wrapped under the Android device key
     * (stores ride the Keystore master key), so a later password
     * login overwriting it with the exportKey-derived value is
     * harmless.
     *
     * `IdentitySecrets.exportKey` is set EMPTY on this path — no
     * consumer outside this repository reads it (grep-verified; the
     * canonical identity + backup signing are phrase-seeded per
     * ADR-0017), and a later password login replaces it.
     *
     * ADR-0056 security pass — after the seed verification and before ANY
     * persistence, the typed [username] must resolve at discovery (the
     * ordinary token-spending lookup, the token drawn with the redeemed
     * session) to [accountIdBytes]: a squatted auth login handle can route
     * the pairing request to another account, and discovery is a registry
     * auth does not control. A mismatch or an unknown name refuses with
     * [TypedNameOtherAccount], a lookup that could not run with
     * [TypedNameCheckUnavailable]; nothing is written and the session is
     * never installed. [persistJoin] is the pairing's held writes (device
     * seed, DeviceGroup snapshot, history, state bundle); it runs only once
     * both checks passed, before the session lands. The gates are
     * [runCheckedDeviceRestore].
     *
     * CONSUMES [phraseEntropy] (zeroized here; the derived seed is zeroized
     * on every refusal). [forgotPassword]: the restore was reached through
     * the recovery list, so the new-password step is offered once the
     * session lands.
     */
    public suspend fun completeFromDeviceRestore(
        accountIdBytes: ByteArray,
        accountIdB64: String,
        username: String,
        phraseEntropy: ByteArray,
        session: SessionPair,
        persistJoin: suspend () -> Unit = {},
        forgotPassword: Boolean = false,
        /** The restore flow's wipe mark, taken when the flow began, before
         *  the pairing round trips ([PairingOrchestrator.JoinRecoveryOutcome.wipes]);
         *  taken here when the caller has none. The route's key writes are
         *  refused when the account was wiped after it ([SignInKeyWrites]). */
        flowWipes: me.lakko.app.account.AccountStoreGate.WipeMark? = null,
        /** G-56 (recovery payload v3): the account's own earlier keys the
         *  row carried, oldest first. Consumed (zeroed) here. */
        predecessors: List<me.lakko.app.devices.StateBundle.OwnPredecessorSeed> = emptyList(),
    ) {
        try {
            // G-56: one landing at a time for a parked account.
            parkedLanding.runIfParked({ !landedAs(accountIdB64) }) {
                completeFromDeviceRestoreWith(
                    accountIdBytes, accountIdB64, username, phraseEntropy, session, persistJoin, forgotPassword,
                    flowWipes, predecessors,
                )
            } ?: run {
                Log.i("lakko-auth", "G-56: the account landed meanwhile; this restore stands down")
                phraseEntropy.fill(0)
            }
        } finally {
            predecessors.forEach { it.seed.fill(0) }
        }
    }

    private suspend fun completeFromDeviceRestoreWith(
        accountIdBytes: ByteArray,
        accountIdB64: String,
        username: String,
        phraseEntropy: ByteArray,
        session: SessionPair,
        persistJoin: suspend () -> Unit,
        forgotPassword: Boolean,
        flowWipes: me.lakko.app.account.AccountStoreGate.WipeMark?,
        predecessors: List<me.lakko.app.devices.StateBundle.OwnPredecessorSeed>,
    ) {
        val wipes = flowWipes ?: me.lakko.app.account.AccountStoreGate.wipeMark()
        val start = signInStart()
        // ADR-0074 - the grant redeem named no device: bind before use.
        @Suppress("NAME_SHADOWING")
        val session = boundSession(accountIdB64, session, wipes)
        // Its join state is written before the landing.
        openStoresFor(accountIdB64)
        // Nothing is written before the gates of [runCheckedDeviceRestore].
        val keys = keysFromTransferredEntropy(phraseEntropy)
        val phraseSeed = keys.seed
        var seedHandedOff = false
        // G-56: the link answer read with the seed check (contract 1.2).
        var link: uniffi.lakko_ffi_uniffi.FfiOwnLink? = null
        try {
            runCheckedDeviceRestore(
                username = username,
                accountIdBytes = accountIdBytes,
                phraseSeed = phraseSeed,
                verifySeed = {
                    link = verifySeedAgainstPublishedIdentity(
                        accountIdBytes = accountIdBytes,
                        sessionToken = session.accessToken,
                        accountIdentitySeed = phraseSeed,
                    )
                },
                lookup = { name -> lookupWithSession(name, accountIdBytes, session.accessToken) },
                // G-56: the account's earlier keys FIRST, before the join
                // state, the seed and the landing (contract 3.3 step 4).
                persistJoin = predecessorsFirst(
                    storePredecessors = { storeCarriedPredecessors(accountIdB64, predecessors, wipes) },
                    persistJoin = persistJoin,
                ),
                land = {
                    // The binding this restore started under is gone (a
                    // sign-out, another landing): do not sign this one in.
                    start.standDownIfOvertaken()
                    if (forgotPassword) mutableNewPasswordOwed.value = true
                    landDeviceRestore(
                        accountIdBytes = accountIdBytes,
                        accountIdB64 = accountIdB64,
                        username = username,
                        phraseSeed = phraseSeed,
                        phrase = keys.phrase,
                        session = session,
                        wipes = wipes,
                        link = link,
                    )
                    seedHandedOff = true
                },
            )
        } finally {
            if (!seedHandedOff) {
                phraseSeed.fill(0)
            }
        }
    }

    /**
     * The ordinary username lookup with a session that has not landed yet
     * (ADR-0056 security pass): the `discovery-lookup` token is drawn with
     * [sessionToken] explicitly and never pooled, and the lookup itself goes
     * out on the anonymous client (invariant #5).
     */
    private suspend fun lookupWithSession(
        username: String,
        accountIdBytes: ByteArray,
        sessionToken: String,
    ): ByteArray? = discoveryClientFactory().use { client ->
        client.useTokenSession(
            me.lakko.app.anon.AnonSession(
                accountKey = base64Encode(accountIdBytes),
                bearer = sessionToken,
            ),
        )
        client.lookup(username).account
    }

    /** The writes and the session of a device restore that passed every
     *  gate of [completeFromDeviceRestore]. */
    private suspend fun landDeviceRestore(
        accountIdBytes: ByteArray,
        accountIdB64: String,
        username: String,
        phraseSeed: ByteArray,
        phrase: String,
        session: SessionPair,
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark,
        link: uniffi.lakko_ffi_uniffi.FfiOwnLink?,
    ) {
        // Every key write below is refused when the account was wiped after
        // the route began ([SignInKeyWrites]); the session record is the one
        // the route does not go on without.
        val deviceRootKey =
            deriveDeviceRootKeyFromIdentitySeed(phraseSeed, accountIdB64)
        try {
            SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                deviceKeyStore.putDeviceKey(
                    context = applicationContext,
                    accountIdB64 = accountIdB64,
                    rootKey = deviceRootKey,
                )
            }
        } catch (cause: Throwable) {
            Log.w(
                "lakko-auth",
                "device-key persist (completeFromDeviceRestore) failed",
                cause,
            )
        } finally {
            deviceRootKey.fill(0)
        }
        try {
            SignInKeyWrites.ifNotWiped(wipes, accountIdB64) {
                AccountIdentitySeedStore.putAccountIdentitySeed(
                    applicationContext,
                    accountIdB64,
                    phraseSeed,
                )
            }
        } catch (cause: Throwable) {
            Log.w(
                "lakko-auth",
                "account-identity-seed persist (completeFromDeviceRestore) failed",
                cause,
            )
        }
        // This device now holds the phrase like the one that confirmed it.
        DevicePhrase.store(applicationContext, accountIdB64, phrase, DevicePhrase.LandingPath.DeviceRestore, wipes)
        SignInKeyWrites.required(wipes, accountIdB64) {
            sessionStore.save(
                PersistedSession(
                    accountIdB64 = accountIdB64,
                    username = username,
                ),
            )
        }
        val landing = IdentitySecrets(
            accountId = accountIdBytes.copyOf(),
            exportKey = ByteArray(0),
            accountIdentitySeed = phraseSeed,
            session = session,
        )
        markSignedInNow(accountIdB64)
        val account = SessionAccount(accountIdB64 = accountIdB64, username = username)
        clearParkedEarlierKeys()
        // G-56: park instead of landing while the earlier keys are missing.
        if (parkIfEarlierKeysMissing(account, landing, prefetched = link, wipes = wipes)) return
        installIdentitySecrets(
            accountIdB64,
            landing,
            wipes = wipes,
        )
        pendingRecovery.set(null)
        mutableRestoreNotice.value = null
        landedState = AuthState.Session(account = account)
    }

    // -----------------------------------------------------------------
    // Passkey: sign-in, and the keys a passkey can carry
    // -----------------------------------------------------------------

    /**
     * Passkey sign-in. The ceremony is discoverable: it needs no account
     * cached on this device and no typed name. On a device that holds the
     * account's keys it lands signed in. On a device without them it
     * restores the keys when this passkey carries them (its PRF output opens
     * the blob stored for it and the phrase inside matches the account's
     * published identity, fail-closed), and otherwise parks in
     * [AuthState.NeedsRecoveryPhrase] with [restoreNotice] saying why.
     *
     * [usernameHint] names the account on a device that has none cached; it
     * is kept only when discovery resolves it to the signed-in account.
     * [forgotPassword] marks the sign-in as a forgot-password route, so the
     * new-password step is offered once the device holds the keys.
     * [activityContext] hosts the Credential Manager sheet.
     *
     * @throws PasskeyCancelled when the person dismissed the sheet (not an
     *   error: the form returns to idle).
     * @throws AuthClientArgError with the screen's sentence on any other
     *   failure of the ceremony.
     */
    public suspend fun loginWithPasskey(
        activityContext: Context = applicationContext,
        usernameHint: String? = null,
        forgotPassword: Boolean = false,
    ): Unit = landingOrSuspended(usernameHint) { loginWithPasskeyLanding(activityContext, usernameHint, forgotPassword) }

    private suspend fun loginWithPasskeyLanding(
        activityContext: Context = applicationContext,
        usernameHint: String? = null,
        forgotPassword: Boolean = false,
    ) {
        val start = signInStart()
        val assertion = runPasskeyCeremony(activityContext, accountIdB64Url = null, wipes = start.wipes)
        val accountIdBytes = accountIdOfAssertion(assertion)
        val accountIdB64 = base64Encode(accountIdBytes)
        // The ceremony and its round trips took as long as the person did
        // (see [standDownIfOvertaken]). Asked here, after everything that
        // can still refuse the passkey and before the first write.
        try {
            start.standDownIfOvertaken()
        } catch (stale: kotlinx.coroutines.CancellationException) {
            assertion.prfOutput?.fill(0)
            throw stale
        }
        // UX section 17 - a passkey sign-in is a fresh-auth proof.
        freshAuth.put(
            accountIdB64,
            assertion.freshGrant,
            assertion.freshGrantExpiresAtMs,
            System.currentTimeMillis(),
            byPassword = false,
        )
        sessionLandingKind = SessionLanding.Passkey
        mutableRestoreNotice.value = null
        val cached = sessionStore.load()
        val username = if (cached != null && cached.accountIdB64 == accountIdB64) {
            cached.username
        } else {
            usernameNamingAccount(usernameHint, accountIdBytes, assertion.sessionToken)
        }
        if (forgotPassword) mutableNewPasswordOwed.value = true
        try {
            landAfterAccessRecovery(
                username = username,
                accountIdBytes = accountIdBytes,
                accountIdB64 = accountIdB64,
                session = assertion.session,
                pushContext = "passkey-login",
                wipes = start.wipes,
                restoreKeys = {
                    try {
                        val outcome = keysFromPasskeyAssertion(assertion, start.wipes)
                        if (outcome != PasskeyKeysOutcome.Restored) {
                            mutableRestoreNotice.value = restoreNoticeOf(outcome)
                        }
                        outcome == PasskeyKeysOutcome.Restored
                    } catch (cause: Throwable) {
                        // The vault or the directory could not be reached.
                        // The person is signed in; the restore prompt's
                        // passkey row retries.
                        Log.w("lakko-auth", "asking the passkey for the keys failed: ${cause.javaClass.simpleName}")
                        false
                    }
                },
            )
        } finally {
            assertion.prfOutput?.fill(0)
        }
    }

    /**
     * The restore prompt's passkey row: only valid in
     * [AuthState.NeedsRecoveryPhrase]. Runs the passkey ceremony for the
     * signed-in account and asks the passkey for the keys.
     * [PasskeyKeysOutcome.Restored] lands the session; the other outcomes
     * leave the prompt up and set [restoreNotice].
     */
    public suspend fun restoreKeysWithPasskey(activityContext: Context): PasskeyKeysOutcome {
        // The route's key writes are refused when the account is wiped after
        // this point ([SignInKeyWrites]).
        val wipes = me.lakko.app.account.AccountStoreGate.wipeMark()
        val pending = pendingRecovery.get() ?: throw AuthClientArgError(
            "no pending identity recovery",
            me.lakko.app.l10n.UiText("restore_identity.error.nothing"),
        )
        val assertion = try {
            runPasskeyCeremony(
                activityContext,
                accountIdB64Url = me.lakko.app.webauthn.passkeyStartAccountId(pending.accountIdBytes),
                wipes = wipes,
            )
        } catch (err: me.lakko.app.webauthn.WebauthnHttpError) {
            // ADR-0099 section 4 - suspended since the sign-in: the
            // suspended screen takes over.
            landSuspended(err.suspended ?: throw err, pending.username)
            return PasskeyKeysOutcome.NoKeys
        }
        try {
            if (!accountIdOfAssertion(assertion).contentEquals(pending.accountIdBytes)) {
                throw AuthClientArgError(
                    "the passkey belongs to another account",
                    me.lakko.app.l10n.UiText("auth.passkey.error.wrong_account"),
                )
            }
            val outcome = keysFromPasskeyAssertion(assertion, wipes)
            if (outcome != PasskeyKeysOutcome.Restored) {
                mutableRestoreNotice.value = restoreNoticeOf(outcome)
            }
            return outcome
        } finally {
            assertion.prfOutput?.fill(0)
        }
    }

    /** The session token of the sign-in parked in
     *  [AuthState.NeedsRecoveryPhrase] (signed in, keys not here yet), else
     *  `null`. The restore prompt uses it to ask which passkeys carry keys. */
    public fun pendingSessionToken(): String? = pendingRecovery.get()?.sessionToken

    /**
     * The credential ids (base64url, no padding) of the account's passkeys
     * that restore keys, asked with [sessionToken]; `null` when the server
     * cannot say (it keeps no such keys, or the request failed): every
     * passkey then reads "Signs in only", which is what it can do.
     */
    public suspend fun passkeysWithKeys(sessionToken: String): List<String>? = try {
        authClientFactory().use { it.passkeyVaultList(sessionToken) }
    } catch (cause: Throwable) {
        if ((cause as? AuthHttpError)?.status != HTTP_SERVICE_UNAVAILABLE) {
            Log.w("lakko-auth", "could not list the passkeys that restore keys: ${cause.javaClass.simpleName}")
        }
        null
    }

    /**
     * Store the account's keys for one passkey, sealed under the passkey's
     * own secret (UX 10.2): right after the passkey is created, and from its
     * row's "Restore keys with this passkey". There is no choice. The rule is
     * [me.lakko.app.webauthn.turnOnPasskeyKeys]; this supplies the device's
     * phrase and seed, the limited ceremony, and the seal + upload. The
     * passkey's secret never leaves this device.
     *
     * @throws WebauthnUserCancelledError when the sheet was dismissed.
     */
    public suspend fun turnOnPasskeyKeys(
        activityContext: Context,
        credentialIdB64: String,
        registrationPrfOutput: ByteArray?,
        typedPhrase: String?,
    ): PasskeyKeysChoiceResult {
        val session = mutableState.value as? AuthState.Session
        val secrets = mutableIdentitySecrets.value
        if (session == null || secrets == null) {
            throw AuthClientArgError(
                "no session",
                me.lakko.app.l10n.UiText("common.error.session_not_ready"),
            )
        }
        return me.lakko.app.webauthn.turnOnPasskeyKeys(
            credentialIdB64 = credentialIdB64,
            storedPhrase = DevicePhrase.read(applicationContext, session.account.accountIdB64),
            typedPhrase = typedPhrase,
            identitySeed = secrets.accountIdentitySeed,
            registrationPrfOutput = registrationPrfOutput,
            seedOf = { phrase -> RecoveryMnemonic.fromPhrase(phrase).use { it.toSeed() } },
            evaluatePrf = {
                WebauthnClient().use { client ->
                    client.setSessionToken(secrets.sessionToken)
                    client.evaluatePrfFor(activityContext, credentialIdB64)
                }.also { extras ->
                    // ADR-0101 section 10: the same sheet gave the passkey's
                    // seal secret, so the passkey keeps the chats from now on.
                    try {
                        adoptPasskeySeal(extras.credentialIdB64, extras.sealPrfOutput)
                    } finally {
                        extras.sealPrfOutput?.fill(0)
                    }
                }
            },
            sealAndStore = { phrase, prfOutput ->
                val sealed = RecoveryMnemonic.fromPhrase(phrase).use { passkeyVaultSeal(it, prfOutput) }
                try {
                    authClientFactory().use {
                        it.passkeyVaultPut(secrets.sessionToken, base64UrlDecodeNoPad(credentialIdB64), sealed)
                    }
                    true
                } catch (err: AuthHttpError) {
                    if (err.status == HTTP_SERVICE_UNAVAILABLE) false else throw err
                }
            },
        )
    }

    /** Run the passkey ceremony (discoverable when [accountIdB64Url] is
     *  `null`, else limited to that account's passkeys), asking for the PRF
     *  evaluation that protects the keys. Failures are rethrown with the
     *  screen's sentence. */
    private suspend fun runPasskeyCeremony(
        activityContext: Context,
        accountIdB64Url: String?,
        /** The calling route's wipe mark ([landingDeviceId]). */
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark,
    ): PasskeyLoginResult {
        val assertion = try {
            WebauthnClient().use {
                it.loginWithPasskey(
                    activityContext,
                    accountIdB64 = accountIdB64Url,
                    // ADR-0074 - the account is known only when the ceremony
                    // was limited to it; a discoverable sign-in binds after.
                    deviceIdB64Url = accountIdB64Url
                        ?.let { url -> landingDeviceId(base64Encode(base64UrlDecodeNoPad(url)), wipes) }
                        ?.let(::base64UrlEncodeNoPad),
                )
            }
        } catch (cause: kotlinx.coroutines.CancellationException) {
            throw cause
        } catch (_: WebauthnUserCancelledError) {
            throw PasskeyCancelled()
        } catch (cause: me.lakko.app.webauthn.WebauthnHttpError) {
            // ADR-0099 section 4 - a suspended account: the caller lands it
            // in suspended mode ([landingOrSuspended], the proofs).
            if (cause.suspended != null) throw cause
            throw AuthClientArgError("passkey sign-in failed: ${cause.javaClass.simpleName}", passkeyFailureText(cause))
        } catch (cause: Throwable) {
            throw AuthClientArgError("passkey sign-in failed: ${cause.javaClass.simpleName}", passkeyFailureText(cause))
        }
        val landed = assertion ?: throw PasskeyCancelled()
        // ADR-0074 - a discoverable sign-in learns its account here: bind
        // the session to this device before anything uses it.
        val accountIdB64 = try {
            base64Encode(accountIdOfAssertion(landed))
        } catch (_: Throwable) {
            // The callers refuse a malformed account id themselves.
            return landed
        }
        return landed.withSession(boundSession(accountIdB64, landed.session, wipes))
    }

    private fun accountIdOfAssertion(assertion: PasskeyLoginResult): ByteArray {
        val bytes = me.lakko.app.webauthn.passkeyFinishAccountId(assertion.accountIdB64)
        if (bytes == null || bytes.size != ACCOUNT_ID_LENGTH) {
            throw AuthClientArgError(
                "malformed account id in the passkey sign-in",
                me.lakko.app.l10n.UiText("auth.passkey.error.generic"),
            )
        }
        return bytes
    }

    /** Ask the passkey that just signed in for the account's keys, while a
     *  recovery context is parked ([me.lakko.app.webauthn.keysFromPasskey]). */
    private suspend fun keysFromPasskeyAssertion(
        assertion: PasskeyLoginResult,
        /** The calling route's wipe mark ([SignInKeyWrites]). */
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark,
    ): PasskeyKeysOutcome {
        val credentialId = assertion.credentialId
        return me.lakko.app.webauthn.keysFromPasskey(
            prfOutput = assertion.prfOutput.takeIf { credentialId != null },
            fetchBlob = {
                try {
                    authClientFactory().use { it.passkeyVaultGet(assertion.sessionToken, credentialId!!) }
                } catch (err: AuthHttpError) {
                    if (err.status == HTTP_SERVICE_UNAVAILABLE) null else throw err
                }
            },
            open = { prfOutput, sealed ->
                try {
                    passkeyVaultOpen(prfOutput, sealed).use { it.phrase() }
                } catch (cause: FfiException) {
                    Log.w("lakko-auth", "the keys stored for this passkey did not open")
                    throw PasskeyVaultUnusable(cause)
                }
            },
            providePhrase = { phrase ->
                try {
                    // Opened from the passkey's vault: never typed.
                    restoreFromPhrase(phrase, phraseHeldByPerson = false, wipes = wipes)
                } catch (_: PhraseMismatch) {
                    Log.w("lakko-auth", "the keys stored for this passkey are not this account's")
                    throw PasskeyPhraseNotThisAccount()
                }
            },
        )
    }

    /** [hint] when discovery resolves it to [accountIdBytes], else the empty
     *  name. A passkey assertion carries only the account id, and a typed
     *  name must not be saved for an account it does not name. */
    private suspend fun usernameNamingAccount(
        hint: String?,
        accountIdBytes: ByteArray,
        sessionToken: String,
    ): String {
        val typed = hint?.trim()?.lowercase().orEmpty()
        if (typed.isEmpty()) return ""
        return try {
            val found = lookupWithSession(typed, accountIdBytes, sessionToken)
            if (found != null && found.contentEquals(accountIdBytes)) typed else ""
        } catch (cause: kotlinx.coroutines.CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            Log.w(
                "lakko-auth",
                "could not check the typed name against the passkey's account: ${cause.javaClass.simpleName}",
            )
            ""
        }
    }

    /**
     * Drop the in-memory session. Keeps [SessionStore] and the
     * Keystore-wrapped device key intact — re-login on the same
     * device stays cheap.
     *
     * Mirror of the web's `logout()`. The cached username is
     * surfaced in [AuthState.Anon.cachedUsername] so the next
     * Login form pre-fills it.
     */
    public fun logout() {
        // ADR-0042, amended 2026-09-30 — before anything else: drop the push
        // wake binding (a wake that lands from here on is refused) and this
        // app's delivered notifications.
        me.lakko.app.push.PushSignOut.clearFirst(applicationContext)
        // ADR-0099 - a sign-out ends suspended mode on this device.
        suspensionController.clear()
        SuspensionGate.set(false)
        val cached = sessionStore.load()
        // No write of the session that is ending starts from here on, and
        // one in flight on another thread has finished. Nothing is deleted:
        // the account's stores stay for its next sign-in, which opens them.
        (signedInAccountIdB64() ?: cached?.accountIdB64)?.let(me.lakko.app.account.AccountStoreGate::seal)
        // Drop the persisted bearer token FIRST and synchronously. A relaunch
        // silently restores any session whose token is still on disk
        // (decideSessionRestore), so a logout that left it behind would be
        // undone by the next cold start. The device key + identity seed stay,
        // so re-login on this device stays cheap.
        if (cached != null) {
            deletePersistedSessionTokenBestEffort(cached.accountIdB64, "logout")
        }
        // Wipe the in-memory identity secrets — the user just
        // signed out of this session. The on-disk Keystore
        // envelope (device root key) survives; re-login on the
        // same device repopulates `identitySecrets` cheaply.
        // ADR-0054 - the push unregister below spends one push-register
        // token, drawn with THIS session after the live one is gone.
        val departingSession = currentAnonSession()
        // ADR-0074 section 2 - the session is ended at the server too, so a
        // copy of what this device held cannot keep using the account. Best
        // effort; offline, the server is told at the next launch.
        val departingPair = sessionTokenProvider.peek()
        val departingAccount = signedInAccountIdB64() ?: pendingRecovery.get()?.accountIdB64
        clearIdentitySecrets()
        sessionTokenProvider.clear()
        if (departingPair != null && departingAccount != null) {
            tellServerLoggedOut(departingAccount, departingPair, keepForRetry = true)
        }
        // The account's tokens stay on disk for its next sign-in; only the
        // memory goes (the unregister draws its token from disk).
        me.lakko.app.anon.AnonTokens.releaseSession()
        // media-messages section 11 — no tray outlives its session.
        me.lakko.app.ui.chat.ComposerTrays.clearAll()
        me.lakko.app.storage.BlobAccess.clear()
        // ADR-0017: drop any parked fresh-device fail-safe context
        // (a NeedsRecoveryPhrase user who backed out via Sign out).
        clearPendingRecovery()
        landedState = AuthState.Anon(cachedUsername = cached?.username)
        // After the state: the guest flag must not drop while a session is
        // still observed (the app shell would be drawn for a guest).
        mutableGuest.value = null
        // 1.20d — fire-and-forget push unsubscribe. ADR-0078: the account's
        // push-gw rows are named by the subscription ids in its route rows,
        // which a logout keeps, so they are read inside; the stored token
        // goes.
        unsubscribePushBestEffort("logout", departingSession, departingAccount ?: cached?.accountIdB64)
    }

    /**
     * Drop the in-memory session **and** every piece of the account's local
     * data on this device.
     *
     * Forget device and Delete account both end here (through the one
     * orchestration in `MainActivity`, which stops the chat, contacts,
     * channels and device-sync runtimes first so nothing writes a store back).
     * The on-device wipe itself is [me.lakko.app.account.AccountLocalWipe]:
     * the one list of per-account stores, push binding and notifications
     * first. Distinct from [logout], which keeps all of it for the account's
     * next sign-in. After this the keys come back only from another device,
     * a passkey that restores keys, or the recovery phrase.
     */
    public fun forgetDevice() {
        // ADR-0042, amended 2026-09-30 — first, as in [logout] (the wipe
        // repeats it as its first step; idempotent).
        me.lakko.app.push.PushSignOut.clearFirst(applicationContext)
        suspensionController.clear()
        SuspensionGate.set(false)
        val accountIdB64 = identitySecrets.value?.let { base64Encode(it.accountId) }
            ?: sessionStore.load()?.accountIdB64
        // ADR-0074 - read before the wipe: the session is ended at the
        // server as well (one attempt; nothing of it is kept on a device
        // that is forgetting the account).
        val departingPair = sessionTokenProvider.peek()
        if (accountIdB64 != null) {
            // Inside the store gate: the wipe waits for a write of this
            // account still in flight on another thread, and none can start
            // while it deletes or after it, so nothing of a forgotten account
            // is written back.
            me.lakko.app.account.AccountStoreGate.seal(accountIdB64) {
                // The stores that file under "the bound account" (peer
                // profiles, played-media marks, the folder tab) read it at
                // write time: unbound BEFORE the wipe, so none of them writes
                // the forgotten account's rows back after it.
                me.lakko.app.contacts.AcceptedContactsStore.unbind()
                me.lakko.app.account.AccountLocalWipe.wipeAccountLocalData(applicationContext, accountIdB64)
            }
        }
        // The signed-in pointer goes whatever account it names: this device is
        // no longer signed in to anything.
        sessionStore.clear()
        // ADR-0054 - the push unregister below spends one push-register
        // token, drawn with THIS session after the live one is gone.
        val departingSession = currentAnonSession()
        clearIdentitySecrets()
        sessionTokenProvider.clear()
        if (departingPair != null && accountIdB64 != null) {
            tellServerLoggedOut(accountIdB64, departingPair, keepForRetry = false)
        }
        // The wipe above removed this account's tokens; this drops only what
        // memory still holds (nothing on disk, no other account's tokens).
        me.lakko.app.anon.AnonTokens.releaseSession()
        // media-messages section 11 — no tray outlives its session.
        me.lakko.app.ui.chat.ComposerTrays.clearAll()
        me.lakko.app.storage.BlobAccess.clear()
        // ADR-0017: drop any parked fresh-device fail-safe context.
        clearPendingRecovery()
        mutableProtectStepOwed.value = false
        mutableRecoveryEmail.value = null
        mutableAccountNotices.value = emptyList()
        landedState = AuthState.Anon()
        // After the state, as in [logout]. The wipe above removed the guest
        // marker and the guest phrase row.
        mutableGuest.value = null
        // 1.20d — full push wipe. Fire-and-forget — the account's push-gw
        // rows go by the subscription ids the wipe handed over (ADR-0078),
        // and the stored token is cleared regardless of the server leg,
        // honouring forgetDevice's "leave NOTHING per-account behind"
        // contract.
        unsubscribePushBestEffort("forgetDevice", departingSession, null)
    }

    // -----------------------------------------------------------------
    // ADR-0073 section 3.5 / 4.2: this device's keys are not the account's
    // keys any more
    // -----------------------------------------------------------------

    /**
     * A `401 key-generation-superseded` (from the refresh route, a bearer
     * route of auth or discovery) or a landing that found the directory
     * serving other keys at a higher generation: the account's keys were
     * reset on another device. Show the signed-out screen (the app root
     * replaces the app with it the moment [keyResetSignOut] is non-null) and
     * let the root run the full wipe ([wipeAfterKeyReset]) once every
     * runtime is stopped. Idempotent; a no-op for an account that is not
     * this device's.
     */
    public fun onKeysSuperseded(accountIdB64: String) {
        // ADR-0074 section 3.3 - a device that holds the account's keys does
        // not yet know whether this is a reset or a rotation that kept it:
        // the server does not say. It looks for the rotation first.
        if (ownRotationInFlight(accountIdB64)) {
            // This device's own rotation superseded its old pair; the
            // rotation's run installs the new one.
            Log.i("lakko-auth", "superseded by this device's own key rotation; nothing to do")
            return
        }
        val holdsKeys = mutableIdentitySecrets.value?.let { base64Encode(it.accountId) == accountIdB64 } == true
        if (!holdsKeys || mutableKeyResetSignOut.value != null) {
            signOutForKeyReset(accountIdB64, KeyResetSignOut.Kind.Reset)
            return
        }
        pushScope.launchBound(accountBinding) {
            try {
                resolveSupersession(accountIdB64)
            } catch (cause: Throwable) {
                if (cause is kotlinx.coroutines.CancellationException) throw cause
                // Never a wipe on a failure of the looking itself.
                Log.w("lakko-auth", "superseded session not resolved: ${cause.javaClass.simpleName}")
            }
        }
    }

    /**
     * ADR-0073 section 4.2 rule 4 — the directory serves other keys at the
     * SAME generation: an anomaly, not a known reset. The same screen with
     * the mismatch line and the **Sign out** button; the wipe runs on the
     * tap ([wipeAfterKeyReset]), not by itself. Never an upload.
     */
    public fun onPublishedKeyMismatch(accountIdB64: String) {
        signOutForKeyReset(accountIdB64, KeyResetSignOut.Kind.Mismatch)
    }

    /**
     * ADR-0074 section 2.3 — another device of the account removed this
     * one: auth answered `401 device-revoked` (to the refresh, a bearer
     * route or the bind), or this device applied its own removal from the
     * account's DeviceGroup ([onRemovedFromDeviceGroup]). The removed screen
     * replaces the app and the full wipe runs BY ITSELF; no recall record
     * is kept (a removal changes no keys). Never called on a failed request
     * alone, and never on discovery's `403 device-revoked`.
     */
    public fun onDeviceRevoked(accountIdB64: String) {
        signOutForKeyReset(accountIdB64, KeyResetSignOut.Kind.Removed)
    }

    /** This device's own DeviceGroup turned inactive: proof of removal by a
     *  device of the account. Same consequence as [onDeviceRevoked]. */
    public fun onRemovedFromDeviceGroup() {
        val accountIdB64 = signedInAccountIdB64() ?: return
        signOutForKeyReset(accountIdB64, KeyResetSignOut.Kind.Removed)
    }

    /**
     * ADR-0101 section 10 "The account's own devices": whether the reset
     * this device just learned of is SEALED (signed by a seal key the account
     * announced before it), which makes it the owner's: no "Was it you?",
     * the wipe as for a reset made here. Anything that cannot be decided
     * (unwired, offline, no verdict) is `false`: the recall is kept.
     */
    private suspend fun ownResetSealed(secrets: IdentitySecrets): Boolean {
        val check = ownResetVerdict ?: return false
        val accountIdB64 = base64Encode(secrets.accountId)
        val seed = secrets.accountIdentitySeed.copyOf()
        return try {
            val heldKeyB64 = Identity.fromSeed(seed).use { base64Encode(it.signaturePublicKey()) }
            val generation = (sessionTokenProvider.peek() ?: secrets.session).keyGeneration
            ownResetIsSealed(check(secrets.accountId, heldKeyB64, generation, sealStateStore.seqFloor(accountIdB64)))
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "own reset verdict not read: ${cause.javaClass.simpleName}")
            false
        } finally {
            seed.fill(0)
        }
    }

    private fun signOutForKeyReset(accountIdB64: String, kind: KeyResetSignOut.Kind, sealed: Boolean = false) {
        // A key reset spends every fresh-auth proof of the old generation.
        if (freshAuth.hasLive(accountIdB64, System.currentTimeMillis())) freshAuth.clear()
        val ownAccount = signedInAccountIdB64()
            ?: pendingRecovery.get()?.accountIdB64
            ?: pendingFreshPhrase.get()?.accountIdB64
        if (ownAccount != accountIdB64) {
            // Signed out already, or another account: nothing of the named
            // account is live on this device, so there is nothing to wipe.
            Log.w("lakko-auth", "key-reset sign-out for an account that is not this device's live one; ignored")
            return
        }
        if (mutableKeyResetSignOut.value != null) return
        val username = sessionStore.load()?.takeIf { it.accountIdB64 == accountIdB64 }?.username
            ?: (mutableState.value as? AuthState.Session)?.account?.username
            ?: ""
        // ADR-0074 section 1.1 - a device that holds the account's keys
        // keeps a recall record through the wipe; one that never held them,
        // and a REMOVED device, keep nothing.
        val holdsKeys = mutableIdentitySecrets.value?.let { base64Encode(it.accountId) == accountIdB64 } == true ||
            pendingFreshPhrase.get()?.accountIdB64 == accountIdB64
        val wipe = supersededWipeFor(kind, holdsKeys, sealed)
        Log.w("lakko-auth", "this device's keys are no longer the account's ($kind, $wipe): signing out and wiping")
        mutableKeyResetSignOut.value = KeyResetSignOut(
            accountIdB64 = accountIdB64,
            username = username,
            kind = kind,
            phase = signOutPhaseFor(kind),
            keepsRecall = wipe == SupersededWipe.StagedKeepingRecall,
        )
    }

    // -----------------------------------------------------------------
    // ADR-0074 part 3 (Stage A): changing the account keys, devices kept
    // -----------------------------------------------------------------

    private val pendingRotationStore: PendingRotationStore by lazy { PendingRotationStore.onDevice(applicationContext) }
    private val ownPredecessorStore: OwnPredecessorStore by lazy { OwnPredecessorStore.onDevice(applicationContext) }
    private val preparedRotationStore: PreparedRotationStore by lazy {
        PreparedRotationStore.onDevice(applicationContext)
    }
    private val rotationOwedStore: me.lakko.app.devices.KeyRotationOwedStore by lazy {
        me.lakko.app.devices.KeyRotationOwedStore.onDevice(applicationContext)
    }
    private val rotationNoticeStorage: MarkerStorage by lazy {
        SharedPrefsMarkerStorage(applicationContext, ROTATION_NOTICE_PREFS)
    }

    /** UX 18.3 - this device was told its session is out of date and has
     *  not yet read (or been granted) the new keys: `Updating keys...` where
     *  "Synchronizing..." would be; sends wait. Never a full-screen state. */
    private val mutableKeysUpdating: MutableStateFlow<Boolean> = MutableStateFlow(false)
    public val keysUpdating: StateFlow<Boolean> = mutableKeysUpdating.asStateFlow()

    /** UX 18.3 - "Your account keys were changed on another device. This
     *  device has the new ones." until dismissed (kept across restarts). */
    private val mutableKeysRotatedNotice: MutableStateFlow<Boolean> = MutableStateFlow(false)
    public val keysRotatedNotice: StateFlow<Boolean> = mutableKeysRotatedNotice.asStateFlow()

    /** Bumped each time this device adopted rotated account keys: the app
     *  root re-publishes this device's KeyPackage (every directory row of
     *  the account was deleted by the rotation; the device id stays). */
    private val mutableKeysAdoptedRevision: MutableStateFlow<Long> = MutableStateFlow(0L)
    public val keysAdoptedRevision: StateFlow<Long> = mutableKeysAdoptedRevision.asStateFlow()

    private val supersessionInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Read the kept-device notice for the signed-in account (at landing). */
    private fun restoreKeysRotatedNotice(accountIdB64: String) {
        mutableKeysRotatedNotice.value = try {
            rotationNoticeStorage.get(ROTATION_NOTICE_PREFIX + accountIdB64) != null
        } catch (_: Throwable) {
            false
        }
    }

    public fun dismissKeysRotatedNotice() {
        signedInAccountIdB64()?.let { accountIdB64 ->
            try {
                rotationNoticeStorage.remove(ROTATION_NOTICE_PREFIX + accountIdB64)
            } catch (_: Throwable) {
                // Shown again at the next launch.
            }
        }
        mutableKeysRotatedNotice.value = false
    }

    /** The keys of this account's own previous identities on this device. */
    private fun ownPredecessorKeys(accountIdB64: String): List<ByteArray> =
        try {
            val rows = ownPredecessorStore.load(accountIdB64)
            rows.map { it.signaturePubkey.copyOf() }.also { rows.forEach { row -> row.zero() } }
        } catch (_: Throwable) {
            emptyList()
        }

    /**
     * The 64-byte seed of the account identity the conversation leaves that
     * exist are bound to: the EARLIEST own predecessor after a rotation
     * (Stage A moves no leaf), else the current seed. The caller zeroes it.
     */
    public fun conversationAccountSeed(): ByteArray? {
        val secrets = mutableIdentitySecrets.value ?: return null
        val accountIdB64 = base64Encode(secrets.accountId)
        return try {
            ownPredecessorStore.conversationSeed(accountIdB64)
        } catch (_: Throwable) {
            null
        } ?: secrets.accountIdentitySeed.copyOf()
    }

    /**
     * ADR-0074 section 3.7: this account's own predecessors as a backup
     * carries them, oldest first; the caller zeroes each seed. Unlike
     * [ownPredecessors] a read that throws is passed on: a backup uploaded
     * without them would cut a restored device off from every conversation.
     */
    public fun backupOwnPredecessors(accountIdB64: String): List<uniffi.lakko_ffi_uniffi.BackupOwnPredecessor> {
        val rows = ownPredecessorStore.load(accountIdB64)
        return try {
            me.lakko.app.backup.ownPredecessorsForBackup(rows)
        } finally {
            rows.forEach { it.zero() }
        }
    }

    /** This account's own previous identities (seeds included), earliest
     *  first; the caller zeroes each. Empty when it never rotated. */
    public fun ownPredecessors(): List<OwnPredecessor> {
        val accountIdB64 = signedInAccountIdB64() ?: return emptyList()
        return try {
            ownPredecessorStore.load(accountIdB64)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Move the read cursor of a previous identity's mailbox forward. */
    public fun advancePredecessorMailboxCursor(signaturePubkey: ByteArray, cursor: Long) {
        val accountIdB64 = signedInAccountIdB64() ?: return
        try {
            ownPredecessorStore.advanceMailboxCursor(accountIdB64, signaturePubkey, cursor)
        } catch (_: Throwable) {
            // Read again from the old cursor next time.
        }
    }

    /** Whether a rotation this device runs is between its commit and its
     *  local adoption: a `key-generation-superseded` seen then is this
     *  device's own doing and must never be read as a reset elsewhere. */
    private fun ownRotationInFlight(accountIdB64: String): Boolean {
        val owed = try {
            rotationOwedStore.load(accountIdB64)
        } catch (_: Throwable) {
            null
        } ?: return false
        return (owed.commitSent || owed.committed) && !owed.adopted
    }

    /** Whether the new words of a rotation this device ran are withheld
     *  (the publish is still owed, UX 18.1). */
    private fun rotationPublishOwed(accountIdB64: String): Boolean =
        try {
            rotationOwedStore.load(accountIdB64)?.let { me.lakko.app.devices.rotationWithholdsPhrase(it) } == true
        } catch (_: Throwable) {
            false
        }

    // ---- the rotating device (the ports of [KeyRotationRunner]) ----------

    private fun rotationSecrets(): IdentitySecrets =
        mutableIdentitySecrets.value ?: throw AuthClientArgError("not signed in")

    /**
     * ADR section 3.2 step 3: generate the new phrase and seed and sign the
     * supersession proof with the OLD account key (14 days), sealed on this
     * device. Idempotent while usable prepared material exists.
     */
    public fun rotationPrepare(nowMs: Long) {
        val secrets = rotationSecrets()
        val accountIdB64 = base64Encode(secrets.accountId)
        preparedRotationStore.load(accountIdB64)?.let { held ->
            val usable = preparedRotationUsable(held.preparedAtMs, nowMs)
            held.zero()
            if (usable) return
        }
        val (entropy, newSeed) = RecoveryMnemonic.generate().use { it.toEntropy() to it.toSeed() }
        try {
            val newEd = Identity.fromSeed(newSeed).use { it.ed25519Seed() }
            val oldEd = Identity.fromSeed(secrets.accountIdentitySeed).use { it.ed25519Seed() }
            val proof = try {
                val nowSecs = nowMs / 1000L
                uniffi.lakko_ffi_uniffi.signSupersessionProof(
                    oldEd,
                    newEd,
                    nowSecs,
                    nowSecs + ROTATION_PROOF_VALIDITY_SECS,
                )
            } finally {
                newEd.fill(0)
                oldEd.fill(0)
            }
            if (!preparedRotationStore.save(accountIdB64, PreparedRotation(entropy, proof, nowMs))) {
                throw IllegalStateException("the new keys could not be stored on this device")
            }
        } finally {
            entropy.fill(0)
            newSeed.fill(0)
        }
    }

    private fun preparedOrThrow(accountIdB64: String): PreparedRotation =
        preparedRotationStore.load(accountIdB64) ?: throw IllegalStateException("no prepared key rotation")

    /** The `key-rotation` envelope of the prepared material (192 bytes). */
    public fun rotationEnvelope(): ByteArray {
        val accountIdB64 = base64Encode(rotationSecrets().accountId)
        val prepared = preparedOrThrow(accountIdB64)
        try {
            return uniffi.lakko_ffi_uniffi.composeKeyRotationEnvelope(
                prepared.preparedAtMs.toULong(),
                prepared.newEntropy,
                prepared.supersessionProof,
            )
        } finally {
            prepared.zero()
        }
    }

    /**
     * ADR section 3.2 step 5: `rotate/start` and `rotate/finish`. On success
     * the new pair is persisted and served before this returns (the old one
     * is superseded). Throws what the client threw.
     */
    public suspend fun rotationCommit(
        freshGrant: String,
        revokeDeviceId: ByteArray?,
    ): me.lakko.app.devices.CommitAnswer.Committed {
        val secrets = rotationSecrets()
        val accountIdB64 = base64Encode(secrets.accountId)
        val prepared = preparedOrThrow(accountIdB64)
        val newSeed = RecoveryMnemonic.fromEntropy(prepared.newEntropy).use { it.toSeed() }
        try {
            val newPubkey = Identity.fromSeed(newSeed).use { it.signaturePublicKey() }
            val token = sessionTokenProvider.current() ?: secrets.sessionToken
            val result = authClientFactory().use {
                it.rotateAccountKeys(
                    sessionToken = token,
                    freshGrant = freshGrant,
                    seed = newSeed,
                    newSignaturePubkey = newPubkey,
                    supersessionProof = prepared.supersessionProof,
                    revokeDeviceIds = listOfNotNull(revokeDeviceId),
                    // ADR-0099 F3: the NEW key proves itself for this account.
                    identityProof = identityProofFor(newSeed, secrets.accountId),
                )
            }
            // The grant the rotation used is of the previous generation and
            // is spent; the answer carries none.
            freshAuth.clear()
            persistSessionPairBestEffort(accountIdB64, result.session)
            sessionTokenProvider.update(result.session)
            return me.lakko.app.devices.CommitAnswer.Committed(
                attestationB64 = base64Encode(result.attestation),
                keyGeneration = result.keyGeneration,
            )
        } finally {
            newSeed.fill(0)
            prepared.zero()
        }
    }

    /**
     * A `rotate/finish` had no answer: ask auth whether the account is at
     * the prepared key, with the session upgrade only that key can sign.
     */
    public suspend fun rotationResolveLostCommit(): me.lakko.app.devices.LostCommit {
        val secrets = rotationSecrets()
        val accountIdB64 = base64Encode(secrets.accountId)
        val prepared = preparedRotationStore.load(accountIdB64) ?: return me.lakko.app.devices.LostCommit.NotCommitted
        val held = sessionTokenProvider.peek() ?: secrets.session
        val newEd = try {
            RecoveryMnemonic.fromEntropy(prepared.newEntropy).use { mnemonic ->
                val seed = mnemonic.toSeed()
                try {
                    Identity.fromSeed(seed).use { it.ed25519Seed() }
                } finally {
                    seed.fill(0)
                }
            }
        } finally {
            prepared.zero()
        }
        val outcome: UpgradeOutcome = try {
            UpgradeOutcome.Upgraded(
                authClientFactory().use { it.sessionUpgrade(held.refreshToken, secrets.accountId, newEd) },
            )
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (cause: Throwable) {
            upgradeOutcomeOf(cause)
        } finally {
            newEd.fill(0)
        }
        return when (outcome) {
            is UpgradeOutcome.Upgraded -> {
                // A usable pair either way.
                persistSessionPairBestEffort(accountIdB64, outcome.pair)
                sessionTokenProvider.update(outcome.pair)
                if (upgradeProvesKey(held.keyGeneration, outcome.pair)) {
                    me.lakko.app.devices.LostCommit.Committed(outcome.pair.keyGeneration)
                } else {
                    me.lakko.app.devices.LostCommit.NotCommitted
                }
            }
            // The statement by the prepared key was not accepted: the
            // account is not at it.
            UpgradeOutcome.NotAccepted -> me.lakko.app.devices.LostCommit.NotCommitted
            UpgradeOutcome.DeviceRevoked, UpgradeOutcome.RefreshInvalid, is UpgradeOutcome.Unanswered ->
                me.lakko.app.devices.LostCommit.Unknown
        }
    }

    /** ADR section 3.2 step 6 on the rotating device. */
    public fun rotationAdopt() {
        val wipes = me.lakko.app.account.AccountStoreGate.wipeMark()
        val secrets = rotationSecrets()
        val accountIdB64 = base64Encode(secrets.accountId)
        val prepared = preparedOrThrow(accountIdB64)
        try {
            adoptRotatedKeys(
                accountIdB64 = accountIdB64,
                newEntropy = prepared.newEntropy,
                pair = null,
                asKeptDevice = false,
                wipes = wipes,
            )
        } finally {
            prepared.zero()
        }
    }

    /**
     * ADR section 3.5 "Discovery": the directory upload with the proof AND
     * the attestation (the proven-rotation arm). Without the proof it is the
     * attested reset arm (the fallback when the row no longer holds the key
     * the proof was signed by); without the attestation (a commit learned
     * from the session upgrade) the proof alone.
     */
    public suspend fun rotationPublishIdentity(
        attestationB64: String?,
        withProof: Boolean,
    ): me.lakko.app.devices.IdentityPublish {
        val secrets = rotationSecrets()
        val accountIdB64 = base64Encode(secrets.accountId)
        val prepared = preparedRotationStore.load(accountIdB64)
        val proofB64 = prepared?.let { base64Encode(it.supersessionProof) }
        prepared?.zero()
        if (withProof && proofB64 == null) {
            return me.lakko.app.devices.IdentityPublish.Retry(IllegalStateException("no supersession proof"))
        }
        val attestation = attestationB64?.let { base64Decode(it) }
        if (!withProof && attestation == null) {
            return me.lakko.app.devices.IdentityPublish.Retry(IllegalStateException("nothing to publish with"))
        }
        val sessionToken = sessionTokenProvider.current() ?: secrets.sessionToken
        val error: Throwable? = try {
            val discovery = discoveryClientFactory()
            try {
                discovery.setSessionToken(sessionToken)
                Identity.fromSeed(secrets.accountIdentitySeed).use { identity ->
                    val signaturePubkey = identity.signaturePublicKey()
                    if (attestation != null) {
                        val verdict = verifyResetAttestationLocally(attestation, secrets.accountId, signaturePubkey)
                        if (verdict is ResetAttestationVerdict.Unusable) {
                            return me.lakko.app.devices.IdentityPublish.Retry(
                                IllegalStateException("the attestation could not be verified on this device"),
                            )
                        }
                    }
                    // ADR-0074 section 3.7: signed on every attempt, so a
                    // retried upload carries it too. The attested fallback
                    // carries it as well: the leaves stay under the old key on
                    // that arm too, and discovery clears the link on a key
                    // change that brings none.
                    val link = rotationConversationLink(accountIdB64, secrets.accountIdentitySeed)
                    if (withProof && link == null) {
                        return me.lakko.app.devices.IdentityPublish.Retry(
                            IllegalStateException("no earlier account key to link"),
                        )
                    }
                    discovery.uploadIdentityBundle(
                        accountId = secrets.accountId,
                        signaturePubkey = signaturePubkey,
                        x25519Pubkey = identity.x25519PublicKey(),
                        x25519Binding = uniffi.lakko_ffi_uniffi.signX25519Binding(identity),
                        supersessionProofB64 = if (withProof) proofB64 else null,
                        conversationLink = link,
                        // With the proof, discovery forwards it as the log
                        // leaf's authorisation; the attested-reset fallback
                        // is a first entry for this key and self-signs.
                        leafAuth = if (withProof) {
                            null
                        } else {
                            signLeafGenesis(identity.ed25519Seed(), transparencyAccountKey(secrets.accountId))
                        },
                        genesisAttest = null,
                        keyResetAttest = attestation,
                    )
                }
            } finally {
                discovery.close()
            }
            null
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            cause
        }
        return me.lakko.app.devices.rotationIdentityPublishOf(error)
    }

    /**
     * ADR-0074 section 3.7: the two-way link from the key every conversation
     * leaf stays under (the OLDEST own predecessor) to [currentSeed]. `null`
     * when no predecessor is readable, which after an adoption is a failure
     * of the store.
     */
    private fun rotationConversationLink(accountIdB64: String, currentSeed: ByteArray): ByteArray? {
        val rows = ownPredecessorStore.load(accountIdB64)
        try {
            return conversationLinkOf(
                rows = rows,
                currentSeed = currentSeed,
                nowSecs = System.currentTimeMillis() / 1000L,
                ed25519Of = { seed -> Identity.fromSeed(seed).use { it.ed25519Seed() } },
                sign = { conversation, current, at ->
                    uniffi.lakko_ffi_uniffi.signConversationLink(conversation, current, at)
                },
            )
        } finally {
            rows.forEach { it.zero() }
        }
    }

    /**
     * ADR section 3.5 "DS": move the DeviceGroup journal's root from the one
     * the OLD seed derives to the one the NEW seed derives, a plain transfer
     * (ADR-0078 phase 6). Run by the rotating device and by a kept device
     * when it adopts (whoever is first moves it; the other finds it moved).
     * `true` once the new root IS the journal's root. The journal id is
     * derived from the lineage seed (the earliest predecessor), so the
     * rotation does not move it.
     */
    public suspend fun rotationMoveDeviceGroupRoot(): Boolean {
        val secrets = rotationSecrets()
        val accountIdB64 = base64Encode(secrets.accountId)
        val newSeed = secrets.accountIdentitySeed.copyOf()
        val oldSeed = ownPredecessorStore.load(accountIdB64).let { rows ->
            val last = rows.lastOrNull()?.phraseSeed?.copyOf()
            rows.forEach { it.zero() }
            last
        }
        try {
            if (oldSeed == null) return true
            val journalId = me.lakko.app.devices.DeviceGroupLifecycle.groupId(applicationContext, accountIdB64, newSeed)
                ?: return false
            val access = me.lakko.app.devices.DeviceGroupJournalAccess
            val oldRoot = access.rootOfSeed(oldSeed, journalId) ?: return false
            val newRoot = access.rootOfSeed(newSeed, journalId) ?: return false
            val moved = me.lakko.app.ds.DsClient().use { ds ->
                me.lakko.app.ds.transferRootOrConfirm(
                    journalId = journalId,
                    oldRoot = oldRoot,
                    newRoot = newRoot,
                    put = { make -> ds.putStatement(make) },
                )
            }
            if (moved) me.lakko.app.devices.sync.DeviceGroupSyncRepository.active?.rebindRoot(newSeed)
            return moved
        } finally {
            newSeed.fill(0)
            oldSeed?.fill(0)
        }
    }

    /**
     * The seeds the steps that follow the seed outside MLS move between
     * (ADR section 3.5): the LATEST own predecessor's phrase seed and the
     * session's current one, as fresh copies the caller zeroes. `null` when
     * no predecessor is readable on this device; after an adoption that is
     * a failure of the store, and the callers keep their step owed.
     */
    public fun rotationSeedPair(): Pair<ByteArray, ByteArray>? {
        val secrets = rotationSecrets()
        val accountIdB64 = base64Encode(secrets.accountId)
        val previous = ownPredecessorStore.load(accountIdB64).let { rows ->
            val last = rows.lastOrNull()?.phraseSeed?.copyOf()
            rows.forEach { it.zero() }
            last
        } ?: return null
        return previous to secrets.accountIdentitySeed.copyOf()
    }

    /**
     * ADR section 3.5, "Channels": hand the owner key of every channel this
     * device publishes to from the predecessor's key to the current one.
     * `true` only when every channel has a verdict; throws when the channel
     * list could not be read. Run by the rotating device as a step of its
     * owed record and, idempotently, by a kept device when it adopts.
     */
    public suspend fun rotationMoveOwnedChannels(): Boolean {
        val accountIdB64 = base64Encode(rotationSecrets().accountId)
        // Called only after the new keys were adopted, when a predecessor
        // always exists: none readable is a failure, not "nothing to do".
        val (oldSeed, newSeed) = rotationSeedPair() ?: return false
        val lineage = try {
            ownPredecessorStore.conversationSeed(accountIdB64)
        } catch (_: Throwable) {
            null
        }
        return try {
            withContext(Dispatchers.IO) {
                me.lakko.app.channels.KeyRotationChannels.handOverAll(
                    applicationContext,
                    accountIdB64,
                    oldSeed,
                    newSeed,
                    lineage,
                )
            }
        } finally {
            oldSeed.fill(0)
            newSeed.fill(0)
            lineage?.fill(0)
        }
    }

    /**
     * ADR section 3.5, "Backup": re-seal the backup under the phrase this
     * device holds NOW and upload it, awaited. Throws on anything but an
     * accepted upload, so the rotation keeps the step owed; nothing here is
     * best-effort. [knownGroupIdsHex] (the groups this device holds) comes
     * from the chat layer, [syncedState] from the DeviceGroup sync runtime.
     * The envelope carries no MLS state.
     */
    public suspend fun rotationSealBackup(
        knownGroupIdsHex: List<String>,
        syncedState: ByteArray?,
    ) {
        val secrets = rotationSecrets()
        val accountIdB64 = base64Encode(secrets.accountId)
        val phrase = DevicePhrase.read(applicationContext, accountIdB64)
            ?: throw IllegalStateException("the new phrase is not readable on this device")
        withContext(Dispatchers.IO) {
            val phraseBytes = phrase.toByteArray(Charsets.UTF_8)
            val phraseSeed = RecoveryMnemonic.fromPhrase(phrase).use { it.toSeed() }
            try {
                // An envelope sealed under the OLD words would be exactly
                // the backup this step exists to replace.
                check(phraseSeed.contentEquals(secrets.accountIdentitySeed)) {
                    "the phrase on this device is not the rotated one"
                }
                val seed = me.lakko.app.backup.ed25519SeedFromIdentitySeed(phraseSeed)
                val predecessors = backupOwnPredecessors(accountIdB64)
                try {
                    val contacts =
                        me.lakko.app.contacts.AcceptedContactsStore.load(applicationContext, accountIdB64).map { c ->
                            uniffi.lakko_ffi_uniffi.BackupContactRecord(
                                ed25519Pubkey = c.request.fromPubkey,
                                x25519Pubkey = ByteArray(32),
                                displayName = c.displayName ?: "",
                                accountId = c.request.fromAccountId,
                            )
                        }
                    me.lakko.app.backup.BackupClient().use { client ->
                        client.setSessionToken(secrets.sessionToken)
                        client.uploadNow(
                            accountId = secrets.accountId,
                            ed25519Seed = seed,
                            phraseBytes = phraseBytes,
                            contacts = contacts,
                            context = applicationContext,
                            accountIdB64 = accountIdB64,
                            // What this device holds, plus what a restored
                            // backup named that it has not joined yet.
                            knownGroupIdsHex = me.lakko.app.backup.BackupRestoreStore.backupGroupIds(
                                applicationContext,
                                accountIdB64,
                                knownGroupIdsHex,
                            ),
                            syncedState = syncedState,
                            ownPredecessors = predecessors,
                            personal = me.lakko.app.backup.BackupPersonal.of(applicationContext, accountIdB64),
                        )
                    }
                } finally {
                    seed.fill(0)
                    predecessors.forEach { it.seed.fill(0) }
                }
            } finally {
                phraseSeed.fill(0)
                phraseBytes.fill(0)
            }
            // The scheduled backup has nothing older to send.
            val now = System.currentTimeMillis()
            me.lakko.app.backup.AutoBackupStore.save(
                applicationContext,
                accountIdB64,
                me.lakko.app.backup.AutoBackup.markedUploaded(
                    me.lakko.app.backup.AutoBackupStore.load(applicationContext, accountIdB64),
                    now,
                ),
            )
        }
    }

    /** The publish landed far enough: the new words may be shown. */
    public fun rotationPhraseReleased() {
        mutablePublishOwedRevision.value = mutablePublishOwedRevision.value + 1
        reevaluateRecoveryEmail()
    }

    /**
     * The account keys changed (a rotation ran, here or on another device):
     * the account's seal announcement is published again under the NEW key,
     * its numbering continued (ADR-0101 section 10).
     */
    private fun reevaluateRecoveryEmail() {
        if (mutableIdentitySecrets.value == null) return
        pushScope.launchBound(accountBinding) { announceSealsBestEffort("rotation") }
    }

    public fun rotationDiscardPrepared() {
        reevaluateRecoveryEmail()
        val accountIdB64 = signedInAccountIdB64() ?: return
        try {
            preparedRotationStore.clear(accountIdB64)
        } catch (_: Throwable) {
            // Dropped by the wipe at the latest.
        }
    }

    // ---- a kept device ----------------------------------------------------

    /**
     * A `key-rotation` envelope dispatched from the account's OWN
     * DeviceGroup (the only place it means anything; the sync runtime is the
     * only caller). Verified with the account key this device holds and
     * stored as PENDING; nothing changes until the server side shows its
     * key as the account's.
     */
    public fun onKeyRotationEnvelope(plaintext: ByteArray) {
        val secrets = mutableIdentitySecrets.value ?: return
        val accountIdB64 = base64Encode(secrets.accountId)
        val nowMs = System.currentTimeMillis()
        val verified = try {
            val held = Identity.fromSeed(secrets.accountIdentitySeed).use { it.signaturePublicKey() }
            uniffi.lakko_ffi_uniffi.verifyKeyRotationEnvelope(plaintext, held, nowMs / 1000L)
        } catch (cause: Throwable) {
            // The code only; never a payload byte.
            Log.w("lakko-auth", "a key-rotation envelope was dropped: ${cause.javaClass.simpleName}")
            return
        }
        val incoming = PendingRotation(
            newSignaturePubkey = verified.newSignaturePubkey,
            newEntropy = verified.newEntropy,
            supersessionProof = verified.supersessionProof,
            preparedAtMs = verified.preparedAtMs.toLong(),
            proofExpiresAtUnixSecs = verified.proofExpiresAtUnixSecs,
        )
        try {
            val held = agedPendingRotations(accountIdB64, nowMs)
            val stored = pendingRotationStore.save(accountIdB64, withPendingRotation(held, incoming))
            held.forEach { it.zero() }
            if (!stored) Log.w("lakko-auth", "a key-rotation envelope could not be stored")
        } finally {
            incoming.zero()
        }
        // The commit may already be visible in the directory.
        pushScope.launchBound(accountBinding) {
            try {
                checkPendingRotations()
            } catch (cause: Throwable) {
                if (cause is kotlinx.coroutines.CancellationException) throw cause
                Log.w("lakko-auth", "pending key rotation not checked: ${cause.javaClass.simpleName}")
            }
        }
    }

    /** The pending envelopes, with the expired ones dropped (14 days). */
    private fun agedPendingRotations(accountIdB64: String, nowMs: Long): List<PendingRotation> {
        val held = pendingRotationStore.load(accountIdB64)
        if (held.isEmpty()) return held
        val kept = withoutExpiredRotations(held, nowMs) { preparedAtMs, now ->
            uniffi.lakko_ffi_uniffi.keyRotationPendingExpired(
                preparedAtMs.coerceAtLeast(0).toULong(),
                now.coerceAtLeast(0).toULong(),
            )
        }
        if (kept.size != held.size) {
            pendingRotationStore.save(accountIdB64, kept)
            held.filterNot { it in kept }.forEach { it.zero() }
        }
        return kept
    }

    /**
     * At a landing and after an envelope arrived: when the published
     * identity bundle carries a pending envelope's key, adopt it. Reads the
     * directory; changes nothing on a read failure.
     */
    public suspend fun checkPendingRotations() {
        val secrets = mutableIdentitySecrets.value ?: return
        val accountIdB64 = base64Encode(secrets.accountId)
        if (mutableKeyResetSignOut.value != null) return
        val pending = agedPendingRotations(accountIdB64, System.currentTimeMillis())
        if (pending.isEmpty()) return
        try {
            val published = try {
                val discovery = discoveryClientFactory()
                try {
                    sessionTokenProvider.peek()?.let { discovery.setSessionToken(it.accessToken) }
                    discovery.identityFetch(secrets.accountId)?.let { base64Decode(it.signature_pubkey) }
                } finally {
                    discovery.close()
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                return
            }
            val verdict = keptDeviceVerdict(pending, published, superseded = false, journalRead = true)
            if (verdict is KeptDeviceVerdict.Adopt) {
                resolveSupersession(accountIdB64, candidates = listOf(verdict.pending))
            }
        } finally {
            pending.forEach { it.zero() }
        }
    }

    /**
     * This device's session was answered `key-generation-superseded` (or the
     * directory serves another key at a higher generation), and it holds the
     * account's keys. Before it is treated as a reset: adopt a pending
     * rotation the server accepts, reading the DeviceGroup journal to its
     * head once when none is held. Never wipes on a failed request.
     */
    private suspend fun resolveSupersession(accountIdB64: String, candidates: List<PendingRotation>? = null) {
        // Before the first look at the live session: the adoption below runs
        // after round trips, and a Forget device in between refuses its
        // phrase row.
        val wipes = me.lakko.app.account.AccountStoreGate.wipeMark()
        if (!supersessionInFlight.compareAndSet(false, true)) return
        mutableKeysUpdating.value = true
        try {
            var journalRead = false
            var waitMs = SUPERSESSION_RETRY_FIRST_MS
            while (true) {
                val secrets = mutableIdentitySecrets.value ?: return
                if (base64Encode(secrets.accountId) != accountIdB64) return
                if (mutableKeyResetSignOut.value != null) return
                val pending = candidates ?: agedPendingRotations(accountIdB64, System.currentTimeMillis())
                val verdict = if (candidates != null) {
                    KeptDeviceVerdict.TryUpgrade(candidates)
                } else {
                    keptDeviceVerdict(pending, publishedKey = null, superseded = true, journalRead = journalRead)
                }
                when (verdict) {
                    is KeptDeviceVerdict.TryUpgrade, is KeptDeviceVerdict.Adopt -> {
                        val tries = (verdict as? KeptDeviceVerdict.TryUpgrade)?.candidates
                            ?: listOf((verdict as KeptDeviceVerdict.Adopt).pending)
                        when (val resolution = keptResolutionOf(tries.map { it to tryUpgrade(secrets, it) })) {
                            is KeptResolution.Adopted -> {
                                adoptRotatedKeys(
                                    accountIdB64 = accountIdB64,
                                    newEntropy = resolution.pending.newEntropy,
                                    pair = resolution.pair,
                                    asKeptDevice = true,
                                    wipes = wipes,
                                )
                                reevaluateRecoveryEmail()
                                return
                            }
                            KeptResolution.Removed -> {
                                signOutForKeyReset(accountIdB64, KeyResetSignOut.Kind.Removed)
                                return
                            }
                            KeptResolution.SignInAgain -> {
                                onRefreshInvalid(accountIdB64)
                                return
                            }
                            KeptResolution.Reset -> {
                                // A directory match that auth does not back
                                // decides nothing.
                                if (candidates != null) return
                                if (journalRead) {
                                    signOutForKeyReset(accountIdB64, KeyResetSignOut.Kind.Reset, sealed = ownResetSealed(secrets))
                                    return
                                }
                                if (journalReadStep(readDeviceGroupJournalOnce(secrets.accountId, accountIdB64)) ==
                                    JournalReadStep.Decide
                                ) {
                                    journalRead = true
                                } else {
                                    kotlinx.coroutines.delay(waitMs)
                                    waitMs = (waitMs * 2).coerceAtMost(SUPERSESSION_RETRY_MAX_MS)
                                }
                            }
                            KeptResolution.Later -> {
                                if (candidates != null) return
                                kotlinx.coroutines.delay(waitMs)
                                waitMs = (waitMs * 2).coerceAtMost(SUPERSESSION_RETRY_MAX_MS)
                            }
                        }
                    }
                    KeptDeviceVerdict.ReadJournalOnce -> {
                        // No answer from the journal is never a wipe: wait and
                        // read again.
                        if (journalReadStep(readDeviceGroupJournalOnce(secrets.accountId, accountIdB64)) ==
                            JournalReadStep.Decide
                        ) {
                            journalRead = true
                        } else {
                            kotlinx.coroutines.delay(waitMs)
                            waitMs = (waitMs * 2).coerceAtMost(SUPERSESSION_RETRY_MAX_MS)
                        }
                    }
                    KeptDeviceVerdict.TreatAsReset -> {
                        signOutForKeyReset(accountIdB64, KeyResetSignOut.Kind.Reset, sealed = ownResetSealed(secrets))
                        return
                    }
                    KeptDeviceVerdict.Nothing -> return
                }
            }
        } finally {
            mutableKeysUpdating.value = false
            supersessionInFlight.set(false)
        }
    }

    /** One upgrade trial: the refresh with a statement by [pending]'s key. */
    private suspend fun tryUpgrade(secrets: IdentitySecrets, pending: PendingRotation): UpgradeOutcome {
        val held = sessionTokenProvider.peek() ?: secrets.session
        val newEd = RecoveryMnemonic.fromEntropy(pending.newEntropy).use { mnemonic ->
            val seed = mnemonic.toSeed()
            try {
                Identity.fromSeed(seed).use { it.ed25519Seed() }
            } finally {
                seed.fill(0)
            }
        }
        return try {
            val pair = authClientFactory().use { it.sessionUpgrade(held.refreshToken, secrets.accountId, newEd) }
            // A credential that was not of a lower generation is refreshed
            // without the statement being read: that proves nothing.
            if (upgradeProvesKey(held.keyGeneration, pair)) {
                UpgradeOutcome.Upgraded(pair)
            } else {
                persistSessionPairBestEffort(base64Encode(secrets.accountId), pair)
                sessionTokenProvider.update(pair)
                UpgradeOutcome.NotAccepted
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (cause: Throwable) {
            upgradeOutcomeOf(cause)
        } finally {
            newEd.fill(0)
        }
    }

    /**
     * ADR section 3.3 "Order on a superseded device": read the DeviceGroup
     * journal to its head, once (the DS does not use session tokens). A sync
     * runtime that is polling does the read; when none is (the refusal came
     * at launch before the session shell started it, or it could not open),
     * this device opens its OWN persisted DeviceGroup into a throwaway handle
     * and reads from the persisted cursor to the head, handing each
     * key-rotation envelope to [onKeyRotationEnvelope] and persisting nothing
     * ([readJournalStandalone]). [JournalCatchUp.Offline] is not a read: the
     * caller waits and reads again, never wipes on it.
     */
    private suspend fun readDeviceGroupJournalOnce(accountIdBytes: ByteArray, accountIdB64: String): JournalCatchUp {
        if (me.lakko.app.devices.sync.DeviceGroupSyncRepository.hasLiveRuntime()) {
            val read = try {
                me.lakko.app.devices.sync.DeviceGroupSyncRepository.awaitHeadOnce(JOURNAL_HEAD_WAIT_MS)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "the device list's journal could not be read: ${cause.javaClass.simpleName}")
                false
            }
            if (read) return JournalCatchUp.Read
        }
        val accountId = accountIdBytes.copyOf()
        val outcome = withContext(Dispatchers.IO) {
            readJournalStandalone(
                open = {
                    me.lakko.app.devices.sync.DeviceGroupStandaloneJournal.open(applicationContext, accountId, accountIdB64)
                },
                intake = { envelope -> onKeyRotationEnvelope(envelope) },
                classify = { me.lakko.app.devices.sync.DeviceGroupStandaloneJournal.classify(it) },
                deadlineMs = JOURNAL_HEAD_WAIT_MS,
            )
        }
        Log.i("lakko-auth", "the device list's journal, read on its own: $outcome")
        return outcome
    }

    /**
     * Adopt rotated account keys (ADR section 3.3 "Adopting", and step 6 of
     * 3.2 on the rotating device): the new seed and phrase replace the old
     * ones, the old identity is kept as this account's predecessor, and
     * NOTHING else local changes - every chat, contact and message stays,
     * the DeviceGroup stays, the device binding stays (Stage A re-binds no
     * leaf). The predecessor is stored BEFORE the seed is overwritten, so no
     * crash loses the key the existing conversations are bound to.
     */
    private fun adoptRotatedKeys(
        accountIdB64: String,
        newEntropy: ByteArray,
        pair: SessionPair?,
        asKeptDevice: Boolean,
        /** Taken by the caller before its own checks of the live session: a
         *  Forget device after it refuses the phrase row written here. */
        wipes: me.lakko.app.account.AccountStoreGate.WipeMark,
    ) {
        val live = mutableIdentitySecrets.value?.takeIf { base64Encode(it.accountId) == accountIdB64 }
            ?: throw AuthClientArgError("no session to adopt the new keys into")
        val (phrase, newSeed) = RecoveryMnemonic.fromEntropy(newEntropy).use { it.phrase() to it.toSeed() }
        val oldSeed = live.accountIdentitySeed
        if (!oldSeed.contentEquals(newSeed)) {
            val oldPubkey = Identity.fromSeed(oldSeed).use { it.signaturePublicKey() }
            val newPubkey = Identity.fromSeed(newSeed).use { it.signaturePublicKey() }
            val kept = ownPredecessorStore.add(
                accountIdB64,
                OwnPredecessor(oldPubkey, oldSeed.copyOf(), System.currentTimeMillis()),
            )
            if (!kept) {
                newSeed.fill(0)
                throw IllegalStateException("the previous account key could not be kept; nothing was changed")
            }
            // Not written over a wipe of the account since [wipes]: the
            // adoption then ends as work of a session that is over.
            try {
                SignInKeyWrites.required(wipes, accountIdB64) {
                    AccountIdentitySeedStore.putAccountIdentitySeed(applicationContext, accountIdB64, newSeed)
                }
            } catch (stale: me.lakko.app.StaleBindingException) {
                newSeed.fill(0)
                throw stale
            }
            DevicePhrase.store(applicationContext, accountIdB64, phrase, DevicePhrase.LandingPath.KeyRotation, wipes)
            // The same proven-predecessor rule this device applies to its
            // contacts, for its own account.
            me.lakko.app.contacts.ProvenPredecessors.recordProven(
                store = me.lakko.app.contacts.SharedPrefsProvenLinkStore(applicationContext),
                ownerAccountIdB64 = accountIdB64,
                accountIdB64 = accountIdB64,
                oldKeyB64 = base64Encode(oldPubkey),
                newKeyB64 = base64Encode(newPubkey),
            )
            // Auth moved its recorded identity key with the rotation: no
            // genesis mint for the new key.
            genesisRecorded.markRecorded(accountIdB64, base64Encode(newPubkey))
        }
        if (pair != null) {
            persistSessionPairBestEffort(accountIdB64, pair, wipes)
            sessionTokenProvider.update(pair)
        }
        val session = pair ?: sessionTokenProvider.peek() ?: live.session
        mutableIdentitySecrets.value = live.copy(accountIdentitySeed = newSeed, session = session)
        // The envelopes did their work (the adopted one, and any that named
        // a key that never became the account's).
        try {
            pendingRotationStore.clear(accountIdB64)
        } catch (_: Throwable) {
            // Aged out later.
        }
        if (asKeptDevice) {
            try {
                me.lakko.app.account.AccountStoreGate.write(accountIdB64) {
                    rotationNoticeStorage.set(ROTATION_NOTICE_PREFIX + accountIdB64, "1")
                }
            } catch (_: Throwable) {
                // Shown for this process only.
            }
            mutableKeysRotatedNotice.value = true
            Log.i("lakko-auth", "the account keys were changed on another device; this device has the new ones")
            // The DeviceGroup journal's root follows the seed; whichever
            // device gets there first moves it.
            pushScope.launchBound(accountBinding) {
                try {
                    rotationMoveDeviceGroupRoot()
                } catch (cause: Throwable) {
                    if (cause is kotlinx.coroutines.CancellationException) throw cause
                    Log.w("lakko-auth", "device list root not confirmed after adopting: ${cause.javaClass.simpleName}")
                }
            }
            // The channels this device publishes to follow the new owner
            // key: idempotent, whichever device gets there first hands each
            // over (ADR section 3.5, "Channels"). Not this device's owed
            // record: a kept device has none, and the rotating device's
            // record carries the step.
            pushScope.launchBound(accountBinding) {
                try {
                    if (!rotationMoveOwnedChannels()) {
                        Log.w("lakko-auth", "a channel owner handover got no verdict after adopting; the rotating device's step covers it")
                    }
                } catch (cause: Throwable) {
                    if (cause is kotlinx.coroutines.CancellationException) throw cause
                    Log.w("lakko-auth", "channel owner handover not run after adopting: ${cause.javaClass.simpleName}")
                }
            }
        }
        mutableKeysAdoptedRevision.value = mutableKeysAdoptedRevision.value + 1
    }

    /** The refresh credential is gone (`refresh-invalid`): the sign-in
     *  screen, nothing wiped - the keys are still this account's. */
    private fun onRefreshInvalid(accountIdB64: String) {
        if (signedInAccountIdB64() != accountIdB64 && pendingRecovery.get()?.accountIdB64 != accountIdB64) return
        if (mutableKeyResetSignOut.value != null) return
        Log.w("lakko-auth", "the session could not be refreshed: signing out (nothing wiped)")
        logout()
    }

    /**
     * The wipe of the signed-out screen (ADR-0073 section 3.5): the FULL
     * forget-device wipe, run by the app root after it stopped every
     * runtime, with two differences from the tapped Forget device - nothing
     * is published or deleted server-side first (the KeyPackage row is
     * already gone with the reset, and the token is superseded), and the
     * only network call is the best-effort push unregister (nothing else can
     * tear those rows down, G-36) with the anonymous tokens the account
     * still holds. Moves the screen to its "removed" phase when done.
     */
    public fun wipeAfterKeyReset() {
        val signOut = mutableKeyResetSignOut.value ?: return
        if (signOut.phase == KeyResetSignOut.Phase.Removed) return
        val accountIdB64 = signOut.accountIdB64
        me.lakko.app.push.PushSignOut.clearFirst(applicationContext)
        suspensionController.clear()
        SuspensionGate.set(false)
        // The unregister draws its token from THIS session's pool, read
        // before the live secrets go.
        val departingSession = currentAnonSession()
            ?: pendingRecovery.get()?.let {
                me.lakko.app.anon.AnonSession(accountKey = it.accountIdB64, bearer = it.sessionToken)
            }
        // ADR-0074 section 1.1 - the recall record is written BEFORE
        // anything is deleted (the seed it holds is about to go). A record
        // that could not be written means the full wipe: nothing half-kept.
        val recallRecord = if (signOut.keepsRecall) writeRecallRecord(accountIdB64, signOut.username) else null
        // Inside the store gate, as in [forgetDevice]: the wipe waits for a
        // write of this account still in flight on another thread, and none
        // starts while it deletes or after it. The bound-account stores are
        // unbound first, so none of them writes the wiped rows back.
        me.lakko.app.account.AccountStoreGate.seal(accountIdB64) {
            me.lakko.app.contacts.AcceptedContactsStore.unbind()
            if (recallRecord != null) {
                me.lakko.app.account.AccountLocalWipe.wipeKeepingRecallRecord(applicationContext, accountIdB64)
            } else {
                me.lakko.app.account.AccountLocalWipe.wipeAccountLocalData(applicationContext, accountIdB64)
            }
        }
        if (sessionStore.load()?.accountIdB64 == accountIdB64) sessionStore.clear()
        clearIdentitySecrets()
        sessionTokenProvider.clear()
        me.lakko.app.anon.AnonTokens.releaseSession()
        // media-messages section 11 — no tray outlives its session.
        me.lakko.app.ui.chat.ComposerTrays.clearAll()
        me.lakko.app.storage.BlobAccess.clear()
        clearPendingRecovery()
        pendingFreshPhrase.getAndSet(null)?.seed?.fill(0)
        landedState = AuthState.Anon()
        mutableGuest.value = null
        unsubscribePushBestEffort("key-reset", departingSession, null)
        if (recallRecord != null) {
            // "Was it you?" replaces the signed-out screen.
            mutableRecall.value = RecallUi(
                accountIdB64 = accountIdB64,
                username = recallRecord.username,
                learnedAtMs = recallRecord.learnedAtMs,
            )
            recallRecord.zero()
            mutableKeyResetSignOut.value = null
        } else {
            mutableKeyResetSignOut.value = signOut.copy(phase = KeyResetSignOut.Phase.Removed)
        }
    }

    // -----------------------------------------------------------------
    // ADR-0074 part 1: "Was it you?" and taking the account back
    // -----------------------------------------------------------------

    /**
     * Build and store the recall record of [accountIdB64] from the seed this
     * device still holds: the 32-byte Ed25519 seed of the account identity,
     * NOT the 64-byte phrase seed. `null` when no seed is held or the record
     * could not be stored (the caller then runs the full wipe).
     */
    private fun writeRecallRecord(accountIdB64: String, username: String): RecallRecord? {
        val phraseSeed = mutableIdentitySecrets.value
            ?.takeIf { base64Encode(it.accountId) == accountIdB64 }?.accountIdentitySeed?.copyOf()
            ?: pendingFreshPhrase.get()?.takeIf { it.accountIdB64 == accountIdB64 }?.seed?.copyOf()
            ?: try {
                AccountIdentitySeedStore.getAccountIdentitySeed(applicationContext, accountIdB64)
            } catch (_: Throwable) {
                null
            }
            ?: return null
        return try {
            val signingSeed = Identity.fromSeed(phraseSeed).use { it.ed25519Seed() }
            // ADR-0101 section 7 item 8: the OLD keys lock is named by the
            // lineage identity, read now (the wipe takes the predecessors).
            val keysLockRoot = try {
                me.lakko.app.devices.DeviceGroupLifecycle.lineageSeed(applicationContext, accountIdB64, phraseSeed)
                    ?.let { lineage ->
                        try {
                            Identity.fromSeed(lineage).use { uniffi.lakko_ffi_uniffi.ownedKeysLockRoot(it) }
                        } finally {
                            lineage.fill(0)
                        }
                    }
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "the owned-channels keys lock root was not kept: ${cause.javaClass.simpleName}")
                null
            }
            val record = RecallRecord(
                accountId = base64Decode(accountIdB64),
                oldAccountSeed = signingSeed,
                username = username,
                learnedAtMs = System.currentTimeMillis(),
                ownedKeysLockRoot = keysLockRoot,
            )
            if (recallStore.save(record)) {
                record
            } else {
                record.zero()
                Log.w("lakko-auth", "the recall record could not be stored; running the full wipe")
                null
            }
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "the recall record could not be built: ${cause.javaClass.simpleName}")
            null
        } finally {
            phraseSeed.fill(0)
        }
    }

    /**
     * The launch half: a recall record on disk brings "Was it you?" back
     * (or, past the window by this device's clock, finishes the wipe).
     * `true` when a record was found.
     */
    private fun restoreRecallAtLaunch(): Boolean {
        val record = try {
            recallStore.loadAny()
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "reading the recall record failed: ${cause.javaClass.simpleName}")
            null
        } ?: return false
        val ui = RecallUi(
            accountIdB64 = record.accountIdB64,
            username = record.username,
            learnedAtMs = record.learnedAtMs,
        )
        record.zero()
        if (recallExpired(ui.learnedAtMs, null, System.currentTimeMillis())) {
            endRecall(ui, RecallEnd.NotPossible)
        } else {
            mutableRecall.value = ui
        }
        return true
    }

    /**
     * End the recall without the account being taken back: destroy the
     * record and hand over to the signed-out screen, whose wipe (the FULL
     * one, run by the app root as for any reset) finishes the deletion and
     * then offers `Sign in`.
     */
    private fun endRecall(ui: RecallUi, reason: RecallEnd) {
        Log.w("lakko-auth", "the recall ended without taking the account back ($reason)")
        recallStore.delete(ui.accountIdB64)
        mutableKeyResetSignOut.value = KeyResetSignOut(
            accountIdB64 = ui.accountIdB64,
            username = ui.username,
            kind = KeyResetSignOut.Kind.Reset,
            phase = KeyResetSignOut.Phase.Removing,
            keepsRecall = false,
            notice = recallEndLine(reason),
        )
        mutableRecall.value = null
    }

    private fun applyRecallStep(step: RecallStep, basedOn: RecallUi) {
        when (step) {
            is RecallStep.Stay -> mutableRecall.compareAndSet(basedOn, step.ui)
            is RecallStep.End -> endRecall(basedOn, step.reason)
        }
    }

    private suspend fun readRecallStatus(accountIdB64: String): RecallStatusOutcome {
        val record = recallStore.load(accountIdB64) ?: return RecallStatusOutcome.Refused
        return try {
            RecallStatusOutcome.Open(
                authClientFactory().use { it.recallStatus(record.accountId, record.oldAccountSeed) },
            )
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            recallStatusOutcomeOf(cause)
        } finally {
            record.zero()
        }
    }

    /**
     * Ask the server whether the account can be taken back from this device
     * and apply the answer ([recallAfterStatus]). Returns how long to wait
     * before asking again; `null` when the recall is over.
     */
    public suspend fun recallCheck(): Long? {
        val ui = mutableRecall.value ?: return null
        if (ui.working) return RECALL_BUSY_RECHECK_MS
        // A `finish` that was sent and not answered may have landed: a
        // status asked now could read "no anchor" and destroy the record
        // while the answer can still be asked again. Wait for that first.
        pendingRecallFinish.get()?.let { parked ->
            if (parked.accountIdB64 == ui.accountIdB64 &&
                recallFinishReplayable(parked.firstSentAtMs, System.currentTimeMillis())
            ) {
                return RECALL_BUSY_RECHECK_MS
            }
        }
        val outcome = readRecallStatus(ui.accountIdB64)
        // The person may have moved on (the form, a submit) meanwhile.
        val current = mutableRecall.value ?: return null
        if (current.working) return RECALL_BUSY_RECHECK_MS
        applyRecallStep(recallAfterStatus(current, outcome, System.currentTimeMillis()), current)
        return if (mutableRecall.value == null) null else recallRecheckDelayMs(outcome)
    }

    /** "Yes, it was me" / "Go back" / "No, take the account back" / "Back". */
    public fun recallShow(stage: RecallStage) {
        val ui = mutableRecall.value ?: return
        if (ui.working) return
        if (stage == RecallStage.Form && !recallNoEnabled(ui)) return
        mutableRecall.compareAndSet(ui, ui.copy(stage = stage, line = null))
    }

    /** "Delete and sign in": local only, nothing is sent (ADR 1.1). */
    public fun recallConfirmOwn() {
        val ui = mutableRecall.value ?: return
        if (ui.working) return
        endRecall(ui, RecallEnd.ConfirmedOwn)
    }

    /**
     * "Take the account back": prove this device's old account key and the
     * password the account had before the reset, set [newPassword], and
     * from the server's answer onward run the key reset's client order
     * ([landKeyReset]): a new identity, a new phrase shown last.
     *
     * A failure leaves its line on the form ([recallAfterFailure]) or ends
     * the recall; nothing is thrown for the screen to map.
     */
    public suspend fun recallSubmit(
        oldPassword: ByteArray,
        newPassword: ByteArray,
        /** ADR-0075 section 8 / UX 19.7: `Use my recovery phrase instead` -
         *  the 12 words the account had before the reset, in place of the
         *  password. A phrase that does not parse is a wrong proof. */
        oldPhrase: String? = null,
    ) {
        val oldRecoverySeed: ByteArray? = if (oldPhrase == null) {
            null
        } else {
            try {
                RecoveryMnemonic.fromPhrase(oldPhrase).use { it.toSeed() }
            } catch (_: FfiException) {
                mutableRecall.value?.let { ui ->
                    applyRecallStep(
                        recallAfterFailure(ui, RecallFailure.WrongPassword, null, System.currentTimeMillis()),
                        ui,
                    )
                }
                return
            }
        }
        try {
            recallSubmitWith(oldPassword, newPassword, oldRecoverySeed)
        } finally {
            oldRecoverySeed?.fill(0)
        }
    }

    private suspend fun recallSubmitWith(oldPassword: ByteArray, newPassword: ByteArray, oldRecoverySeed: ByteArray?) {
        // After the staged wipe that offered the recall: only a wipe from
        // here on refuses the phrase row the landing writes.
        val wipes = me.lakko.app.account.AccountStoreGate.wipeMark()
        val ui = mutableRecall.value ?: return
        val open = ui.availability as? RecallAvailability.Open ?: return
        if (ui.working) return
        val working = ui.copy(working = true, line = null)
        if (!mutableRecall.compareAndSet(ui, working)) return
        val record = recallStore.load(ui.accountIdB64)
        if (record == null) {
            endRecall(working, RecallEnd.Closed)
            return
        }
        // ADR-0074 T5 item 25 - a `finish` of an earlier press that was sent
        // and never answered is asked again FIRST, with the same bytes: if
        // it landed, the account already has the phrase generated then.
        var phrase: String? = null
        var seed: ByteArray? = null
        var result: Pair<ByteArray, RecallResult>? = null
        val parked = pendingRecallFinish.get()?.takeIf { it.accountIdB64 == ui.accountIdB64 }
        if (parked != null) {
            if (!recallFinishReplayable(parked.firstSentAtMs, System.currentTimeMillis())) {
                pendingRecallFinish.compareAndSet(parked, null)
                parked.seed.fill(0)
                parked.exportKey?.fill(0)
            } else {
                try {
                    val again = authClientFactory().use { it.recallFinishResend(parked.request) }
                    pendingRecallFinish.compareAndSet(parked, null)
                    phrase = parked.phrase
                    seed = parked.seed
                    result = parked.newSignaturePubkey to again.withExportKey(parked.exportKey)
                } catch (cause: Throwable) {
                    if (cause is kotlinx.coroutines.CancellationException) {
                        record.zero()
                        mutableRecall.compareAndSet(working, working.copy(working = false))
                        throw cause
                    }
                    if (recallFinishAnswerLost(cause)) {
                        // Still no answer: the request and its phrase stay.
                        record.zero()
                        applyRecallStep(
                            recallAfterFailure(working, RecallFailure.Offline, null, System.currentTimeMillis()),
                            working,
                        )
                        return
                    }
                    // A real answer: that finish did not land (or its ten
                    // minutes are over). Its phrase names nothing; carry on
                    // with a new attempt from what was typed now.
                    Log.w("lakko-auth", "the unanswered recall finish did not land: ${cause.javaClass.simpleName}")
                    pendingRecallFinish.compareAndSet(parked, null)
                    parked.seed.fill(0)
                    parked.exportKey?.fill(0)
                }
            }
        }
        if (result == null) {
            // A new phrase and identity, as a reset makes them: the old key
            // authorises the recall and does not return.
            val (newPhrase, newSeed) = RecoveryMnemonic.generate().use { mnemonic ->
                mnemonic.phrase() to mnemonic.toSeed()
            }
            var newPubkey: ByteArray? = null
            result = try {
                val newSignaturePubkey = Identity.fromSeed(newSeed).use { it.signaturePublicKey() }
                newPubkey = newSignaturePubkey
                val seedCopy = newSeed.copyOf()
                try {
                    newSignaturePubkey to authClientFactory().use {
                        it.recallAccount(
                            accountId = record.accountId,
                            oldAccountSeed = record.oldAccountSeed,
                            anchorSeq = open.status.anchorSeq,
                            oldPassword = oldPassword,
                            newPassword = newPassword,
                            newSeed = seedCopy,
                            newSignaturePubkey = newSignaturePubkey,
                            // ADR-0099 F3: the NEW key proves itself for this account.
                            identityProof = identityProofFor(seedCopy, record.accountId),
                            deviceId = landingDeviceId(ui.accountIdB64, wipes),
                            oldRecoverySeed = oldRecoverySeed,
                        )
                    }
                } finally {
                    seedCopy.fill(0)
                }
            } catch (cause: Throwable) {
                record.zero()
                val pubkey = newPubkey
                if (cause is RecallFinishUnanswered && pubkey != null) {
                    // Sent, and no answer was read: the account may already
                    // be at the new keys. Keep the request and the phrase
                    // until the answer is in hand (this process only).
                    pendingRecallFinish.getAndSet(
                        PendingRecallFinish(
                            accountIdB64 = ui.accountIdB64,
                            request = cause.request,
                            firstSentAtMs = cause.firstSentAtMs,
                            seed = newSeed,
                            phrase = newPhrase,
                            newSignaturePubkey = pubkey,
                            exportKey = cause.exportKey,
                        ),
                    )?.let {
                        it.seed.fill(0)
                        it.exportKey?.fill(0)
                    }
                    Log.w("lakko-auth", "the recall finish was sent and not answered; it is asked again on the next try")
                    applyRecallStep(
                        recallAfterFailure(working, RecallFailure.Offline, null, System.currentTimeMillis()),
                        working,
                    )
                    return
                }
                newSeed.fill(0)
                if (cause is kotlinx.coroutines.CancellationException) {
                    mutableRecall.compareAndSet(working, working.copy(working = false))
                    throw cause
                }
                val failure = recallFailureOf(cause)
                Log.w("lakko-auth", "taking the account back did not happen: ${failure.javaClass.simpleName}")
                // A wrong password: how many tries are left comes from a
                // fresh status.
                val statusAfter =
                    if (failure == RecallFailure.WrongPassword) readRecallStatus(ui.accountIdB64) else null
                applyRecallStep(recallAfterFailure(working, failure, statusAfter, System.currentTimeMillis()), working)
                return
            }
            phrase = newPhrase
            seed = newSeed
        }
        val (newSignaturePubkey, recalled) = result
        val landedSeed = seed ?: return
        val landedPhrase = phrase ?: return
        // ADR-0101: a recall takes the account back from the key this device
        // held: that key is the previous one, known without asking anyone.
        val recallPreviousKeyB64 = previousKeyOfSeed(record.oldAccountSeed)
        val oldKeysLockRoot = record.ownedKeysLockRoot?.copyOf()
        // `finish` answered: the account is this device's again and the
        // record has done its work.
        record.zero()
        recallStore.delete(ui.accountIdB64)
        // ADR-0075 - the staged wipe dropped this device's phrase-saved
        // flag; the anchor's phrase arm says whether the account had a
        // saved phrase, and so whether the new words are shown.
        // The recall answered: the account's stores are written again (the
        // staged wipe sealed them).
        openStoresFor(ui.accountIdB64)
        protectionStore.setPhraseSaved(ui.accountIdB64, open.status.phraseArm)
        // ADR-0101 section 10: the new password, typed now, makes the
        // account's password seal once the new keys are published (the
        // announcement after the publish).
        recalled.exportKey?.takeIf { it.size == ExportKeyStore.EXPORT_KEY_LENGTH }?.let { exportKey ->
            try {
                SignInKeyWrites.ifNotWiped(wipes, ui.accountIdB64) {
                    ExportKeyStore.putExportKey(applicationContext, ui.accountIdB64, exportKey, producedNow = true)
                }
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "the export key was not kept after the recall: ${cause.javaClass.simpleName}")
            } finally {
                exportKey.fill(0)
            }
        }
        // ADR-0101 section 7 item 8: the owned channels come back through
        // the OLD keys lock, which only the old seed names; the channel pass
        // opens it (retried until it answers).
        oldKeysLockRoot?.let { root ->
            try {
                me.lakko.app.channels.OwnedChannelsSecretStore.onDevice(applicationContext)
                    .keepRetakeRoot(ui.accountIdB64, root)
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "the owned-channels retake was not recorded: ${cause.javaClass.simpleName}")
            } finally {
                root.fill(0)
            }
        }
        val nowMs = System.currentTimeMillis()
        freshAuth.put(ui.accountIdB64, recalled.freshGrant, recalled.freshGrantExpiresAtMs, nowMs)
        sessionLandingKind = SessionLanding.Password
        mutableRecallDone.value = true
        try {
            landKeyReset(
                accountIdB64 = ui.accountIdB64,
                accountIdBytes = base64Decode(ui.accountIdB64),
                username = ui.username,
                seed = landedSeed,
                phrase = landedPhrase,
                newSignaturePubkey = newSignaturePubkey,
                reset = recalled.reset,
                context = "recall",
                wipes = wipes,
                landHere = deviceFreeFor(ui.accountIdB64),
                previousKeyB64 = recallPreviousKeyB64,
            )
        } finally {
            mutableRecall.value = null
        }
    }

    /** The signed-out screen's one button: to the sign-in screen. */
    public fun dismissKeyResetSignOut() {
        val signOut = mutableKeyResetSignOut.value ?: return
        if (signOut.phase != KeyResetSignOut.Phase.Removed) return
        mutableKeyResetSignOut.value = null
    }

    /**
     * Fetch, gate and apply the account backup on a route that holds the
     * recovery phrase: [recover] (the restore screen) and
     * [provideRecoveryPhrase] (the phrase prompt after a sign-in on a device
     * with no cached seed). Both run THE one function,
     * [me.lakko.app.backup.restoreBackupAndApply]; this only supplies its
     * ports.
     *
     * Applied: contacts (merged, never dropped), the ADR-0058 synced state
     * (merged) and the ids of the conversations the backup named. The backup
     * carries no MLS state and nothing here loads any (2026-10-02).
     *
     * Never throws and never fails the sign-in around it: no backup (404) is
     * an ordinary outcome. The "restore is pending" flag is set before the
     * fetch (so before the session lands) and cleared only by a definitive
     * answer; a failed fetch or a process killed mid-restore leaves it for
     * [retryPendingBackupRestoreInBackground] at the next landing.
     * A stale head asks on the window-hosted dialog
     * ([staleOverridePrompt]), which floats over either route's screen.
     */
    private suspend fun restoreBackupOnPhraseRoute(
        route: String,
        sessionToken: String,
        accountId: ByteArray,
        accountIdB64: String,
        phrase: String,
    ): me.lakko.app.backup.BackupRestoreOutcome {
        val phraseBytes = phrase.toByteArray(Charsets.UTF_8)
        return try {
            me.lakko.app.backup.restoreBackupAndApply(
                route = route,
                ports = backupRestorePorts(sessionToken, accountId, accountIdB64, phraseBytes),
                confirmStaleOverride = { reason -> awaitStaleOverride(reason) },
            )
        } finally {
            phraseBytes.fill(0)
        }
    }

    /**
     * A backup restore still pending from an earlier landing, tried once per
     * session landing that did not itself run the restore (cold-start
     * restore, any sign-in). Fire-and-forget: the landing never waits for it.
     * The flag clears only on a definitive answer; a fetch that fails again
     * stays pending for the landing after. Needs the phrase this device
     * cached on the phrase route; with no cached phrase the backup can never
     * be opened here, which is definitive, and the flag is dropped.
     */
    private fun retryPendingBackupRestoreInBackground(secrets: IdentitySecrets) {
        val accountIdB64 = base64Encode(secrets.accountId)
        val pending = try {
            me.lakko.app.backup.BackupRestoreStore.retryPending(applicationContext, accountIdB64)
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "backup restore pending flag not readable", cause)
            false
        }
        if (!pending) return
        val accountId = secrets.accountId.copyOf()
        val sessionToken = secrets.sessionToken
        pushScope.launchBound(accountBinding) {
            val phraseBytes = try {
                me.lakko.app.backup.PhraseStore.getPhrase(applicationContext, accountIdB64)
            } catch (cause: Throwable) {
                // Unreadable is not absent: stay pending for the next landing.
                Log.w("lakko-auth", "backup restore (retry): phrase cache not readable", cause)
                return@launchBound
            }
            if (phraseBytes == null) {
                // Definitive: this device can never open the backup.
                Log.w("lakko-auth", "backup restore (retry): no cached phrase, restore no longer pending")
                me.lakko.app.backup.BackupRestoreStore.setRetryPending(applicationContext, accountIdB64, false)
                return@launchBound
            }
            try {
                me.lakko.app.backup.retryPendingBackupRestore(
                    backupRestorePorts(sessionToken, accountId, accountIdB64, phraseBytes),
                )
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "backup restore (retry) failed", cause)
            } finally {
                phraseBytes.fill(0)
            }
        }
    }

    /** Runs when a restore gave this account its name or photo back while
     *  its session is up: installed by the app shell, which republishes. */
    @Volatile
    public var onOwnProfileRestored: (() -> Unit)? = null

    /** The account whose restored profile waits for its session to land. */
    private val restoredProfileOwed = AtomicReference<String?>(null)

    private fun ownProfileRestored(accountIdB64: String) {
        if (secretsAreFor(accountIdB64)) {
            onOwnProfileRestored?.invoke()
        } else {
            restoredProfileOwed.set(accountIdB64)
        }
        // The restored profile may name the account (`UsernamePrompt.kt`).
        scheduleUsernamePrompt()
    }

    /** Whether a restore that ran before this session landed changed the own
     *  profile, so the session republishes it. Answers once. */
    public fun takeRestoredProfileOwed(accountIdB64: String): Boolean =
        restoredProfileOwed.compareAndSet(accountIdB64, null)

    /** The production [me.lakko.app.backup.BackupRestorePorts] for one account.
     *  The caller owns (and wipes) [phraseBytes]. */
    private fun backupRestorePorts(
        sessionToken: String,
        accountId: ByteArray,
        accountIdB64: String,
        phraseBytes: ByteArray,
    ): me.lakko.app.backup.BackupRestorePorts = object : me.lakko.app.backup.BackupRestorePorts {
        override suspend fun fetch(
            confirmStaleOverride: suspend (me.lakko.app.backup.RestoreReason) -> Boolean,
        ): me.lakko.app.backup.GatedRestoreOutcome {
            val client = me.lakko.app.backup.BackupClient()
            try {
                client.setSessionToken(sessionToken)
                // ADR-0037 section 6 (G-11): the rollback gate. A HARD refusal
                // alarms and applies nothing; a STALE head asks (never a
                // silent accept, invariant #4); a clean proceed / fail-open
                // opens the envelope and advances the monotone floor.
                val gate = me.lakko.app.backup.RestoreGateContext(
                    accountId = accountId,
                    accountIdB64 = accountIdB64,
                    confirmStaleOverride = confirmStaleOverride,
                )
                return client.restore(applicationContext, phraseBytes, gate)
            } finally {
                client.close()
            }
        }

        override fun storeOwnPredecessors(
            predecessors: List<uniffi.lakko_ffi_uniffi.BackupOwnPredecessor>,
        ): me.lakko.app.backup.OwnPredecessorsStored? =
            // Where a kept device holds them, through the same function the
            // pairing state bundle runs.
            me.lakko.app.devices.StateBundle.storeOwnPredecessorSeeds(
                context = applicationContext,
                accountIdB64 = accountIdB64,
                seeds = predecessors.map {
                    me.lakko.app.devices.StateBundle.OwnPredecessorSeed(it.seed, it.adoptedAtMs.toLong())
                },
            )?.let { me.lakko.app.backup.OwnPredecessorsStored(it.conversationKeyChanged) }

        override suspend fun rebindConversationKey() {
            // A chat layer already loaded (the retry at a later landing) is
            // rebuilt under the oldest key and its KeyPackage published again.
            // On a phrase route nothing is loaded yet: the session bootstrap
            // reads the store itself.
            me.lakko.app.devices.StateBundle.conversationKeySink?.invoke(accountIdB64)
        }

        override fun mergeContacts(
            contacts: List<uniffi.lakko_ffi_uniffi.BackupContactRecord>,
            createdAtMs: ULong,
        ): Int {
            // Contact-in-backup restore (ADR-0021). The backup does not carry
            // the inbox metadata, so each contact is rebuilt around sentinels
            // (see `reconstructRestoredContacts`). A contact already here - by
            // signature key - is kept as it is.
            val incoming = me.lakko.app.contacts.reconstructRestoredContacts(
                existing = emptyList(),
                restored = contacts,
                createdAtMs = createdAtMs,
            )
            // Through the live list when the contacts repository is bound to
            // this account (the retry runs under a live session; a store-only
            // write would be overwritten by its next persist), else into the
            // RESTORED account's store, whatever session is bound.
            me.lakko.app.devices.StateBundle.contactsSink?.invoke(accountIdB64, incoming)?.let { return it }
            val existing =
                me.lakko.app.contacts.AcceptedContactsStore.load(applicationContext, accountIdB64)
            val fresh = me.lakko.app.contacts.reconstructRestoredContacts(existing, contacts, createdAtMs)
            if (fresh.isNotEmpty()) {
                me.lakko.app.contacts.AcceptedContactsStore.save(
                    applicationContext,
                    accountIdB64,
                    existing + fresh,
                )
            }
            return fresh.size
        }

        override fun mergeSyncedState(bytes: ByteArray) {
            // ADR-0058 section 5.2 — the folded synced state (folders, pins,
            // mutes, archive, read cursors, drafts, order), merged into the
            // store the sync runtime seeds from (or into the live runtime), so
            // a restore with no other device alive still gets them back.
            me.lakko.app.devices.sync.DeviceGroupSyncRepository.seedFromBackup(
                context = applicationContext,
                accountIdB64 = accountIdB64,
                bytes = bytes,
            )
            // The own-username register may name the account (`UsernamePrompt.kt`).
            scheduleUsernamePrompt()
        }

        override fun rememberRestoredGroups(groupIdsHex: List<String>) {
            // Names only. NOT the chat layer's known-groups set: that one
            // lists groups this device holds MLS state for, and the backup
            // brought none.
            me.lakko.app.backup.BackupRestoreStore.addRestoredGroups(
                context = applicationContext,
                accountIdB64 = accountIdB64,
                namedIdsHex = groupIdsHex,
                heldIdsHex = me.lakko.app.chat.KnownGroupsStore(applicationContext).load(accountIdB64),
            )
        }

        override fun applyOwnProfile(envelope: ByteArray) {
            val incoming = uniffi.lakko_ffi_uniffi.decodeProfileEnvelope(envelope)
            val adopted = me.lakko.app.profile.OwnProfileStore.update(applicationContext, accountId) { held ->
                me.lakko.app.profile.adoptOwnProfileFromBackup(held, incoming, accountId)
            }
            if (adopted) ownProfileRestored(accountIdB64)
        }

        override fun applyVisibility(envelope: ByteArray) {
            uniffi.lakko_ffi_uniffi.decodeVisibilityEnvelope(envelope)
            me.lakko.app.reach.ReachManager.get(applicationContext).adoptFromBackup(accountIdB64, envelope)
        }

        override fun noteEveryoneUnknown() {
            me.lakko.app.reach.ReachManager.get(applicationContext).noteRestoredFromBackup(accountIdB64)
        }

        override fun applyReceivedProfiles(
            entries: List<uniffi.lakko_ffi_uniffi.BackupReceivedProfile>,
        ): Int = me.lakko.app.backup.restoreReceivedProfilesOnDevice(applicationContext, accountIdB64, entries)

        override fun markRestored(knewConversations: Boolean) {
            me.lakko.app.backup.BackupRestoreStore.markRestoredChats(
                applicationContext,
                accountIdB64,
                knewConversations,
            )
        }

        override fun markBackupDirty() {
            me.lakko.app.backup.AutoBackupStore.markDirty(
                applicationContext,
                accountIdB64,
                System.currentTimeMillis(),
            )
        }

        override fun setRetryPending(pending: Boolean) {
            me.lakko.app.backup.BackupRestoreStore.setRetryPending(applicationContext, accountIdB64, pending)
        }

        override fun retryPending(): Boolean =
            me.lakko.app.backup.BackupRestoreStore.retryPending(applicationContext, accountIdB64)

        override fun raiseRollbackAlert(reason: me.lakko.app.backup.RestoreReason) {
            mutableRollbackAlert.value = BackupRollbackAlert(reason)
        }

        override fun log(message: String, cause: Throwable?) {
            if (cause == null) Log.i("lakko-auth", message) else Log.w("lakko-auth", message, cause)
        }
    }

    /**
     * A route that ends with NEW keys on this device (a key reset, a recall,
     * an adopted rotation) or with keys that came without the phrase route's
     * own baseline: the account's backup is due. The automatic backup of the
     * landed session uploads it (contacts, the synced state, the
     * conversations' ids; no MLS state). Best-effort.
     */
    private fun markBackupDueBestEffort(accountIdB64: String, context: String) {
        try {
            me.lakko.app.backup.AutoBackupStore.markDirty(
                applicationContext,
                accountIdB64,
                System.currentTimeMillis(),
            )
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "backup not marked due ($context)", cause)
        }
    }

    /**
     * Phase 2a1c — post a baseline backup envelope. Called from [signup]
     * and [recover] right after the state flip (the landing itself already
     * stored the phrase, [DevicePhrase]). Best-effort end-to-end; every step logs
     * and continues on failure so a transient transport hiccup
     * does not block the user from landing in a working session.
     *
     * The envelope carries the account's contacts, [syncedState] and the
     * ids of its conversations - the groups this device holds plus the ones
     * a restored backup named that it has not joined yet - and no MLS state.
     *
     * Synchronous in the suspend context — the caller is
     * already on the IO dispatcher.
     */
    private suspend fun bootstrapBackupBestEffort(
        accountId: ByteArray,
        accountIdB64: String,
        exportKey: ByteArray,
        sessionToken: String,
        phrase: String,
        context: String,
        syncedState: ByteArray? = null,
    ) {
        val phraseBytes = phrase.toByteArray(Charsets.UTF_8)
        val backupClient = me.lakko.app.backup.BackupClient()
        try {
            backupClient.setSessionToken(sessionToken)
            // ADR-0017: sign the backup with the phrase-derived
            // AccountIdentity ed25519 seed (stable across password
            // changes), matching web/iOS — NOT the password exportKey.
            // bootstrapBackupBestEffort already holds the phrase, so derive
            // the identity seed here rather than threading a new param.
            val accountIdentitySeed =
                RecoveryMnemonic.fromPhrase(phrase).use { it.toSeed() }
            val seed = try {
                me.lakko.app.backup.ed25519SeedFromIdentitySeed(accountIdentitySeed)
            } catch (cause: Throwable) {
                accountIdentitySeed.fill(0)
                Log.w("lakko-auth", "backup seed-derive ($context) failed", cause)
                return
            }
            accountIdentitySeed.fill(0)
            // Contact-in-backup (ADR-0021): include the accepted contacts so a
            // restore on a fresh device rebuilds the list + resolves group-call
            // roster names. The native AcceptedContact carries no X25519 pubkey,
            // so zero-fill it (matches web's legacy-contact handling); the
            // backup carries ed25519 + display name + the 16-byte account_id.
            // displayName stays null/"" when unset so a restore does not promote
            // the fingerprint fallback into a "chosen" name.
            val contactRecords =
                me.lakko.app.contacts.AcceptedContactsStore.load(applicationContext, accountIdB64).map { c ->
                    uniffi.lakko_ffi_uniffi.BackupContactRecord(
                        ed25519Pubkey = c.request.fromPubkey,
                        x25519Pubkey = ByteArray(32),
                        displayName = c.displayName ?: "",
                        accountId = c.request.fromAccountId,
                    )
                }
            try {
                // ADR-0074 section 3.7: every backup carries them.
                val predecessors = backupOwnPredecessors(accountIdB64)
                try {
                    backupClient.uploadNow(
                        accountId = accountId,
                        ed25519Seed = seed,
                        phraseBytes = phraseBytes,
                        contacts = contactRecords,
                        // ADR-0037 (G-11): mint the auth-signed head + persist the
                        // monotonic version floor under the Keystore-backed store.
                        context = applicationContext,
                        accountIdB64 = accountIdB64,
                        // A backup always lists the conversations: what this
                        // device holds, plus what a restored backup named.
                        knownGroupIdsHex = knownGroupIdsForBackup(accountIdB64),
                        syncedState = syncedState,
                        ownPredecessors = predecessors,
                        personal = me.lakko.app.backup.BackupPersonal.of(applicationContext, accountIdB64),
                    )
                } finally {
                    predecessors.forEach { it.seed.fill(0) }
                }
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "backup baseline upload ($context) failed", cause)
            } finally {
                seed.fill(0)
            }
        } finally {
            backupClient.close()
            phraseBytes.fill(0)
        }
    }

    /** The conversation ids a baseline upload carries. The chat layer may not
     *  be bootstrapped yet, so the held groups come from its persisted set. */
    private fun knownGroupIdsForBackup(accountIdB64: String): List<String> =
        try {
            me.lakko.app.backup.BackupRestoreStore.backupGroupIds(
                applicationContext,
                accountIdB64,
                me.lakko.app.chat.KnownGroupsStore(applicationContext).load(accountIdB64),
            )
        } catch (cause: Throwable) {
            Log.w("lakko-auth", "backup known groups not readable", cause)
            emptyList()
        }

    /**
     * After a recover: re-publish the bundle from the UNCHANGED phrase seed
     * (ADR-0017: a recover rotates the password, never the identity), read
     * before write ([IdentityPublication.REPUBLISH]): a directory serving
     * other keys at a higher generation means the account was reset on
     * another device and THIS phrase is the old one - the signed-out screen,
     * never an upload. Best-effort: the session is already live. The
     * KeyPackage is NOT published from the short-lived handle; the chat
     * bootstrap after a recover does that.
     */
    private suspend fun republishBundleAfterRecover(
        accountIdB64: String,
        accountId: ByteArray,
        accountIdentitySeed: ByteArray,
    ) {
        if (owedStore.isPublishOwed(accountIdB64)) return
        val outcome = try {
            publishIdentityFor(
                landing = IdentityLanding.RECOVER,
                accountIdB64 = accountIdB64,
                accountId = accountId,
                accountIdentitySeed = accountIdentitySeed,
            )
        } catch (cause: Throwable) {
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            Log.w("lakko-auth", "post-recover identity bundle publish failed", cause)
            return
        }
        if (outcome is IdentityPublicationResult.Uploaded) {
            Log.i(
                "lakko-auth",
                "post-recover: re-published identity bundle for " +
                    "$accountIdB64 WITHOUT a supersession proof " +
                    "(ADR-0017 — phrase-seeded identity unchanged)",
            )
        }
    }

    /** 1.20d — Fire ``PushSubscriber.subscribe`` on the
     *  application-scoped [pushScope] (not the suspend caller's
     *  scope, so cancellation of the auth flow doesn't strand
     *  the subscribe in flight). Errors are logged inside the
     *  subscriber + here, never thrown past the auth flow —
     *  push failure must not block sign-in. */
    private fun subscribePushBestEffort(context: String) {
        // ADR-0042, amended 2026-09-30 — push is set up FOR the account signed
        // in right now, and the wake binding names it. Read here,
        // synchronously, so the account cannot change under the launch.
        val accountIdB64 = signedInAccountIdB64() ?: run {
            Log.w("lakko-auth", "push subscribe ($context) skipped: no signed-in account")
            return
        }
        pushScope.launchBound(accountBinding) {
            try {
                PushSubscriber(applicationContext).subscribe(
                    accountIdB64 = accountIdB64,
                    stillSignedIn = { signedInAccountIdB64() == accountIdB64 },
                )
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "push subscribe ($context) failed", cause)
            }
        }
    }

    /** The account of the current session, whichever post-ACCESS state it
     *  is in, or `null` when signed out. */
    private fun signedInAccountIdB64(): String? =
        when (val state = mutableState.value) {
            is AuthState.Session -> state.account.accountIdB64
            is AuthState.NeedsRecoveryPhrase -> state.account.accountIdB64
            is AuthState.NeedsEarlierKeys -> state.account.accountIdB64
            is AuthState.SaveFreshPhrase -> state.account.accountIdB64
            AuthState.Loading, is AuthState.Anon -> null
        }

    /** 1.20d — Mirror of [subscribePushBestEffort] for the
     *  unregister path. */
    private fun unsubscribePushBestEffort(
        context: String,
        session: me.lakko.app.anon.AnonSession?,
        accountIdB64: String?,
    ) {
        pushScope.launch {
            try {
                PushSubscriber(applicationContext).unsubscribe(accountIdB64, session)
            } catch (cause: Throwable) {
                Log.w("lakko-auth", "push unsubscribe ($context) failed", cause)
            }
        }
    }

    /** Wipe the stashed export key bytes + drop the flow value.
     *  Called from [logout] / [forgetDevice]. The `.fill(0)` is
     *  best-effort: the buffer may still live elsewhere in heap
     *  if callers cloned it, but our local copy goes away
     *  promptly. */
    /** The anonymous-token session of the signed-in account, or `null`. */
    private fun currentAnonSession(): me.lakko.app.anon.AnonSession? =
        identitySecrets.value?.let {
            me.lakko.app.anon.AnonSession(
                accountKey = base64Encode(it.accountId),
                bearer = it.sessionToken,
            )
        }

    private fun clearIdentitySecrets() {
        // Before anything is wiped: flows and background work of the account
        // being left stand down from here on. Unconditional: a sign-out ends
        // the binding whatever this repository believed was bound.
        synchronized(boundAccountLock) { boundAccountIdB64 = null }
        accountBinding.advance()
        mutableIdentitySecrets.value?.let { secrets ->
            // ADR-0017: the AccountIdentity (phrase) seed is the
            // highest-sensitivity in-memory secret, wiped with the export
            // key. Through [SessionSecretWipe], so work still in flight for
            // this session reads the seed whole or is told the session ended,
            // never zeroes. The account id is not a secret and is left as it
            // is: that work goes on naming the account it was started for.
            SessionSecretWipe.wipe(secrets.exportKey, secrets.accountIdentitySeed)
        }
        mutableIdentitySecrets.value = null
        // ADR-0075 - what was read for the departing session goes with it.
        mutableRecoveryEmail.value = null
        mutableRecoveryAddress.value = null
        loginHandleRebinder.forgetConfirmed()
        mutableAccountNotices.value = emptyList()
        mutableProtectStepOwed.value = false
        // No session, no contact list: an account-less read is empty and an
        // account-less write is refused until the next landing binds again.
        me.lakko.app.contacts.AcceptedContactsStore.unbind()
    }

    /** Drop the parked post-ACCESS context alone, wiping its export key. */
    private fun clearParkedRecovery() {
        // The account id is not a secret, and flows still in flight read it
        // from this object: it is left as it is (see [clearIdentitySecrets]).
        pendingRecovery.getAndSet(null)?.exportKey?.fill(0)
    }

    /** ADR-0017 — drop any parked fresh-device fail-safe context,
     *  wiping the export-key copy it retained. Called from
     *  [logout] / [forgetDevice] so a backed-out NeedsRecoveryPhrase
     *  user leaves no secret material behind. */
    private fun clearPendingRecovery() {
        clearParkedRecovery()
        clearParkedEarlierKeys()
        pendingFreshPhrase.getAndSet(null)?.let { it.seed.fill(0) }
        // The fresh-auth proof belongs to the sign-in that is ending.
        freshAuth.clear()
        sessionLandingKind = SessionLanding.Other
        wordsCheckedAtMs.clear()
        // What only makes sense inside the sign-in that is ending. The owed
        // markers stay on disk for a logout (the phrase is shown again at the
        // next session); Forget device removes them with the account's data.
        mutableSignupPhrase.value = null
        mutableRestoreNotice.value = null
        mutableNewPasswordOwed.value = false
        mutablePublishOwedReason.value = null
        mutableResetThisSession.value = false
    }
}

// =============================================================================
// State types
// =============================================================================

/** Discriminated union for the auth state — drives the UI router. */
public sealed interface AuthState {
    /** Initial state before [AuthRepository] finishes rehydrating
     *  from disk. Practically invisible because rehydration is
     *  synchronous, but kept for symmetry with the web side. */
    public data object Loading : AuthState

    /** No on-device session. Optionally carries the cached username
     *  so the Login form (1.15d5) can pre-fill it. */
    public data class Anon(val cachedUsername: String? = null) : AuthState

    /** Active session. */
    public data class Session(val account: SessionAccount) : AuthState

    /** ADR-0017 fresh-device fail-safe. The user authenticated
     *  successfully (password, passkey, authenticator code) but this device has
     *  NO cached AccountIdentity (phrase) seed, so we cannot rebuild
     *  the canonical identity. We MUST NOT derive it from the export
     *  key (wrong identity now) nor silently mint a fresh one (breaks
     *  every contact's pin). The UI renders the restore prompt (another
     *  device, a passkey that carries keys, the phrase, or a new identity);
     *  [AuthRepository.provideRecoveryPhrase] and its siblings complete the
     *  session. */
    public data class NeedsRecoveryPhrase(val account: SessionAccount) : AuthState

    /** G-56 (ADR-0074, "Joining after a rotation"; UX section 8a). Signed in,
     *  holding the account's current keys, but not the EARLIER keys its chats
     *  use: nothing is bound, published or joined, the app shell does not
     *  start. The device looks for them by itself
     *  ([AuthRepository.lookForEarlierKeysNow]); "Another device" brings them;
     *  "I have none of these" is the ADR-0073 reset. */
    public data class NeedsEarlierKeys(val account: SessionAccount) : AuthState

    /** ADR-0073 "Reset account keys" (the ADR-0017 lost-everything
     *  fallback). The user recovered ACCESS via an ADR-0018 factor but has
     *  NO recovery phrase and NO other device, and reset the account keys:
     *  the server step is done, the new phrase is minted, and the new
     *  identity is published with the auth attestation (or its publish is
     *  still owed, [AuthRepository.freshPublishOwed]); the UI must show the
     *  phrase for the user to save before the session lands.
     *  [AuthRepository.confirmFreshPhraseSaved] finishes it. Also the guest
     *  signup's phrase step (ADR-0032). */
    public data class SaveFreshPhrase(val account: SessionAccount) : AuthState
}

/**
 * ADR-0037 §6 (G-11) — the pending stale-backup-head override request. Surfaced
 * on [AuthRepository.staleOverridePrompt] while a restore is blocked awaiting the
 * user's decision; resolved via [AuthRepository.resolveStaleOverride].
 */
public data class StaleOverridePrompt(
    /** Why the head was flagged stale; the dialog shows its catalog phrase. */
    val reason: me.lakko.app.backup.RestoreReason,
)

/**
 * ADR-0037 §6 (G-11) — a security alarm raised when a restore was HARD-refused
 * by the rollback gate (an unambiguous tamper / corruption of the served backup
 * head). Surfaced on [AuthRepository.rollbackAlert] as a dismissible banner; no
 * backup was applied.
 */
public data class BackupRollbackAlert(
    /** Why the head was rejected; the banner shows its catalog phrase. */
    val reason: me.lakko.app.backup.RestoreReason,
)

/** Why the restore prompt opened after a passkey sign-in (its optional
 *  first line). */
public enum class RestoreNotice {
    /** The passkey signed in and carries no keys (no PRF output, or nothing
     *  stored for it). */
    PasskeyNoKeys,

    /** Keys are stored for the passkey but did not open, or the phrase they
     *  gave is not the account's. Nothing was changed. */
    PasskeyUnusable,
}

internal fun restoreNoticeOf(outcome: PasskeyKeysOutcome): RestoreNotice? = when (outcome) {
    PasskeyKeysOutcome.Restored -> null
    PasskeyKeysOutcome.NoKeys -> RestoreNotice.PasskeyNoKeys
    PasskeyKeysOutcome.Unusable -> RestoreNotice.PasskeyUnusable
}

/** The account "Three words from your phrase" signs in on this device. */
public class ThreeWordsAccount(
    public val accountIdB64: String,
    public val username: String,
)

/** The person dismissed the passkey sheet. Not an error: the form goes back
 *  to idle. */
public class PasskeyCancelled : Exception("passkey sheet dismissed")

/** The sentence for a passkey ceremony that failed (not a dismissal). */
internal fun passkeyFailureText(cause: Throwable): me.lakko.app.l10n.UiText = when {
    cause is WebauthnHttpError && cause.status == HTTP_SERVICE_UNAVAILABLE ->
        me.lakko.app.l10n.UiText("auth.passkey.error.server_disabled")
    cause is WebauthnHttpError && cause.status == HTTP_NOT_FOUND ->
        me.lakko.app.l10n.UiText("auth.passkey.error.not_registered")
    cause is WebauthnHttpError ->
        me.lakko.app.l10n.UiText("auth.passkey.error.failed_status", texts = mapOf("status" to cause.status.toString()))
    cause is java.io.IOException -> me.lakko.app.l10n.UiText("auth.passkey.error.network")
    cause is androidx.credentials.exceptions.NoCredentialException ->
        me.lakko.app.l10n.UiText("auth.passkey.error.not_registered")
    cause is androidx.credentials.exceptions.GetCredentialProviderConfigurationException ||
        cause is androidx.credentials.exceptions.GetCredentialUnsupportedException ->
        me.lakko.app.l10n.UiText("recovery.passkey.unsupported")
    else -> me.lakko.app.l10n.UiText("auth.passkey.error.generic")
}

private const val HTTP_UNAUTHORIZED: Int = 401

/** The kept-device notice of UX 18.3, per account (a flag, no secret). */
private const val ROTATION_NOTICE_PREFS: String = "lakko-key-rotation-notice"
private const val ROTATION_NOTICE_PREFIX: String = "notice-v1:"

/** The waits between tries of an upgrade that had no usable answer
 *  (chosen, not measured). */
private const val SUPERSESSION_RETRY_FIRST_MS: Long = 5_000L
private const val SUPERSESSION_RETRY_MAX_MS: Long = 60_000L

/** How long a superseded device waits for its DeviceGroup journal to be
 *  read to the head (chosen: longer than one long poll). */
private const val JOURNAL_HEAD_WAIT_MS: Long = 40_000L
private const val HTTP_NOT_FOUND: Int = 404
private const val HTTP_SERVICE_UNAVAILABLE: Int = 503
private const val ACCOUNT_ID_LENGTH: Int = 16

/** How many pages of account notices one landing reads at most. */
private const val NOTICE_MAX_PAGES: Int = 5

/** Account record exposed to the UI when a session is active.
 *  Mirror of `apps/web`'s `SessionAccount`. */
public data class SessionAccount(
    /** Base64 of the raw 16-byte UUIDv7. The canonical id we send
     *  to the server on every subsequent request. */
    val accountIdB64: String,
    /** Human-visible handle. Local-only until 1.15e. */
    val username: String,
)

/**
 * Identity secrets held in memory for the current session.
 *
 * Mirror of `apps/web/src/auth/AuthContext.tsx::IdentitySecrets`.
 * Populated whenever the user has just authenticated (signup,
 * login, recover) — those flows have the OPAQUE export key in
 * scope. Empty after a session restore from disk: the export
 * key is not persisted, so the secrets cannot be re-derived
 * without a password.
 *
 * Consumers that need to sign on behalf of the user
 * (`ContactsClient.sendContactRequest`, MLS commits) MUST check
 * `AuthRepository.identitySecrets.value` and surface a "please
 * re-enter your password" prompt when it's `null`.
 *
 * The bytes themselves are held — not a UniFFI `Identity`
 * instance — because:
 *   * they're small and clone-friendly;
 *   * a UniFFI handle carries lifetime baggage (the Rust-side
 *     Arc) and an explicit `.close()` requirement;
 *   * downstream callers reconstruct an `Identity` on demand
 *     via `Identity.fromSeed(accountIdentitySeed)` (ADR-0017 —
 *     was `exportKey` pre-ADR-0017) — each reconstruction is
 *     sub-millisecond (HKDF + Ed25519 + X25519 derivation).
 */
public data class IdentitySecrets(
    /** Raw 16-byte UUIDv7. */
    val accountId: ByteArray,
    /** OPAQUE password export key (64 bytes for `LakkoCipherSuite`).
     *  ADR-0017: NO LONGER the seed for the canonical
     *  AccountIdentity — it is retained only as an auth factor and
     *  as the device-root-key seed (`deriveDeviceRootKey`). */
    val exportKey: ByteArray,
    /** ADR-0017: the BIP39 recovery-phrase seed
     *  (`RecoveryMnemonic.toSeed()`, 64 bytes). This is the seed for
     *  the canonical AccountIdentity (`Identity.fromSeed`) — stable
     *  across password changes and recovery, so the pubkey contacts
     *  pin never churns on a routine recover. Every `fromSeed` site
     *  that builds the canonical identity reads THIS, not
     *  `exportKey`. */
    val accountIdentitySeed: ByteArray,
    /** ADR-0073: the session pair issued at the landing (the access token
     *  every client captures as its bearer - the transport substitutes the
     *  provider's current one -, the refresh credential and the key
     *  generation). The provider's refresh updates it in place. */
    val session: SessionPair,
) {
    /** The access token of [session]. Threaded into `DiscoveryClient` and
     *  the others so every protected write carries the `Authorization:
     *  Bearer <token>` header; the transport refreshes it on the wire. */
    val sessionToken: String get() = session.accessToken

    /** The access token's expiry as a unix-millisecond timestamp. */
    val sessionExpiresAtMs: Long get() = session.accessExpiresAtMs

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IdentitySecrets) return false
        return accountId.contentEquals(other.accountId) &&
            exportKey.contentEquals(other.exportKey) &&
            accountIdentitySeed.contentEquals(other.accountIdentitySeed) &&
            session == other.session
    }

    override fun hashCode(): Int {
        var h = accountId.contentHashCode()
        h = 31 * h + exportKey.contentHashCode()
        h = 31 * h + accountIdentitySeed.contentHashCode()
        h = 31 * h + session.hashCode()
        return h
    }
}

/**
 * ADR-0073 section 3.5 / 4.2 — the signed-out screen's state: this device's
 * keys are not the account's keys any more. Shown by the app root instead
 * of the app, in every auth state, until its one button is tapped.
 */
public data class KeyResetSignOut(
    val accountIdB64: String,
    /** The account's `@name` for the copy, or empty for a guest. */
    val username: String,
    val kind: Kind,
    val phase: Phase,
    /** ADR-0074 section 1.1 - the wipe keeps the recall record and the
     *  screen that follows is "Was it you?" ([supersededWipeFor]). Only ever
     *  `true` for [Kind.Reset] on a device that holds the account's keys. */
    val keepsRecall: Boolean = false,
    /** A line the screen carries once the wipe is done: why the account can
     *  no longer be taken back ([recallEndLine]). */
    val notice: me.lakko.app.l10n.UiText? = null,
) {
    public enum class Kind {
        /** The account's keys were reset on another device (a known reset:
         *  the wipe runs by itself). */
        Reset,

        /** The directory serves other keys at the same generation (an
         *  anomaly: the wipe runs on the tap). */
        Mismatch,

        /** ADR-0074: another device of the account removed this one (the
         *  wipe runs by itself; nothing is kept to take the account back
         *  with, since a removal changes no keys). */
        Removed,
    }

    public enum class Phase {
        /** The wipe is running ("Removing..."). */
        Removing,

        /** The wipe is done: the one button is "Sign in". */
        Removed,

        /** [Kind.Mismatch]: the one button is "Sign out", which runs the
         *  wipe. */
        AwaitingTap,
    }
}

/**
 * The phase a sign-out screen opens in: a known reset and a removal by
 * another device (ADR-0074) delete everything BY THEMSELVES; only the
 * same-generation mismatch waits for the person's tap.
 */
public fun signOutPhaseFor(kind: KeyResetSignOut.Kind): KeyResetSignOut.Phase = when (kind) {
    KeyResetSignOut.Kind.Reset, KeyResetSignOut.Kind.Removed -> KeyResetSignOut.Phase.Removing
    KeyResetSignOut.Kind.Mismatch -> KeyResetSignOut.Phase.AwaitingTap
}

/**
 * The screen a refused session leads to (ADR-0074 section 2.3, UX 18.7):
 * three answers, three screens, three deletions. `null` = no full-screen
 * state: the sign-in screen with nothing wiped (a logout at the server, an
 * expired refresh credential), or one refresh and one retry.
 */
public fun signOutKindFor(refusal: SessionRefusal): KeyResetSignOut.Kind? = when (refusal) {
    SessionRefusal.KeysReset -> KeyResetSignOut.Kind.Reset
    SessionRefusal.DeviceRevoked -> KeyResetSignOut.Kind.Removed
    SessionRefusal.RefreshInvalid, SessionRefusal.Unauthorized -> null
}

/** Result of a sign-up. The recovery phrase is generated and stored on the
 *  device but NOT handed to the screen (ADR-0075 D2): it is shown only when
 *  the person saves it (UX 19.5). */
public data class SignupOutcome(
    val accountIdB64: String,
)

/**
 * ADR-0017 fresh-device fail-safe: everything needed to finish a
 * session once the user supplies their recovery phrase. The auth
 * factor (password / passkey) already succeeded; only the
 * AccountIdentity (phrase) seed is missing on this device. Read back
 * by [AuthRepository.provideRecoveryPhrase].
 *
 * Mirror of `apps/web/src/auth/AuthContext.tsx::PendingRecovery`.
 */
internal data class PendingRecovery(
    val accountIdBytes: ByteArray,
    val accountIdB64: String,
    /** OPAQUE export key from the just-completed auth — retained for
     *  the in-memory `exportKey`. Owns an independent `copyOf()`. */
    val exportKey: ByteArray,
    /** The pair the auth factor landed (refreshed in place by the provider
     *  while the device is parked). */
    val session: SessionPair,
    val username: String,
) {
    val sessionToken: String get() = session.accessToken

    val sessionExpiresAtMs: Long get() = session.accessExpiresAtMs

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PendingRecovery) return false
        return accountIdBytes.contentEquals(other.accountIdBytes) &&
            accountIdB64 == other.accountIdB64 &&
            exportKey.contentEquals(other.exportKey) &&
            session == other.session &&
            username == other.username
    }

    override fun hashCode(): Int {
        var h = accountIdBytes.contentHashCode()
        h = 31 * h + accountIdB64.hashCode()
        h = 31 * h + exportKey.contentHashCode()
        h = 31 * h + session.hashCode()
        h = 31 * h + username.hashCode()
        return h
    }
}

/**
 * ADR-0017 lost-everything fallback — the completion context stashed by
 * [AuthRepository.mintFreshIdentity] between minting the fresh identity
 * (already published) and the user acknowledging the new phrase. Holds no
 * password material (there is none on this path); the seed is the
 * just-minted fresh AccountIdentity seed, zeroized if the flow is abandoned.
 *
 * Mirror of the web `pendingFreshPhrase` signal.
 */
internal data class PendingFreshPhrase(
    val seed: ByteArray,
    val accountIdBytes: ByteArray,
    val accountIdB64: String,
    /** The pair the reset issued at the new generation. */
    val session: SessionPair,
    val username: String,
    val phrase: String,
    /** `true` while the new keys of a reset are not yet published to the
     *  directory and the device list (ADR-0073 section 2.3). The phrase is
     *  not shown and the session does not land until it is `false`. Always
     *  `false` for a guest signup, which published its genesis bundle. */
    val publishOwed: Boolean,
) {
    val sessionToken: String get() = session.accessToken

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PendingFreshPhrase) return false
        return seed.contentEquals(other.seed) &&
            accountIdBytes.contentEquals(other.accountIdBytes) &&
            accountIdB64 == other.accountIdB64 &&
            session == other.session &&
            username == other.username &&
            phrase == other.phrase &&
            publishOwed == other.publishOwed
    }

    override fun hashCode(): Int {
        var h = seed.contentHashCode()
        h = 31 * h + accountIdBytes.contentHashCode()
        h = 31 * h + accountIdB64.hashCode()
        h = 31 * h + session.hashCode()
        h = 31 * h + username.hashCode()
        h = 31 * h + phrase.hashCode()
        h = 31 * h + publishOwed.hashCode()
        return h
    }
}

/**
 * ADR-0017 — thrown by [AuthRepository.provideRecoveryPhrase] when the
 * typed recovery phrase derives an AccountIdentity pubkey that does NOT
 * match the account's published bundle. Surfaced to the UI as "that
 * phrase doesn't match this account" — we refuse rather than cache a
 * forked identity that would break every contact's pin.
 *
 * Mirror of the web `SupersessionPhraseMismatch`.
 */
public class PhraseMismatch : IllegalStateException(
    "That recovery phrase doesn't match this account's identity. " +
        "Check the phrase, or pair an existing device instead.",
)

/**
 * ADR-0017 (lakko-security finding #1) — thrown by
 * [AuthRepository.provideRecoveryPhrase] when the account's published
 * bundle could NOT be fetched (404 / network) so the supplied phrase
 * cannot be verified against it. We HARD-BLOCK rather than
 * trust-on-first-use a possibly-wrong phrase: this path only runs for
 * an already-established account, so a missing bundle is an anomaly (a
 * withholding or unreachable directory), and a server-forced 404 must
 * not be able to push a socially-engineered wrong phrase into the
 * published identity. Surfaced as a retryable error, not a dead end.
 *
 * Mirror of the web `IdentityVerificationUnavailable`.
 */
public class IdentityVerificationUnavailable(
    message: String,
    /** `true` when the directory answered with no published identity;
     *  `false` when it could not be reached. Picks the screen sentence. */
    public val missing: Boolean = false,
) : IllegalStateException(message)

/** What [AuthRepository.mintFreshIdentity] does once its server step has landed. */
internal enum class FreshIdentityAfterPublish {
    /** The session it started in is still there: cache the seed, show the phrase. */
    SHOW_AND_KEEP,

    /** Signed out meanwhile and nobody else signed in: show the phrase, write
     *  nothing more of the account to the device (the phrase itself was
     *  stored before the publish). */
    SHOW_ONLY,

    /** Another account holds the device: this account's phrase screen is not
     *  put over it. The phrase, stored before the publish and owed, is shown
     *  first at that account's next sign-in on this device. */
    KEEP_OWED,
}

/**
 * The publish of a fresh identity is irrevocable, so what follows it is
 * decided by where the device is NOW ([now]) and not by whether the flow was
 * overtaken ([stillBound] is `false` after a sign-out, a forget-device or any
 * other landing).
 *
 * Signed out, or parked again on the restore screen of the SAME account: the
 * phrase is shown, because nobody else can ever show it. Anything else (a full
 * session, another account parked, another fresh phrase waiting) keeps its
 * screen.
 */
internal fun freshIdentityAfterPublish(
    stillBound: Boolean,
    now: AuthState,
    accountIdB64: String,
): FreshIdentityAfterPublish = when {
    stillBound -> FreshIdentityAfterPublish.SHOW_AND_KEEP
    now is AuthState.Anon -> FreshIdentityAfterPublish.SHOW_ONLY
    now is AuthState.NeedsRecoveryPhrase && now.account.accountIdB64 == accountIdB64 ->
        FreshIdentityAfterPublish.SHOW_AND_KEEP
    now is AuthState.NeedsEarlierKeys && now.account.accountIdB64 == accountIdB64 ->
        FreshIdentityAfterPublish.SHOW_AND_KEEP
    else -> FreshIdentityAfterPublish.KEEP_OWED
}

/** ADR-0099 - what Delete account erases and the bearer it sends. */
public class AccountForDeletion(
    public val accountId: ByteArray,
    /** The access token, or the `s1` of a suspended account. Never printed. */
    public val bearer: String,
    /** The account identity seed, `null` on a suspended device without its
     *  chats (the owned channel vaults then stay until they expire). */
    public val accountIdentitySeed: ByteArray? = null,
) {
    override fun toString(): String = "AccountForDeletion(bearer=<redacted>)"
}
