package app.seb3thehacker.gearslip

import org.junit.Assert.*
import org.junit.Test

class CarPlaySessionStatusTest {
    @Test fun carPlayFailureKeepsItsBackendAndAndroidAutoResetsIt() {
        SessionStatus.connecting("CarPlay pairing", SessionStatus.Backend.CARPLAY)
        SessionStatus.projecting()
        assertEquals(SessionStatus.Backend.CARPLAY, SessionStatus.state.value.backend)
        SessionStatus.failed("CarPlay disconnected", "Wi-Fi lost")
        SessionStatus.disconnected()
        assertEquals(SessionStatus.Backend.CARPLAY, SessionStatus.state.value.backend)
        assertEquals("Wi-Fi lost", SessionStatus.state.value.detail)
        SessionStatus.connecting("Android Auto handshake")
        assertEquals(SessionStatus.Backend.ANDROID_AUTO, SessionStatus.state.value.backend)
        SessionStatus.disconnected()
    }
}
