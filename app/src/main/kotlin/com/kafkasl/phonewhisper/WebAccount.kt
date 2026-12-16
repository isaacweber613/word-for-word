package com.kafkasl.phonewhisper

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CredentialManagerCallback
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isaac (2026-12-16): "Sign in with Google" links the app to the person's account on the Yiddish website (matched by
 * the Google email), and the app's Yiddish texts are saved to that account's history. Shown only with Yiddish picked.
 * "It automatically detects the Google accounts of your phone, and it just pops up a list of email addresses, and you
 * choose one." So: Android Credential Manager's Google account sheet ([GetGoogleIdOption]), never a browser.
 *
 * The site checks Google's ID token (audience: its web client [WEB_CLIENT_ID]; the Android clients for each signing
 * key are in the same Google Cloud project) and answers with a key that can only save texts. The key and the email
 * live in their own private preferences ([PREFS]), outside the settings export and never logged. Texts wait in a
 * private file ([QUEUE]) until the site has them, so a take made offline is sent once the phone is back online.
 * Saving never charges anything: the take was already counted when it was typed.
 */
object WebAccount {
    const val SITE = "https://yiddishvoicetotext.com"
    /** The site's own Google web client (public: it is in every Google sign-in link the site makes). */
    private const val WEB_CLIENT_ID = "69009051842-b6tgt5qigejorsuknnid8lmsqtm6ruuu.apps.googleusercontent.com"
    private const val PREFS = "web_account"
    private const val QUEUE = "web_account_queue.json"
    private const val TAG = "WebAccount"

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
    private val lock = Any()
    private val flushing = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun token(ctx: Context) = prefs(ctx).getString("token", null)
    fun email(ctx: Context): String? = prefs(ctx).getString("email", null)?.takeIf { token(ctx) != null }
    fun signedIn(ctx: Context) = token(ctx) != null

    /**
     * Shows the phone's Google accounts in Android's bottom sheet; the chosen one signs in to the site. [done] gets
     * null on success, or a message to show (nothing for a cancel). Runs [done] on the main thread.
     */
    fun signIn(activity: Activity, done: (String?) -> Unit) {
        val main = android.os.Handler(activity.mainLooper)
        val option = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(false)
            .setServerClientId(WEB_CLIENT_ID)
            .setAutoSelectEnabled(true)
            .build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        CredentialManager.create(activity).getCredentialAsync(activity, request, CancellationSignal(), worker,
            object : CredentialManagerCallback<GetCredentialResponse, GetCredentialException> {
                override fun onResult(result: GetCredentialResponse) {
                    val c = result.credential
                    val idToken = if (c is CustomCredential && c.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)
                        try { GoogleIdTokenCredential.createFrom(c.data).idToken } catch (e: Exception) { null } else null
                    val message = if (idToken == null) "Google didn't sign you in. Try again." else link(activity, idToken)
                    main.post { done(message) }
                }

                override fun onError(e: GetCredentialException) {
                    Log.w(TAG, "Google sign-in: ${e.type}")
                    val message = when (e) {
                        is GetCredentialCancellationException -> null
                        is NoCredentialException -> "Add a Google account to this phone in Android settings, then try again."
                        else -> "Google sign-in didn't work. Try again."
                    }
                    main.post { done(message) }
                }
            })
    }

    /** Sends the Google ID token to the site and keeps the key it answers with. Null on success, else a message. */
    private fun link(ctx: Context, idToken: String): String? {
        val body = JSONObject().put("id_token", idToken).toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("$SITE/api/app/google").post(body).build()
        return try {
            client.newCall(request).execute().use { r ->
                val json = try { JSONObject(r.body?.string() ?: "") } catch (_: Exception) { null }
                val key = json?.optString("token").orEmpty()
                if (r.isSuccessful && key.isNotBlank()) {
                    prefs(ctx).edit().putString("token", key).putString("email", json?.optString("email").orEmpty()).apply()
                    flush(ctx)
                    null
                } else json?.optString("error")?.takeIf { it.isNotBlank() } ?: "The website didn't sign you in (${r.code}). Try again."
            }
        } catch (e: IOException) {
            "No internet connection. Try again."
        }
    }

    /** Signs out here and on the site (this phone's key stops working). Texts not yet sent are dropped. */
    fun signOut(ctx: Context) {
        val app = ctx.applicationContext
        val key = token(app)
        prefs(app).edit().clear().apply()
        synchronized(lock) { File(app.filesDir, QUEUE).delete() }
        worker.execute {
            if (key != null) try {
                client.newCall(Request.Builder().url("$SITE/api/app/sign-out").header("authorization", "Bearer $key")
                    .post(ByteArray(0).toRequestBody(null)).build()).execute().close()
            } catch (_: IOException) {}
            CredentialManager.create(app).clearCredentialStateAsync(ClearCredentialStateRequest(), null, worker,
                object : CredentialManagerCallback<Void?, ClearCredentialException> {
                    override fun onResult(result: Void?) {}
                    override fun onError(e: ClearCredentialException) {}
                })
        }
    }

    /**
     * A finished Yiddish take's text, for the site's history: kept in the queue at once and sent in the background.
     * Does nothing unless the person signed in. [seconds]: the recording's length.
     */
    fun save(ctx: Context, text: String, seconds: Double) {
        val app = ctx.applicationContext
        if (!signedIn(app) || text.isBlank()) return
        synchronized(lock) {
            val list = read(app)
            list.put(JSONObject().put("id", UUID.randomUUID().toString()).put("text", text.trim())
                .put("seconds", seconds).put("created_at", System.currentTimeMillis()))
            write(app, list)
        }
        flush(app)
    }

    /** Sends whatever waits in the queue, oldest first; stops at the first network failure and keeps the rest. */
    fun flush(ctx: Context) {
        val app = ctx.applicationContext
        if (!signedIn(app) || !File(app.filesDir, QUEUE).exists()) return
        if (!flushing.compareAndSet(false, true)) return
        worker.execute {
            try {
                while (true) {
                    val key = token(app) ?: break
                    val next = synchronized(lock) { read(app).optJSONObject(0) } ?: break
                    val request = Request.Builder().url("$SITE/api/app/texts").header("authorization", "Bearer $key")
                        .post(next.toString().toRequestBody("application/json".toMediaType())).build()
                    val code = try { client.newCall(request).execute().use { it.code } } catch (_: IOException) { break }
                    when {
                        // the key was revoked on the website (Account -> API): signed out here too
                        code == 401 -> { signOut(app); break }
                        // sent, or a text the site will never take (too long, bad): either way it leaves the queue
                        code in 200..299 || (code in 400..499 && code != 408 && code != 429) -> synchronized(lock) {
                            val list = read(app)
                            val kept = JSONArray()
                            for (i in 0 until list.length()) list.optJSONObject(i)?.let { if (it.optString("id") != next.optString("id")) kept.put(it) }
                            write(app, kept)
                        }
                        else -> break
                    }
                }
            } finally {
                flushing.set(false)
            }
        }
    }

    /** Sends waiting texts whenever the phone gets back online. Call once from a long-lived component. */
    fun watchNetwork(ctx: Context) {
        if (Build.VERSION.SDK_INT < 24) return
        val app = ctx.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        try {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = flush(app)
            })
        } catch (e: Exception) {
            Log.w(TAG, "No network watch: ${e.javaClass.simpleName}")
        }
    }

    private fun read(ctx: Context): JSONArray {
        val f = File(ctx.filesDir, QUEUE)
        return try { if (f.exists()) JSONArray(f.readText()) else JSONArray() } catch (_: Exception) { JSONArray() }
    }

    private fun write(ctx: Context, list: JSONArray) {
        val f = File(ctx.filesDir, QUEUE)
        if (list.length() == 0) { f.delete(); return }
        val tmp = File(ctx.filesDir, "$QUEUE.tmp")
        tmp.writeText(list.toString())
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }
}
