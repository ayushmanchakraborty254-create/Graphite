package com.graphite.app.feature.workspace.history

import com.graphite.app.feature.workspace.model.InkStroke

sealed interface CanvasAction {
    data class AddStroke(val stroke: InkStroke) : CanvasAction
    data class EraseStrokes(
        val erasedItems: List<IndexedStroke>,
        val replacementStrokes: List<InkStroke> = emptyList()
    ) : CanvasAction
    data class TranslateStrokes(
        val strokeIds: Set<String>,
        val dx: Float,
        val dy: Float
    ) : CanvasAction
    data class ClearPage(val previousStrokes: List<InkStroke>) : CanvasAction
}

data class IndexedStroke(
    val index: Int,
    val stroke: InkStroke
)

class StrokeHistoryManager(private val maxCapacity: Int = 50) {
    private val undoStack = ArrayDeque<CanvasAction>()
    private val redoStack = ArrayDeque<CanvasAction>()

    val canUndo: Boolean
        get() = undoStack.isNotEmpty()

    val canRedo: Boolean
        get() = redoStack.isNotEmpty()

    fun recordAddStroke(stroke: InkStroke) {
        pushAction(CanvasAction.AddStroke(stroke))
    }

    fun recordEraseStrokes(
        erasedItems: List<IndexedStroke>,
        replacementStrokes: List<InkStroke> = emptyList()
    ) {
        if (erasedItems.isEmpty()) return
        pushAction(CanvasAction.EraseStrokes(erasedItems, replacementStrokes))
    }

    fun recordTranslateStrokes(strokeIds: Set<String>, dx: Float, dy: Float) {
        if (strokeIds.isEmpty() || (dx == 0f && dy == 0f)) return
        pushAction(CanvasAction.TranslateStrokes(strokeIds, dx, dy))
    }

    fun recordClearPage(previousStrokes: List<InkStroke>) {
        if (previousStrokes.isEmpty()) return
        pushAction(CanvasAction.ClearPage(previousStrokes))
    }

    private fun pushAction(action: CanvasAction) {
        if (undoStack.size >= maxCapacity) {
            undoStack.removeFirst()
        }
        undoStack.addLast(action)
        redoStack.clear()
    }

    /**
     * Executes undo operation on the current strokes list.
     * Returns the updated list of strokes, or the same list if undo is impossible.
     */
    fun undo(currentStrokes: List<InkStroke>): List<InkStroke> {
        if (undoStack.isEmpty()) return currentStrokes
        val action = undoStack.removeLast()
        redoStack.addLast(action)

        val updated = currentStrokes.toMutableList()
        when (action) {
            is CanvasAction.AddStroke -> {
                // Undo adding a stroke: remove the added stroke
                updated.removeAll { it.id == action.stroke.id }
            }
            is CanvasAction.EraseStrokes -> {
                // Undo precision slices first (remove replacement sub-strokes before restoring original)
                if (action.replacementStrokes.isNotEmpty()) {
                    val replacementIds = action.replacementStrokes.mapTo(HashSet()) { it.id }
                    updated.removeAll { it.id in replacementIds }
                }
                val sorted = action.erasedItems.sortedBy { it.index }
                for (item in sorted) {
                    val targetIndex = item.index.coerceIn(0, updated.size)
                    updated.add(targetIndex, item.stroke)
                }
            }
            is CanvasAction.TranslateStrokes -> {
                for (i in updated.indices) {
                    val s = updated[i]
                    if (s.id in action.strokeIds) {
                        updated[i] = s.copy(points = s.points.map { p -> p.copy(x = p.x - action.dx, y = p.y - action.dy) })
                    }
                }
            }
            is CanvasAction.ClearPage -> {
                // Undo clear page: restore all previously cleared strokes
                return action.previousStrokes
            }
        }
        return updated
    }

    /**
     * Executes redo operation on the current strokes list.
     * Returns the updated list of strokes, or the same list if redo is impossible.
     */
    fun redo(currentStrokes: List<InkStroke>): List<InkStroke> {
        if (redoStack.isEmpty()) return currentStrokes
        val action = redoStack.removeLast()
        undoStack.addLast(action)

        val updated = currentStrokes.toMutableList()
        when (action) {
            is CanvasAction.AddStroke -> {
                // Redo add stroke: append the stroke again
                updated.add(action.stroke)
            }
            is CanvasAction.EraseStrokes -> {
                // Redo erase strokes: remove originals and re-add precision slices if any
                val idsToRemove = action.erasedItems.map { it.stroke.id }.toSet()
                updated.removeAll { it.id in idsToRemove }
                if (action.replacementStrokes.isNotEmpty()) {
                    updated.addAll(action.replacementStrokes)
                }
            }
            is CanvasAction.TranslateStrokes -> {
                for (i in updated.indices) {
                    val s = updated[i]
                    if (s.id in action.strokeIds) {
                        updated[i] = s.copy(points = s.points.map { p -> p.copy(x = p.x + action.dx, y = p.y + action.dy) })
                    }
                }
            }
            is CanvasAction.ClearPage -> {
                // Redo clear page: clear all strokes
                return emptyList()
            }
        }
        return updated
    }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
    }
}
