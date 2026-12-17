package to.bitkit.utils

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals

class JsonLogOfTest {
    @Serializable
    sealed interface TestEvent {
        @Serializable
        data class SyncCompleted(val height: Int) : TestEvent

        @Serializable
        @SerialName("org.example.Event.ChannelReady")
        data class Renamed(val id: String) : TestEvent
    }

    @Serializable
    data class Typed(val type: Int)

    @Test
    fun `type is the short serial name of a sealed subclass`() {
        val event: TestEvent = TestEvent.SyncCompleted(height = 7)

        assertEquals("""{"type":"SyncCompleted","height":7}""", jsonLogOf(event))
    }

    @Test
    fun `type comes from the serial name, not the runtime class name`() {
        val event: TestEvent = TestEvent.Renamed(id = "a")

        assertEquals("""{"type":"ChannelReady","id":"a"}""", jsonLogOf(event))
    }

    @Test
    fun `non text type field is kept as is`() {
        assertEquals("""{"type":3}""", jsonLogOf(Typed(type = 3)))
    }
}
