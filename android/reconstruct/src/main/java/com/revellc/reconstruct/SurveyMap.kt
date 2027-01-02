package com.revellc.reconstruct

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.*
import org.json.JSONArray
import org.json.JSONObject

/** Offsets count floats, not vertices. Each emitted primitive is one observed assembly. */
data class SurveyPart(
    val first: Int,
    val count: Int,
    val floor: Int,
    val rooms: List<String>,
    val kind: String,
)

data class SurveyCameraPose(
    val photo: Int,
    val floor: Int,
    val room: String,
    val eye: Position,
    val rotation: FloatArray,
    val verticalFov: Float,
) {
    init {
        require(photo > 0 && rotation.size == 4 && rotation.all { it.isFinite() })
        require(verticalFov > 0 && verticalFov < PI)
    }

    // A glTF camera looks along local -Z. Use the inverse of its
    // unit quaternion so projected lines match the original JPEG.
    internal fun local(point: Position): Position {
        val (a, b, c) = point - eye
        val (x, y, z, w) = rotation
        val u = 2 * (y * c - z * b)
        val v = 2 * (z * a - x * c)
        val h = 2 * (x * b - y * a)
        return Position(
            a - w * u + y * h - z * v,
            b - w * v + z * u - x * h,
            c - w * h + x * v - y * u,
        )
    }
}

// Compact triangle soup in metres. Geometry never constitutes a photo receipt.
data class SurveyMap(
    val triangles: FloatArray,
    val points: FloatArray,
    val cameras: FloatArray,
    val coverage: List<Coverage> = emptyList(),
    val direction: String = "",
    val parts: List<SurveyPart> = emptyList(),
    val poses: List<SurveyCameraPose> = emptyList(),
) {
    /** Restrict display only. Always compare evidence with the unfiltered scene. */
    fun select(floor: Int? = null, room: String? = null, cutaway: Boolean = false): SurveyMap {
        if (floor == null && room == null && !cutaway) return this
        val partsToShow = parts.filter {
            (floor == null || it.floor == floor) &&
                (room == null || room in it.rooms) &&
                (!cutaway || it.kind != "roof" && it.kind != "ceiling")
        }
        val visible = FloatArray(partsToShow.sumOf { it.count })
        var offset = 0
        val selected = partsToShow.map {
            triangles.copyInto(visible, offset, it.first, it.first + it.count)
            val remapped = it.copy(first = offset)
            offset += it.count
            remapped
        }
        val positions = poses.filter {
            (floor == null || it.floor == floor) && (room == null || it.room == room)
        }
        val markers = FloatArray(positions.size * 3)
        positions.forEachIndexed { i, c ->
            markers[3 * i] = c.eye.x
            markers[3 * i + 1] = c.eye.y
            markers[3 * i + 2] = c.eye.z
        }
        return SurveyMap(visible, floatArrayOf(), markers, parts = selected, poses = positions)
    }

    companion object {
        private fun JSONArray.f(i: Int) = getDouble(i).toFloat()

        // Only the standalone glTF subset emitted by modelGLTF. Ignore external URLs.
        fun decode(data: String): SurveyMap {
            val doc = JSONObject(data)
            val prefix = "data:application/octet-stream;base64,"
            val uri = doc.getJSONArray("buffers").getJSONObject(0).getString("uri")
            require(uri.startsWith(prefix))
            val bytes =
                ByteBuffer.wrap(Base64.getDecoder().decode(uri.substring(prefix.length)))
                    .order(ByteOrder.LITTLE_ENDIAN)
            val nodes = doc.getJSONArray("nodes")
            val meshes = doc.getJSONArray("meshes")
            val accessors = doc.getJSONArray("accessors")
            val views = doc.getJSONArray("bufferViews")
            val parts = mutableListOf<SurveyPart>()
            val poses = mutableListOf<SurveyCameraPose>()
            var triangles = FloatArray(4096)
            var used = 0
            val cameras = ArrayList<Float>()
            fun offset(accessor: JSONObject) =
                views.getJSONObject(accessor.getInt("bufferView")).optInt("byteOffset")
            for (i in 0 until nodes.length()) {
                val node = nodes.getJSONObject(i)
                val t = node.getJSONArray("translation")
                val metadata = node.optJSONObject("extras")
                val floor = metadata?.optInt("floor") ?: 0
                val q = node.getJSONArray("rotation")
                if (node.has("camera")) {
                    val photo =
                        (metadata?.optString("photo")
                                ?: node.optString("name").removePrefix("Photo "))
                            .toInt()
                    val perspective =
                        doc.getJSONArray("cameras")
                            .getJSONObject(node.getInt("camera"))
                            .getJSONObject("perspective")
                    poses +=
                        SurveyCameraPose(
                            photo,
                            floor,
                            metadata?.optString("room").orEmpty(),
                            Position(t.f(0), t.f(1), t.f(2)),
                            FloatArray(4) { q.f(it) },
                            perspective.getDouble("yfov").toFloat(),
                        )
                    repeat(3) { cameras.add(t.f(it)) }
                    continue
                }
                val scale = node.getJSONArray("scale")
                val primitive =
                    meshes
                        .getJSONObject(node.getInt("mesh"))
                        .getJSONArray("primitives")
                        .getJSONObject(0)
                val positions =
                    accessors.getJSONObject(
                        primitive.getJSONObject("attributes").getInt("POSITION")
                    )
                val first = offset(positions)
                val indices =
                    if (primitive.has("indices"))
                        accessors.getJSONObject(primitive.getInt("indices"))
                    else null
                val count = (indices ?: positions).getInt("count")
                require(count in 3..1000000 && count % 3 == 0 && used + count * 3 <= 3000000)
                val rooms =
                    metadata
                        ?.optJSONArray("rooms")
                        ?.let { a -> List(a.length(), a::getString) }
                        .orEmpty()
                parts +=
                    SurveyPart(used, count * 3, floor, rooms, metadata?.optString("kind").orEmpty())
                if (used + count * 3 > triangles.size)
                    triangles = triangles.copyOf(maxOf(used + count * 3, triangles.size * 2))
                val indexBase = indices?.let(::offset) ?: 0
                val x = q.f(0)
                val y = q.f(1)
                val z = q.f(2)
                val w = q.f(3)
                repeat(count) { n ->
                    val j = if (indices == null) n else bytes[indexBase + n].toInt() and 255
                    val a = bytes.getFloat(first + 12 * j) * scale.f(0)
                    val b = bytes.getFloat(first + 12 * j + 4) * scale.f(1)
                    val c = bytes.getFloat(first + 12 * j + 8) * scale.f(2)
                    val u = 2 * (y * c - z * b)
                    val v = 2 * (z * a - x * c)
                    val h = 2 * (x * b - y * a)
                    triangles[used++] = a + w * u + y * h - z * v + t.f(0)
                    triangles[used++] = b + w * v + z * u - x * h + t.f(1)
                    triangles[used++] = c + w * h + x * v - y * u + t.f(2)
                }
            }
            require(used > 0 && triangles.all { it.isFinite() } && cameras.all { it.isFinite() })
            return SurveyMap(
                triangles.copyOf(used),
                floatArrayOf(),
                cameras.toFloatArray(),
                parts = parts,
                poses = poses,
            )
        }
    }
}

// Keep one representative triangle per 8 cm voxel in a local anchor frame.
class LiveMap {
    private class Patch(val triangle: FloatArray, val surface: Surface)

    private val cells = linkedMapOf<Triple<Int, Int, Int>, Patch>()
    private val cameras = ArrayList<Float>()

    private var origin: String? = null

    fun add(frame: SpatialFrame, photo: Boolean = false, focus: Coverage? = null): SurveyMap? {
        if (
            !frame.tracking ||
                frame.camera.size != 16 ||
                frame.displayCamera.size != 16 ||
                !frame.camera.all { it.isFinite() } ||
                !frame.displayCamera.all { it.isFinite() } ||
                (origin != null && origin != frame.originId)
        )
            return null
        origin = frame.originId
        val a = frame.triangles
        val here = frame.camera.copyOfRange(12, 15)
        val position = Position(here[0], here[1], here[2])
        for (i in 0 until a.size - 8 step 9) {
            val key =
                Triple(
                    floor(a[i] * 12.5).toInt(),
                    floor(a[i + 1] * 12.5).toInt(),
                    floor(a[i + 2] * 12.5).toInt(),
                )
            val previous = cells[key]
            if (!photo && previous != null) continue
            val point = Position(a[i], a[i + 1], a[i + 2])
            val u = Position(a[i + 3], a[i + 4], a[i + 5]) - point
            val v = Position(a[i + 6], a[i + 7], a[i + 8]) - point
            val n = Position(u.y * v.z - u.z * v.y, u.z * v.x - u.x * v.z, u.x * v.y - u.y * v.x)
            val length = n.length()
            if (!length.isFinite() || length < .000001f) continue
            val normal = Position(n.x / length, n.y / length, n.z / length)
            val views = previous?.surface?.usableViews.orEmpty()
            // Only a fresh depth observation coincident with an accepted
            // camera frame can credit a patch. Duplicate angles add no view.
            val distinct = photo && views.size < 2 && views.all { (it - position).length() > .25f }
            val patch =
                Surface(
                    key.toString(),
                    "surface",
                    point,
                    normal,
                    true,
                    if (distinct) views + position else views,
                )
            cells[key] = Patch(a.copyOfRange(i, i + 9), patch)
        }
        while (cells.size > 12000) cells.remove(cells.keys.first())
        val vertices = FloatArray(cells.size * 9)
        val coverage = ArrayList<Coverage>()
        cells.values.forEachIndexed { i, v ->
            v.triangle.copyInto(vertices, i * 9)
            coverage.add(v.surface.status)
        }
        if (photo) here.forEach { cameras.add(it) }
        // Simulate turns from the current position only. A coarse spherical
        // depth buffer excludes patches that would be hidden by nearer ones.
        val visible = mutableMapOf<Pair<Int, Int>, Surface>()
        for (patch in cells.values) {
            val delta = patch.surface.center - position
            val key =
                Pair(
                    (atan2(delta.x, delta.z) * 20).roundToInt(),
                    (atan2(delta.y, hypot(delta.x, delta.z)) * 20).roundToInt(),
                )
            val nearest = visible[key]
            if (nearest == null || delta.length() < (nearest.center - position).length())
                visible[key] = patch.surface
        }
        val target =
            nextViews(
                    visible.values.filter { focus == null || it.status == focus },
                    listOf(position),
                ) { _, _ ->
                    true
                }
                .firstOrNull()
        val direction =
            target
                ?.let {
                    val d = it.surface.center - position
                    val m = frame.displayCamera
                    val left = d.dot(Position(m[0], m[1], m[2]))
                    val up = d.dot(Position(m[4], m[5], m[6]))
                    when {
                        -d.dot(Position(m[8], m[9], m[10])) > .87f * d.length() -> "Take photo"
                        abs(up) > abs(left) -> if (up > 0) "Aim up" else "Aim down"
                        left > 0 -> "Turn right"
                        else -> "Turn left"
                    }
                }
                .orEmpty()
        return SurveyMap(vertices, frame.points, cameras.toFloatArray() + here, coverage, direction)
    }
}

// Rasterize at the source aspect ratio. Edges are changes of visible assembly,
// not all triangle boundaries. A rear object must never show through a wall.
fun SurveyMap.project(camera: SurveyCameraPose, width: Int, height: Int, ink: Int): IntArray {
    require(width in 1..1600 && height in 1..1600)
    val depth = FloatArray(width * height)
    val ids = IntArray(depth.size)
    val f = height * .5f / tan(camera.verticalFov * .5f)
    fun pixel(a: Position) =
        Position(width * .5f - f * a.x / a.z, height * .5f + f * a.y / a.z, -1f / a.z)
    fun paint(a: Position, b: Position, c: Position, id: Int) {
        val minX = floor(minOf(a.x, b.x, c.x)).toInt().coerceAtLeast(0)
        val maxX = ceil(maxOf(a.x, b.x, c.x)).toInt().coerceAtMost(width - 1)
        val minY = floor(minOf(a.y, b.y, c.y)).toInt().coerceAtLeast(0)
        val maxY = ceil(maxOf(a.y, b.y, c.y)).toInt().coerceAtMost(height - 1)
        val u = b - a
        val v = c - a
        val det = u.x * v.y - u.y * v.x
        if (abs(det) < .0001f || minX > maxX || minY > maxY) return
        for (y in minY..maxY) for (x in minX..maxX) {
            val dx = x + .5f - a.x
            val dy = y + .5f - a.y
            val p = (dx * v.y - dy * v.x) / det
            val q = (dy * u.x - dx * u.y) / det
            if (p < -1e-5f || q < -1e-5f || p + q > 1.00001f) continue
            val z = a.z + p * u.z + q * v.z
            val index = y * width + x
            if (z > depth[index]) {
                depth[index] = z
                ids[index] = id
            }
        }
    }
    fun local(i: Int) = camera.local(Position(triangles[i], triangles[i + 1], triangles[i + 2]))
    val near = -.01f
    val polygon = ArrayList<Position>(4)
    parts.forEachIndexed { index, part ->
        if (part.floor != camera.floor) return@forEachIndexed
        for (i in part.first until part.first + part.count step 9) {
            polygon.clear()
            var a = local(i + 6)
            for (k in 0..6 step 3) {
                val b = local(i + k)
                if ((a.z <= near) != (b.z <= near)) {
                    val t = (near - a.z) / (b.z - a.z)
                    polygon.add(pixel(Position(a.x + t * (b.x - a.x), a.y + t * (b.y - a.y), near)))
                }
                if (b.z <= near) polygon.add(pixel(b))
                a = b
            }
            for (j in 2 until polygon.size) paint(polygon[0], polygon[j - 1], polygon[j], index + 1)
        }
    }
    return IntArray(ids.size) { i ->
        val atRight = i % width + 1 < width && ids[i] != ids[i + 1]
        val below = i + width < ids.size && ids[i] != ids[i + width]
        if (atRight || below) ink else 0
    }
}
