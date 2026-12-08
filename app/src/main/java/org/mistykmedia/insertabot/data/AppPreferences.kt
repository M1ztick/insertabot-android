package org.mistykmedia.insertabot.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.mistykmedia.insertabot.BuildConfig
import java.util.UUID

private val Context.dataStore by preferencesDataStore(name = "insertabot_settings")

class AppPreferences(private val context: Context) {
    private object Keys {
        val workerUrl = stringPreferencesKey("worker_url")
        val bearerToken = stringPreferencesKey("bearer_token")
        val cfAccessClientId = stringPreferencesKey("cf_access_client_id")
        val cfAccessClientSecret = stringPreferencesKey("cf_access_client_secret")
        val modelLane = stringPreferencesKey("model_lane")
        val instanceId = stringPreferencesKey("agent_instance_id")
        val accessToken = stringPreferencesKey("cf_access_session_token")
        val accessBinding = stringPreferencesKey("cf_access_session_binding")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        AppSettings(
            // A blank URL means "use the default", so a first-run user never
            // has to know or type one.
            workerUrl = prefs[Keys.workerUrl]?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_WORKER_URL,
            bearerToken = prefs[Keys.bearerToken].orEmpty(),
            cfAccessClientId = prefs[Keys.cfAccessClientId].orEmpty(),
            cfAccessClientSecret = prefs[Keys.cfAccessClientSecret].orEmpty(),
            modelLane = ModelLane.entries.firstOrNull { it.wireValue == prefs[Keys.modelLane] } ?: ModelLane.AUTO,
            accessToken = prefs[Keys.accessToken].orEmpty(),
            accessBinding = prefs[Keys.accessBinding].orEmpty()
        )
    }

    /**
     * Returns the Durable Object name for the agent connection — the
     * conversation identity — generating one atomically on first use so a
     * thread survives app restarts.
     */
    suspend fun ensureInstanceId(): String =
        context.dataStore.edit { prefs ->
            // Repair a missing or corrupt id here, where the replacement is
            // persisted — regenerating it per connect would strand the thread
            // on a new Durable Object every time.
            val stored = prefs[Keys.instanceId]
            if (!ConversationIds.isValid(stored)) {
                prefs[Keys.instanceId] = UUID.randomUUID().toString()
            }
        }[Keys.instanceId].orEmpty()

    /**
     * Point the app at an existing conversation — one picked from the history
     * list, which may have been started on the web. Invalid ids are refused
     * rather than stored, since a stored id is reused on every connect.
     */
    suspend fun setInstanceId(id: String): Boolean {
        if (!ConversationIds.isValid(id)) return false
        context.dataStore.edit { prefs -> prefs[Keys.instanceId] = id }
        return true
    }

    /** Rotates the instance id, which starts a fresh conversation on the Worker. */
    suspend fun resetInstanceId(): String {
        val generated = UUID.randomUUID().toString()
        context.dataStore.edit { prefs -> prefs[Keys.instanceId] = generated }
        return generated
    }

    /**
     * Points the app at another server, or back at the default when [url] is
     * blank or the default. Returns false, changing nothing, if it is already
     * the server in use.
     *
     * Every stored credential was issued for the old server, and sending it to
     * a new one would hand that server a login it has no business holding. So
     * switching signs out, drops the service token and API key, and starts a
     * fresh conversation: the old one's id means nothing on another server.
     */
    suspend fun switchServer(url: String): Boolean {
        val target = ServerUrl.normalize(url).ifBlank { BuildConfig.DEFAULT_WORKER_URL }
        var changed = false
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.workerUrl]?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_WORKER_URL
            if (ServerUrl.same(current, target)) return@edit
            changed = true
            // Storing the default verbatim would pin it; absent keeps following it.
            if (ServerUrl.same(target, BuildConfig.DEFAULT_WORKER_URL)) prefs.remove(Keys.workerUrl)
            else prefs[Keys.workerUrl] = target
            prefs.remove(Keys.accessToken)
            prefs.remove(Keys.accessBinding)
            prefs.remove(Keys.bearerToken)
            prefs.remove(Keys.cfAccessClientId)
            prefs.remove(Keys.cfAccessClientSecret)
            prefs[Keys.instanceId] = UUID.randomUUID().toString()
        }
        return changed
    }

    /**
     * Saves the advanced credential fields only. The server, the model lane
     * and the sign-in session have their own writers, so a Settings form opened
     * before a sign-in finished cannot overwrite the new session with a stale
     * copy.
     */
    suspend fun saveConnection(settings: AppSettings) {
        context.dataStore.edit { prefs ->
            prefs[Keys.bearerToken] = settings.bearerToken.trim()
            prefs[Keys.cfAccessClientId] = settings.cfAccessClientId.trim()
            prefs[Keys.cfAccessClientSecret] = settings.cfAccessClientSecret.trim()
        }
    }

    suspend fun saveModelLane(lane: ModelLane) {
        context.dataStore.edit { prefs -> prefs[Keys.modelLane] = lane.wireValue }
    }

    suspend fun saveAccessSession(token: String, binding: String?) {
        context.dataStore.edit { prefs ->
            prefs[Keys.accessToken] = token.trim()
            if (binding.isNullOrBlank()) prefs.remove(Keys.accessBinding)
            else prefs[Keys.accessBinding] = binding.trim()
        }
    }

    suspend fun clearAccessSession() {
        context.dataStore.edit { prefs ->
            prefs.remove(Keys.accessToken)
            prefs.remove(Keys.accessBinding)
        }
    }
}
