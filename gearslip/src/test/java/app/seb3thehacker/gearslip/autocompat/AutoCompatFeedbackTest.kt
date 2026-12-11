package app.seb3thehacker.gearslip.autocompat

import org.junit.Assert.*
import org.junit.Test

class AutoCompatFeedbackTest {
    @Test fun `timeout remains visible after stopping and releasing the video surface`() {
        val state = AutoCompatFeedback("Idle")
        state.begin("Connecting")
        state.failed("No version response")
        state.stopped("Idle")
        state.stopped("Video surface released")
        state.progress("Stale connecting status")
        assertEquals("No version response", state.status)
        assertEquals("No version response", state.failure)
    }

    @Test fun `dismissal keeps the explanation and a deliberate new attempt clears it`() {
        val state = AutoCompatFeedback("Idle")
        state.failed("No version response")
        state.dismissFailure()
        assertNull(state.failure)
        assertEquals("No version response", state.status)
        state.begin("Connecting again")
        assertNull(state.failure)
        assertEquals("Connecting again", state.status)
        state.stopped("Stopped")
        assertEquals("Stopped", state.status)
    }
}
