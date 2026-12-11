package io.github.myungjoo.atether.data

import android.content.Context
import androidx.core.content.edit
import io.github.myungjoo.atether.relay.PairingRequest
import io.github.myungjoo.atether.relay.PairingStore
import io.github.myungjoo.atether.relay.proto.Bytes
import io.github.myungjoo.atether.service.Notifications
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

data class PairedHost(val clientId: String, val name: String, val pairedAt: Long)

/** A pairing request waiting for the user; [decide] answers it once. */
class PendingApproval(val request: PairingRequest, private val callback: (Boolean) -> Unit) {
    private val answered = AtomicBoolean(false)

    fun decide(approved: Boolean) {
        if (answered.compareAndSet(false, true)) callback(approved)
    }
}

/** Paired host clients in SharedPreferences (key: client id in hex) and the pending approval. */
class PairingRepository(private val context: Context) : PairingStore {
    private val prefs = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)
    private val _hosts = MutableStateFlow(load())
    val hosts: StateFlow<List<PairedHost>> = _hosts
    private val _pending = MutableStateFlow<PendingApproval?>(null)
    val pending: StateFlow<PendingApproval?> = _pending

    init {
        // Requests live only in memory: a notification left over from an earlier process is stale.
        Notifications.cancelPairing(context)
    }

    private fun load(): List<PairedHost> = prefs.all.mapNotNull { (key, value) ->
        runCatching {
            val o = JSONObject(value as String)
            PairedHost(key, o.getString("name"), o.getLong("paired"))
        }.getOrNull()
    }.sortedBy { it.pairedAt }

    override fun secretFor(clientId: ByteArray): ByteArray? {
        val json = prefs.getString(Bytes.hex(clientId), null) ?: return null
        return runCatching { Bytes.fromHex(JSONObject(json).getString("secret")) }.getOrNull()
    }

    override fun requestApproval(request: PairingRequest, decide: (Boolean) -> Unit) {
        // One request at a time: an older one is denied.
        _pending.value?.decide(false)
        _pending.value = PendingApproval(request, decide)
        Notifications.showPairing(context, request)
    }

    override fun cancelApproval(request: PairingRequest) {
        if (_pending.value?.request === request) {
            _pending.value = null
            Notifications.cancelPairing(context)
        }
    }

    override fun store(clientId: ByteArray, name: String, secret: ByteArray) {
        val json = JSONObject().put("name", name).put("secret", Bytes.hex(secret)).put("paired", System.currentTimeMillis())
        prefs.edit { putString(Bytes.hex(clientId), json.toString()) }
        _hosts.value = load()
    }

    /** The user answered the pending request (dialog or notification). */
    fun decide(approved: Boolean) {
        val p = _pending.value ?: return
        _pending.value = null
        Notifications.cancelPairing(context)
        p.decide(approved)
    }

    fun remove(clientId: String) {
        prefs.edit { remove(clientId) }
        _hosts.value = load()
    }
}
