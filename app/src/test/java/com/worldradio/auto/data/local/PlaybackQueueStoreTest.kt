package com.worldradio.auto.data.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.worldradio.auto.data.model.Station
import com.worldradio.auto.media.MediaItemConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackQueueStoreTest {

    private lateinit var context: Context

    private fun station(id: String) = Station(
        id = id,
        name = "Station $id",
        streamUrl = "https://stream.example.com/$id.mp3",
        country = "Romania",
        countryCode = "RO"
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "last_playback_queue.json").delete()
    }

    @Test
    fun saveAndLoad_preservesQueueStationsParentTabCurrentStationAndShuffleState() {
        assertNull(PlaybackQueueStore.load(context))

        val queue = listOf(station("p1"), station("p2"), station("p3"))
        PlaybackQueueStore.save(
            context = context,
            stations = queue,
            currentStationId = "p2",
            parentId = MediaItemConverter.TAB_POPULAR,
            shuffleEnabled = true,
            savedAtMillis = 123456L
        )

        val loaded = PlaybackQueueStore.load(context)
        assertNotNull(loaded)
        assertEquals(listOf("p1", "p2", "p3"), loaded!!.stations.map { it.id })
        assertEquals("p2", loaded.currentStationId)
        assertEquals(MediaItemConverter.TAB_POPULAR, loaded.parentId)
        assertTrue(loaded.shuffleEnabled)

        PlaybackQueueStore.updateShuffleState(context, shuffleEnabled = false)
        val afterShuffleUpdate = PlaybackQueueStore.load(context)!!
        assertEquals(false, afterShuffleUpdate.shuffleEnabled)
        assertEquals("p2", afterShuffleUpdate.currentStationId)
        assertEquals(3, afterShuffleUpdate.stations.size)
    }

    @Test
    fun capAroundCurrent_boundsLargeQueuesWhileKeepingCurrentStationInside() {
        val largeQueue = (0 until 300).map { station("s_$it") }
        val capped = PlaybackQueueStore.capAroundCurrent(
            stations = largeQueue,
            currentStationId = "s_250",
            maxItems = 120
        )

        assertEquals(120, capped.size)
        assertTrue(capped.any { it.id == "s_250" })
    }

    @Test
    fun decode_returnsNullOnMalformedJson() {
        assertNull(PlaybackQueueStore.decode("not json"))
        assertNull(PlaybackQueueStore.decode("""{"version":0,"stations":[]}"""))
    }
}
