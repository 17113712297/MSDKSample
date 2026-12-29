package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test

class CollectWaypointNameTest {
    @Test fun acceptsNameWithOrWithoutExtension() {
        for (input in listOf("test01", "test01.yaml", " test01.YAML ", "test01.yaml.yaml")) {
            assertEquals("test01.yaml", collectWaypointFilename(input))
        }
        assertEquals("车顶 1.2.yaml", collectWaypointFilename("车顶 1.2"))
    }

    @Test fun rejectsMissingNamePathsAndOversizeFrames() {
        for (input in listOf(" ", ".yaml", "../demo", "a\\b", "点".repeat(83))) {
            assertNull(collectWaypointFilename(input))
        }
        assertEquals("点".repeat(82) + ".yaml", collectWaypointFilename("点".repeat(82)))
    }
}
