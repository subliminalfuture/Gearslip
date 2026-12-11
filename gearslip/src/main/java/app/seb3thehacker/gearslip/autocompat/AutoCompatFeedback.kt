package app.seb3thehacker.gearslip.autocompat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** A failed attempt stays readable even when stopping/releasing the video surface changes layout. */
internal class AutoCompatFeedback(initial: String) {
    var status by mutableStateOf(initial)
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    fun begin(message: String) { failure = null; status = message }
    fun progress(message: String) { if (failure == null) status = message }
    fun failed(message: String) { failure = message; status = message }
    fun stopped(message: String) { status = failure ?: message }
    fun dismissFailure() { failure = null }
}
