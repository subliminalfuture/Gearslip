package app.seb3thehacker.gearslip.carplay

import android.content.Context
import android.util.Base64
import app.gearslip.carplay.CarPlayPairing

/** Private pairing identity, with a separate receiver pin for each selected Bluetooth peer. */
class CarPlayPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("carplay", Context.MODE_PRIVATE)
    var phoneAddress: String
        get() = prefs.getString("phone-address", "").orEmpty()
        set(value) { prefs.edit().putString("phone-address", value).apply() }

    @Synchronized fun identity(stereo: String): CarPlayPairing.Identity {
        val id = prefs.getString("identity.id", null)
        val seed = prefs.getString("identity.seed", null)
        if (id == null || seed == null) {
            return CarPlayPairing.Identity.generate().also {
                prefs.edit().putString("identity.id", it.identifier())
                    .putString("identity.seed", encode(it.seed())).apply()
            }
        }
        return CarPlayPairing.Identity(id, Base64.decode(seed, Base64.NO_WRAP),
            prefs.getString("$stereo.receiver-id", null),
            prefs.getString("$stereo.receiver-key", null)?.let { Base64.decode(it, Base64.NO_WRAP) })
    }

    fun save(stereo: String, identity: CarPlayPairing.Identity) {
        val key = identity.receiverKey() ?: return
        prefs.edit().putString("$stereo.receiver-id", identity.receiverIdentifier())
            .putString("$stereo.receiver-key", encode(key)).apply()
    }
    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
}

/** Only the owning activity opens sessions; Compose asks it to connect to the selected stereo. */
object CarPlayConnection {
    var connect: ((stereoAddress: String, phoneAddress: String) -> Unit)? = null
    val active = kotlinx.coroutines.flow.MutableStateFlow(false)
}
