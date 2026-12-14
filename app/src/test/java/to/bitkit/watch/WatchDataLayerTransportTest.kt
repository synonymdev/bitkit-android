package to.bitkit.watch

import android.content.Context
import com.google.android.gms.tasks.OnFailureListener
import com.google.android.gms.tasks.OnSuccessListener
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WatchDataLayerTransportTest : BaseUnitTest() {
    private val context = mock<Context>()
    private val registration = mock<Task<Void>>()
    private val client = mock<CapabilityClient>()
    private lateinit var wearable: MockedStatic<Wearable>

    @Before
    fun setUp() {
        whenever(registration.addOnFailureListener(any())).thenReturn(registration)
        whenever(registration.addOnSuccessListener(any<OnSuccessListener<Void>>())).thenReturn(registration)
        whenever(client.addListener(any(), eq(WatchDataLayerTransport.WATCH_CAPABILITY))).doReturn(registration)
        wearable = mockStatic(Wearable::class.java)
        wearable.`when`<CapabilityClient> { Wearable.getCapabilityClient(context) }.thenReturn(client)
    }

    @After
    fun tearDown() = wearable.close()

    @Test
    fun `a listener that registers after its collection ended is removed then`() = test {
        val sut = WatchDataLayerTransport(context)
        val collection = launch { sut.nodeChanges.first() }
        testScheduler.runCurrent()
        val listener = argumentCaptor<CapabilityClient.OnCapabilityChangedListener>()
        verify(client).addListener(listener.capture(), eq(WatchDataLayerTransport.WATCH_CAPABILITY))

        collection.cancel()
        testScheduler.runCurrent()
        verify(client, never()).removeListener(any(), any<String>())

        val registered = argumentCaptor<OnSuccessListener<Void>>()
        verify(registration).addOnSuccessListener(registered.capture())
        registered.firstValue.onSuccess(null)

        verify(client).removeListener(listener.firstValue, WatchDataLayerTransport.WATCH_CAPABILITY)
    }

    @Test
    fun `a listener that cannot be registered ends the changes with its error`() = test {
        val sut = WatchDataLayerTransport(context)
        val collection = async { assertFailsWith<IllegalStateException> { sut.nodeChanges.first() } }
        testScheduler.runCurrent()

        val failed = argumentCaptor<OnFailureListener>()
        verify(registration).addOnFailureListener(failed.capture())
        failed.firstValue.onFailure(IllegalStateException("not registered"))

        assertEquals("not registered", collection.await().message)
        verify(client, never()).removeListener(any(), any<String>())
    }
}
