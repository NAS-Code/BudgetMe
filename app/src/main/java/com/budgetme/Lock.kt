package com.budgetme

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

/**
 * App lock (Settings > Privacy, off by default): opening the app asks for the phone's own fingerprint, face or PIN.
 * Android does the checking, so there's no password of ours to store, forget or reset. It guards the screen only: alerts
 * are still caught, syncs still run, and notification buttons still work while locked.
 */
object Lock {
    const val GRACE_MS = 60_000L  // a quick switch to another app doesn't lock it
    // In memory only. The process outlives the screen (the alert listener keeps it running), so each activity also locks
    // when it's opened anew; the grace period is only for coming back to a screen that's still open.
    private var unlocked = false
    private var leftAt: Long? = null

    fun on(ctx: Context) = Brain.prefs(ctx).getBoolean("app_lock", false)
    fun set(ctx: Context, on: Boolean) { unlocked = true; Brain.prefs(ctx).edit().putBoolean("app_lock", on).apply() }

    /** Whether the phone has a screen lock to ask for. Without one the app stays locked rather than opening to anyone. */
    fun phoneHasLock(ctx: Context) = ctx.getSystemService(KeyguardManager::class.java).isDeviceSecure

    fun needed(ctx: Context) = shouldLock(on(ctx), unlocked, leftAt, SystemClock.elapsedRealtime())
    fun left() { leftAt = SystemClock.elapsedRealtime() }
    fun back() { leftAt = null }  // returned in time
    fun opened() { unlocked = true; leftAt = null }
    fun lock() { unlocked = false }

    /**
     * Asks for fingerprint, face or the phone's PIN. failed gets a message, or null when the user just cancelled.
     * interrupted: Android took the prompt away (the app was left, the screen went off), not the user.
     */
    fun ask(ctx: Context, title: String, failed: (String?) -> Unit = {}, interrupted: () -> Unit = {}, ok: () -> Unit) {
        BiometricPrompt.Builder(ctx).setTitle(title).setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL).build()
            .authenticate(CancellationSignal(), ctx.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) = ok()
                override fun onAuthenticationError(code: Int, msg: CharSequence) = when (code) {
                    BiometricPrompt.BIOMETRIC_ERROR_CANCELED -> interrupted()
                    BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED -> failed(null)
                    else -> failed(msg.toString())
                }
            })
    }

    /** Settings > Privacy: notifications say what happened without amounts, merchants or bill names. */
    fun hideDetails(ctx: Context) = Brain.prefs(ctx).getBoolean("hide_details", false)
}

/** Times are elapsedRealtime, so changing the phone's clock doesn't matter. leftAt: when the app was last left, if it was. */
fun shouldLock(on: Boolean, unlocked: Boolean, leftAt: Long?, now: Long) =
    on && (!unlocked || (leftAt != null && now - leftAt >= Lock.GRACE_MS))

/** Shows content only when unlocked. Locked, the content isn't drawn at all (so no open dialog shows either). */
@Composable
fun LockGate(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var locked by remember { mutableStateOf(Lock.needed(ctx)) }
    DisposableEffect(owner) {
        val watch = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> {
                    if (Lock.needed(ctx)) { Lock.lock(); locked = true } else Lock.back()
                    // no picture of the budget in the recent-apps view; screenshots still work
                    (ctx as? Activity)?.setRecentsScreenshotEnabled(!Lock.on(ctx))
                }
                Lifecycle.Event.ON_STOP -> Lock.left()
                else -> {}
            }
        }
        owner.lifecycle.addObserver(watch)
        onDispose { owner.lifecycle.removeObserver(watch) }
    }
    val saved = rememberSaveableStateHolder()  // the tab and page come back after unlocking
    if (locked) LockScreen { Lock.opened(); locked = false } else saved.SaveableStateProvider("app") { content() }
}

@Composable
private fun LockScreen(onUnlock: () -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var message by remember { mutableStateOf<String?>(null) }
    var secure by remember { mutableStateOf(Lock.phoneHasLock(ctx)) }
    LifecycleResumeEffectCompat { secure = Lock.phoneHasLock(ctx) }
    // The prompt comes up by itself every time the app is in front. tries: how often this visit; Android can take the
    // prompt away (phone just unlocked, say), so it gets a few, but the user's own cancel ends it and leaves the button.
    var tries by remember { mutableIntStateOf(0) }
    var waiting by remember { mutableStateOf(true) }
    val inFront = LocalWindowInfo.current.isWindowFocused
    var asking by remember { mutableStateOf(false) }  // the prompt is up
    fun ask() {
        message = null; waiting = false; asking = true
        Lock.ask(ctx, "Unlock Whatfor", { asking = false; message = it }, { asking = false; waiting = true }, onUnlock)
    }
    LaunchedEffect(inFront, waiting, secure) {
        if (!inFront || !waiting || !secure || tries >= 3) return@LaunchedEffect
        if (tries > 0) delay(300)
        tries++; ask()
    }
    DisposableEffect(owner) {
        val watch = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) { tries = 0; waiting = true } }
        owner.lifecycle.addObserver(watch)
        onDispose { owner.lifecycle.removeObserver(watch) }
    }
    val green = ButtonDefaults.buttonColors(colorResource(R.color.launcher_bg), Color.White)  // the logo's green, in dark mode too
    // Everything sits in the top half: Android's prompt slides over the bottom. The button only shows once the prompt is gone.
    Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(start = 32.dp, top = 72.dp, end = 32.dp, bottom = 32.dp),
        Arrangement.spacedBy(20.dp), Alignment.CenterHorizontally) {
        Logo(144.dp)
        Image(painterResource(R.drawable.wordmark), "Whatfor", Modifier.height(40.dp), colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurface))
        if (!secure) {
            Text("This phone has no screen lock. Set a PIN, pattern or password in your phone's settings to open Whatfor.", textAlign = TextAlign.Center)
            Button(onClick = { ctx.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }, colors = green) { Text("Open security settings") }
        } else if (!asking && (!waiting || tries >= 3)) Button(onClick = { ask() }, colors = green) { Text("Unlock") }
        message?.let { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
    }
}

/** The app icon, drawn large: the launcher's foreground on its green, cropped like a home screen does. */
@Composable
private fun Logo(size: Dp) = Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.24f)).background(colorResource(R.color.launcher_bg)), Alignment.Center) {
    Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(size * 1.5f))  // 108 drawn, the middle 72 shown
}

/** Settings > Privacy. */
@Composable
fun PrivacySettings() {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(Lock.on(ctx)) }
    var hide by remember { mutableStateOf(Lock.hideDetails(ctx)) }
    var message by remember { mutableStateOf<String?>(null) }
    @Composable fun toggle(checked: Boolean, title: String, detail: String, change: (Boolean) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, change)
        Column {
            Text(title)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    SettingsSection("Privacy", listOfNotNull("App lock".takeIf { on }, "notification details hidden".takeIf { hide }).joinToString(" · ").ifEmpty { "App lock off" }) {
        toggle(on, "Lock Whatfor", "Asks for your fingerprint, face or phone PIN when you open the app, or come back after a minute. " +
            "There's no separate password to forget. The home-screen widget still shows its budget.") { want ->
            message = null
            if (want && !Lock.phoneHasLock(ctx)) message = "Set a screen lock in your phone's settings first."
            // both ways: turning it on proves unlocking works, turning it off needs the owner
            else Lock.ask(ctx, if (want) "Turn on the app lock" else "Turn off the app lock", { message = it }) {
                Lock.set(ctx, want); on = want
                (ctx as? Activity)?.setRecentsScreenshotEnabled(!want)
            }
        }
        toggle(hide, "Hide details in notifications", "Whatfor's notifications leave out amounts, merchants and bill names. " +
            "Category buttons still work. Your bank apps' own notifications don't change.") {
            hide = it; Brain.prefs(ctx).edit().putBoolean("hide_details", it).apply()
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
