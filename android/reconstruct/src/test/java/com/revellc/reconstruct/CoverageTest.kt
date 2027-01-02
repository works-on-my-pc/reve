package com.revellc.reconstruct

import org.junit.Assert.*
import org.junit.Test

class CoverageTest {
    private val origin = Position(0f, 0f, 0f)
    private val front = Position(0f, 0f, 1f)
    private val reverse = Position(0f, 0f, -1f)

    @Test
    fun neverRouteThroughUnknownOrObstructedFloor() {
        val doorway = Surface("opening", "door", origin, front, true, listOf(front))
        val wall = Surface("outside", "wall", origin, front, true, emptyList())
        val unseen = wall.copy(id = "unseen", observed = false)
        assertEquals(Coverage.UNOBSERVED, unseen.status)
        val all = listOf(doorway, wall, unseen)
        assertTrue(nextViews(all, emptyList()) { _, _ -> true }.isEmpty())
        val available =
            nextViews(all, listOf(front, reverse)) { pos, surface ->
                surface != wall || pos == front
            }
        assertEquals(reverse, available.first { it.surface == doorway }.position)
        assertEquals(front, available.first { it.surface == wall }.position)
        assertEquals(2, available.size)
        assertEquals(Coverage.CONTRADICTION, wall.copy(conflict = true).status)
    }

    @Test
    fun turnGuidanceFollowsDisplayRotation() {
        val camera = FloatArray(16) { if (it % 5 == 0) 1f else 0f }
        val portrait =
            camera.copyOf().apply {
                this[0] = 0f
                this[1] = 1f
                this[4] = -1f
                this[5] = 0f
            }
        val frame =
            SpatialFrame(
                "depth",
                floatArrayOf(2f, 0f, -1f, 2.1f, 0f, -1f, 2f, .1f, -1f),
                floatArrayOf(),
                camera,
                true,
            )
        val live = LiveMap()
        assertEquals("Turn right", live.add(frame)!!.direction)
        assertEquals("Aim down", live.add(frame.copy(displayCamera = portrait))!!.direction)
    }

    @Test
    fun trackingLossNeverAddsEvidence() {
        val live = LiveMap()
        val camera =
            FloatArray(16).also {
                it[0] = 1f
                it[5] = 1f
                it[10] = 1f
                it[15] = 1f
            }
        val sample =
            SpatialFrame(
                "depth",
                floatArrayOf(0f, 0f, -2f, .1f, 0f, -2f, 0f, .1f, -2f),
                floatArrayOf(),
                camera,
                true,
            )
        assertNull(live.add(sample.copy(tracking = false), true))
        assertEquals(3, live.add(sample)!!.cameras.size)
        assertNull(live.add(sample.copy(originId = "different anchor"), true))
        assertNull(live.add(sample.copy(camera = FloatArray(16) { Float.NaN }), true))
        assertEquals("Take photo", live.add(sample, focus = Coverage.MISSING)!!.direction)
        assertEquals("", live.add(sample, focus = Coverage.RECOMMENDED)!!.direction)
        assertEquals(Coverage.MISSING, live.add(sample)!!.coverage.single())
        assertEquals(Coverage.RECOMMENDED, live.add(sample, true)!!.coverage.single())
        assertEquals(Coverage.RECOMMENDED, live.add(sample, true)!!.coverage.single())
        camera[12] = .5f
        assertEquals(Coverage.CAPTURED, live.add(sample, true)!!.coverage.single())
    }
}

class ProjectionTest {
    private val source =
        SurveyCameraPose(
            1,
            0,
            "Hall",
            Position(0f, 0f, 0f),
            floatArrayOf(0f, 0f, 0f, 1f),
            Math.PI.toFloat() / 2,
        )

    private fun face(z: Float) = floatArrayOf(-.5f, -.5f, z, .5f, -.5f, z, 0f, .5f, z)

    private val slab = SurveyPart(0, 9, 0, listOf("Hall"), "wall")
    private val scene =
        SurveyMap(
            face(-1f),
            floatArrayOf(),
            floatArrayOf(0f, 0f, 0f),
            parts = listOf(slab),
            poses = listOf(source),
        )

    @Test
    fun compareOnlyVisibleSurfaces() {
        val front = scene.project(source, 80, 80, 1)
        assertTrue(front.any { it == 1 })
        val blocked =
            scene.copy(
                triangles = face(-1f) + face(-2f),
                parts = listOf(slab, slab.copy(first = 9)),
            )
        assertArrayEquals(front, blocked.project(source, 80, 80, 1))
        val away = source.copy(rotation = floatArrayOf(0f, 1f, 0f, 0f))
        assertFalse(scene.project(away, 80, 80, 1).any { it == 1 })
    }

    @Test
    fun clipAtCameraPlaneInPortrait() {
        val crossing = scene.copy(triangles = face(-1f).also { it[8] = .1f })
        val projection = crossing.project(source, 48, 92, 1)
        assertEquals(48 * 92, projection.size)
        assertTrue(projection.any { it == 1 })
        assertTrue(scene.copy(triangles = face(.01f)).project(source, 48, 92, 1).all { it == 0 })
    }

    @Test
    fun floorsAndRoomsFilterGeometryAndCameraMarkers() {
        val whole =
            scene.copy(
                triangles = face(-1f) + face(-2f),
                parts =
                    listOf(
                        slab,
                        slab.copy(first = 9, floor = 1, rooms = listOf("Loft"), kind = "roof"),
                    ),
            )
        val upstairs = whole.select(1, "Loft")
        assertArrayEquals(face(-2f), upstairs.triangles, .001f)
        assertEquals(0, upstairs.parts.single().first)
        assertTrue(upstairs.poses.isEmpty())
        assertTrue(whole.select(1, "Loft", true).triangles.isEmpty())
        assertEquals(source, whole.select(0, "Hall").poses.single())
        assertEquals(18, whole.triangles.size)
    }
}
