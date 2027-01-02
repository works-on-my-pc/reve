package com.revellc.reconstruct

import kotlin.math.*

data class Position(val x: Float, val y: Float, val z: Float) {
    operator fun minus(p: Position) = Position(x - p.x, y - p.y, z - p.z)

    fun dot(p: Position) = x * p.x + y * p.y + z * p.z

    fun length() = sqrt(dot(this))
}

enum class Coverage {
    UNOBSERVED,
    MISSING,
    RECOMMENDED,
    CAPTURED,
    CONTRADICTION,
}

data class Surface(
    val id: String,
    val kind: String,
    val center: Position,
    val normal: Position,
    val observed: Boolean,
    val usableViews: List<Position>,
    val conflict: Boolean = false,
) {
    val status
        get() =
            when {
                conflict -> Coverage.CONTRADICTION
                !observed -> Coverage.UNOBSERVED
                usableViews.isEmpty() -> Coverage.MISSING
                usableViews.size == 1 -> Coverage.RECOMMENDED
                else -> Coverage.CAPTURED
            }
}

data class Viewpoint(val surface: Surface, val position: Position, val improvement: Float)

// The host can certify walkable positions. Unknown floors yield no route.
// Visibility is tested independently for every candidate, including both
// sides of a doorway. Downweight repeated angles and grazing observations.
fun nextViews(
    surfaces: List<Surface>,
    walkable: List<Position>,
    visible: (Position, Surface) -> Boolean,
): List<Viewpoint> {
    return surfaces
        .filter { it.status != Coverage.CAPTURED && it.observed }
        .mapNotNull { surface ->
            walkable
                .mapNotNull { p ->
                    val ray = p - surface.center
                    val d = ray.length()
                    if (d !in .4f..5f || !visible(p, surface)) return@mapNotNull null
                    val incidence = abs(ray.dot(surface.normal)) / d
                    val novelty =
                        surface.usableViews.minOfOrNull {
                            val prior = it - surface.center
                            (1 - ray.dot(prior) / (d * max(.01f, prior.length()))).coerceIn(0f, 1f)
                        } ?: 1f
                    val score = incidence * novelty / (1 + d * d * .1f)
                    if (score > .01f) Viewpoint(surface, p, score) else null
                }
                .maxByOrNull { it.improvement }
        }
        .sortedByDescending { it.improvement }
}
