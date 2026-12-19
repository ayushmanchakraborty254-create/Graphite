package com.graphite.app.core.supabase

import androidx.compose.ui.graphics.Color
import com.graphite.app.feature.workspace.model.InkPoint
import com.graphite.app.feature.workspace.model.InkStroke
import com.graphite.app.feature.workspace.model.InkToolType
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SerializedInkPoint(
    val x: Float,
    val y: Float,
    val pressure: Float = 0.5f,
    val timestamp: Long = 0L
)

@Serializable
data class SerializedInkStroke(
    val id: String,
    val points: List<SerializedInkPoint>,
    val baseWidth: Float,
    val colorArgb: Long,
    val toolType: String,
    val pageIndex: Int = 0,
    val isCanonical: Boolean = false
)

object InkSerialization {
    private val json = Json { ignoreUnknownKeys = true }

    fun serializeStrokes(strokes: List<InkStroke>): String {
        return try {
            val serialized = strokes.map { s ->
                SerializedInkStroke(
                    id = s.id,
                    points = s.points
                        .filter { p -> p.x.isFinite() && p.y.isFinite() }
                        .map { p ->
                            val safeP = if (p.pressure.isFinite()) p.pressure.coerceIn(0f, 1f) else 0.5f
                            SerializedInkPoint(p.x, p.y, safeP, p.timestamp)
                        },
                    baseWidth = if (s.baseWidth.isFinite()) s.baseWidth else 1.5f,
                    colorArgb = s.color.value.toLong(),
                    toolType = s.toolType.name,
                    pageIndex = s.pageIndex,
                    isCanonical = s.isCanonical
                )
            }
            json.encodeToString(serialized)
        } catch (_: Throwable) {
            "[]"
        }
    }

    fun deserializeStrokes(jsonString: String): List<InkStroke> {
        if (jsonString.isBlank() || jsonString == "[]") return emptyList()
        return try {
            val list = json.decodeFromString<List<SerializedInkStroke>>(jsonString)
            list.map { s ->
                InkStroke(
                    id = s.id,
                    points = s.points.map { p ->
                        InkPoint(p.x, p.y, p.pressure, p.timestamp)
                    },
                    baseWidth = s.baseWidth,
                    color = Color(s.colorArgb.toULong()),
                    toolType = try {
                        InkToolType.valueOf(s.toolType)
                    } catch (_: Throwable) {
                        InkToolType.PEN
                    },
                    pageIndex = s.pageIndex,
                    isCanonical = s.isCanonical
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }
}
