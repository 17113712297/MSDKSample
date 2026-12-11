package com.example.msdksample

import org.junit.Assert.assertEquals
import org.junit.Test

class WaypointPhotoNamingTest {
    private val taskTime = "20261210134359"

    @Test fun numbersThreeShotsPerWaypointUsingTaskTimeToTheMinute() {
        val localNames = listOf("wp1_1_100.jpg", "wp1_2_200.jpg", "wp1_3_300.jpg", "wp2_1_400.jpg")
        val uploadNames = localNames.mapIndexed { index, name ->
            WaypointPhotoStore.uploadFileName(name, taskTime, index + 1)
        }

        assertEquals(
            listOf("202612101343-1_1.jpg", "202612101343-1_2.jpg", "202612101343-1_3.jpg", "202612101343-2_1.jpg"),
            uploadNames
        )
    }

    @Test fun aMissingPhotoDoesNotRenumberTheRemainingShots() {
        assertEquals("202612101343-123_3.jpg", WaypointPhotoStore.uploadFileName("wp123_3_100.jpg", taskTime, 1))
    }

    @Test fun pendingPhotosFromAnOlderVersionKeepTheOriginalUploadFormat() {
        assertEquals(
            "20261210134359-pic-0002.jpg",
            WaypointPhotoStore.uploadFileName("wp01_003_1765374239123.jpg", taskTime, 2)
        )
    }
}
