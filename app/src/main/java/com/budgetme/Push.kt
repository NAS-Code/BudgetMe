package com.budgetme

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.launch
import org.json.JSONObject

// Push: when Plaid has new data for one of your banks, the backend sends this phone a Firebase message "sync now"
// (backend/push.js) and the bank sync runs right away instead of at the next 15-minute run. The message carries no
// data. Needs app/google-services.json (Firebase project, gitignored); without it the app works as before.

object Push {
    private fun p(ctx: Context) = Brain.secrets(ctx)

    /** Registers this phone's push token with the backend when it's new (or the backend changed). Off the main thread. */
    fun register(ctx: Context, token: String) {
        if (!BankSync.connected(ctx)) return
        val key = BankSync.backend(ctx) + "|" + token
        if (p(ctx).getString("push_registered", null) == key) return
        runCatching { BankSync.call(ctx, "POST", "/push-token", JSONObject().put("token", token)) }
            .onSuccess { p(ctx).edit().putString("push_registered", key).apply() }
    }

    /** Called from each bank sync: makes sure the backend has this phone's current token. */
    fun ensure(ctx: Context) {
        if (FirebaseApp.getApps(ctx).isEmpty() || !BankSync.connected(ctx)) return  // no google-services.json yet
        FirebaseMessaging.getInstance().token.addOnSuccessListener { t -> Brain.scope.launch { register(ctx, t) } }
    }
}

class PushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) { Brain.scope.launch { Push.register(applicationContext, token) } }

    override fun onMessageReceived(message: RemoteMessage) {
        if (message.data["type"] == "sync") BankSync.request(applicationContext)
    }
}
