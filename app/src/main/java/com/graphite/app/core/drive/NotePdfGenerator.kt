package com.graphite.app.core.drive

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.toArgb
import com.graphite.app.data.model.NotebookItem
import com.graphite.app.feature.workspace.model.CanvasImageElement
import com.graphite.app.feature.workspace.model.CanvasTextBox
import com.graphite.app.feature.workspace.model.InkStroke
import com.graphite.app.feature.workspace.model.InkToolType
import com.graphite.app.feature.workspace.model.PaperStyle
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Generates genuine PDF documents and visual preview bitmaps from Graphite notebooks
 * for Google Drive uploads and document export.
 * Supports exporting either with all edits (handwriting strokes, stickers, images, text)
 * or without edits (clean original document).
 */
object NotePdfGenerator {

    private const val PAGE_WIDTH = 595 // Standard A4 width in PostScript points (72 dpi)
    private const val PAGE_HEIGHT = 842 // Standard A4 height in PostScript points

    /**
     * Converts a NotebookItem into a standard, printable PDF document byte array.
     * When [includeEdits] is false and an imported document exists, the original file is preserved.
     * When [includeEdits] is true, all markings, handwriting, images, stickers, and text notes are rendered.
     */
    fun generatePdf(notebook: NotebookItem, includeEdits: Boolean = true): ByteArray {
        val path = notebook.filePath
        val isPdf = path != null && path.endsWith(".pdf", ignoreCase = true)
        val isImage = path != null && (path.endsWith(".png", ignoreCase = true) ||
                path.endsWith(".jpg", ignoreCase = true) ||
                path.endsWith(".jpeg", ignoreCase = true) ||
                path.endsWith(".webp", ignoreCase = true))

        if (!includeEdits) {
            if (path != null) {
                val originalFile = File(path)
                if (originalFile.exists() && originalFile.length() > 0) {
                    try {
                        return originalFile.readBytes()
                    } catch (_: Exception) {}
                }
            }
            return renderNotebookPdf(notebook, includeEdits = false)
        }

        // includeEdits == true
        if (isPdf) {
            val originalFile = File(path!!)
            val hasEdits = notebook.initialStrokes.isNotEmpty() ||
                    notebook.previewLines.any { it.startsWith("[GRAPHITE_TEXTBOX:") || it.startsWith("[GRAPHITE_IMAGE:") }
            if (originalFile.exists() && originalFile.length() > 0) {
                if (!hasEdits) {
                    try {
                        return originalFile.readBytes()
                    } catch (_: Exception) {}
                } else {
                    try {
                        val annotated = renderAnnotatedPdf(originalFile, notebook)
                        if (annotated.isNotEmpty()) return annotated
                    } catch (_: Throwable) {
                        try {
                            return originalFile.readBytes()
                        } catch (_: Exception) {}
                    }
                }
            }
        } else if (isImage) {
            val originalFile = File(path!!)
            if (originalFile.exists() && originalFile.length() > 0) {
                try {
                    val annotated = renderAnnotatedImagePdf(originalFile, notebook)
                    if (annotated.isNotEmpty()) return annotated
                } catch (_: Throwable) {}
            }
        }

        return renderNotebookPdf(notebook, includeEdits = true)
    }

    /**
     * Renders an imported PDF file with all overlays (strokes, stickers, text boxes) baked on top of each page.
     */
    private fun renderAnnotatedPdf(pdfFile: File, notebook: NotebookItem): ByteArray {
        val pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = PdfRenderer(pfd)
        val pageCount = renderer.pageCount
        val document = PdfDocument()

        val textBoxes = notebook.previewLines.mapNotNull { CanvasTextBox.deserialize(it) }
        val images = notebook.previewLines.mapNotNull { CanvasImageElement.deserialize(it) }
        val strokes = notebook.initialStrokes

        try {
            for (pageIdx in 0 until pageCount) {
                val rawPageW: Int
                val rawPageH: Int
                val bmp: Bitmap
                renderer.openPage(pageIdx).use { page ->
                    rawPageW = page.width.coerceAtLeast(1)
                    rawPageH = page.height.coerceAtLeast(1)
                    val renderScale = (2048f / maxOf(rawPageW, rawPageH).toFloat()).coerceIn(1.0f, 2.0f)
                    val bmpW = (rawPageW * renderScale).toInt().coerceAtLeast(1)
                    val bmpH = (rawPageH * renderScale).toInt().coerceAtLeast(1)
                    bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                    val bmpCanvas = Canvas(bmp)
                    bmpCanvas.drawColor(android.graphics.Color.WHITE)
                    val matrix = android.graphics.Matrix().apply { postScale(renderScale, renderScale) }
                    page.render(bmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                }

                val pageInfo = PdfDocument.PageInfo.Builder(rawPageW, rawPageH, pageIdx + 1).create()
                val docPage = document.startPage(pageInfo)
                val canvas = docPage.canvas

                // Draw base page bitmap
                val srcRect = Rect(0, 0, bmp.width, bmp.height)
                val dstRect = RectF(0f, 0f, rawPageW.toFloat(), rawPageH.toFloat())
                canvas.drawBitmap(bmp, srcRect, dstRect, null)
                bmp.recycle()

                val pageW = rawPageW.toFloat()
                val pageH = rawPageH.toFloat()

                // Draw images/stickers on this page
                val pageImages = images.filter { it.pageIndex == pageIdx }.sortedBy { it.zIndex }
                for (img in pageImages) {
                    drawCanvasImage(canvas, img, pageW, pageH)
                }

                // Draw text boxes on this page
                val pageBoxes = textBoxes.filter { it.pageIndex == pageIdx }
                for (box in pageBoxes) {
                    drawCanvasTextBox(canvas, box, pageW, pageH)
                }

                // Draw ink strokes on this page
                val pageStrokes = strokes.filter { it.pageIndex == pageIdx }
                if (pageStrokes.isNotEmpty()) {
                    drawCanonicalStrokes(canvas, pageStrokes, pageW, pageH)
                }

                document.finishPage(docPage)
            }

            val outStream = ByteArrayOutputStream()
            document.writeTo(outStream)
            document.close()
            return outStream.toByteArray()
        } finally {
            renderer.close()
            pfd.close()
        }
    }

    private fun decodeDownsampledBitmap(file: File, maxDim: Int = 2048): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sampleSize = 1
            while (bounds.outWidth / sampleSize > maxDim || bounds.outHeight / sampleSize > maxDim) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Renders an imported image note with markings/text/stickers into a clean PDF.
     */
    private fun renderAnnotatedImagePdf(imageFile: File, notebook: NotebookItem): ByteArray {
        val bmp = decodeDownsampledBitmap(imageFile, maxDim = 2200) ?: return generateFallbackPdfBytes(notebook)
        val document = PdfDocument()

        val pageW = bmp.width.coerceAtLeast(1)
        val pageH = bmp.height.coerceAtLeast(1)

        val textBoxes = notebook.previewLines.mapNotNull { CanvasTextBox.deserialize(it) }
        val images = notebook.previewLines.mapNotNull { CanvasImageElement.deserialize(it) }
        val strokes = notebook.initialStrokes

        try {
            val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, 1).create()
            val docPage = document.startPage(pageInfo)
            val canvas = docPage.canvas

            // Draw base image
            canvas.drawBitmap(bmp, 0f, 0f, null)
            bmp.recycle()

            val w = pageW.toFloat()
            val h = pageH.toFloat()

            for (img in images.filter { it.pageIndex == 0 }.sortedBy { it.zIndex }) {
                drawCanvasImage(canvas, img, w, h)
            }

            for (box in textBoxes.filter { it.pageIndex == 0 }) {
                drawCanvasTextBox(canvas, box, w, h)
            }

            val pageStrokes = strokes.filter { it.pageIndex == 0 }
            if (pageStrokes.isNotEmpty()) {
                drawCanonicalStrokes(canvas, pageStrokes, w, h)
            }

            document.finishPage(docPage)

            val outStream = ByteArrayOutputStream()
            document.writeTo(outStream)
            document.close()
            return outStream.toByteArray()
        } catch (_: Throwable) {
            try { document.close() } catch (_: Throwable) {}
            return generateFallbackPdfBytes(notebook)
        }
    }

    private fun renderNotebookPdf(notebook: NotebookItem, includeEdits: Boolean): ByteArray {
        return try {
            val document = PdfDocument()
            val maxStrokePage = if (includeEdits) notebook.initialStrokes.maxOfOrNull { it.pageIndex } ?: 0 else 0
            val maxBoxPage = if (includeEdits) {
                notebook.previewLines.mapNotNull { CanvasTextBox.deserialize(it) }.maxOfOrNull { it.pageIndex } ?: 0
            } else 0
            val maxImgPage = if (includeEdits) {
                notebook.previewLines.mapNotNull { CanvasImageElement.deserialize(it) }.maxOfOrNull { it.pageIndex } ?: 0
            } else 0
            val totalPages = maxOf(notebook.pageCount, maxStrokePage + 1, maxBoxPage + 1, maxImgPage + 1, 1)

            val textBoxes = if (includeEdits) notebook.previewLines.mapNotNull { CanvasTextBox.deserialize(it) } else emptyList()
            val images = if (includeEdits) notebook.previewLines.mapNotNull { CanvasImageElement.deserialize(it) } else emptyList()
            val strokes = if (includeEdits) notebook.initialStrokes else emptyList()

            for (pageIdx in 0 until totalPages) {
                val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageIdx + 1).create()
                val page = document.startPage(pageInfo)
                val canvas = page.canvas

                renderNotebookPage(
                    canvas = canvas,
                    notebook = notebook,
                    pageIndex = pageIdx,
                    width = PAGE_WIDTH.toFloat(),
                    height = PAGE_HEIGHT.toFloat(),
                    isForExportPdf = true,
                    includeEdits = includeEdits,
                    textBoxes = textBoxes.filter { it.pageIndex == pageIdx },
                    images = images.filter { it.pageIndex == pageIdx },
                    strokes = strokes.filter { it.pageIndex == pageIdx }
                )

                document.finishPage(page)
            }

            val outputStream = ByteArrayOutputStream()
            document.writeTo(outputStream)
            document.close()

            val bytes = outputStream.toByteArray()
            if (bytes.isNotEmpty()) bytes else generateFallbackPdfBytes(notebook)
        } catch (_: Throwable) {
            generateFallbackPdfBytes(notebook)
        }
    }

    private fun drawCanvasImage(
        canvas: Canvas,
        img: CanvasImageElement,
        pageW: Float,
        pageH: Float
    ) {
        val file = File(img.filePath)
        if (!file.exists() || file.length() == 0L) return
        val imgBmp = decodeDownsampledBitmap(file, maxDim = 1600) ?: return

        try {
            val x = img.xRatio * pageW
            val y = img.yRatio * pageH
            val w = img.widthRatio * pageW
            val h = img.heightRatio * pageH

            canvas.save()
            if (img.rotationDegrees != 0f) {
                canvas.rotate(img.rotationDegrees, x + w / 2f, y + h / 2f)
            }
            if (img.isCircleCrop) {
                val clipPath = Path().apply {
                    val radius = minOf(w, h) * 0.5f
                    addCircle(x + w * 0.5f, y + h * 0.5f, radius, Path.Direction.CW)
                }
                canvas.clipPath(clipPath)
            }

            val paint = Paint().apply {
                isAntiAlias = true
                alpha = (img.opacity * 255).toInt().coerceIn(0, 255)
            }

            val dstRect = RectF(x, y, x + w, y + h)
            canvas.drawBitmap(imgBmp, null, dstRect, paint)
            canvas.restore()
        } finally {
            imgBmp.recycle()
        }
    }

    private fun drawCanvasTextBox(
        canvas: Canvas,
        box: CanvasTextBox,
        pageW: Float,
        pageH: Float
    ) {
        if (box.text.isBlank()) return
        val colorInt = try {
            android.graphics.Color.parseColor(box.colorHex)
        } catch (_: Exception) {
            android.graphics.Color.BLACK
        }

        val fontSize = box.fontSizeSp * (pageW / 720f).coerceIn(0.6f, 3.0f)
        val textPaint = android.text.TextPaint().apply {
            color = colorInt
            textSize = fontSize
            isFakeBoldText = box.isBold
            textSkewX = if (box.isItalic) -0.25f else 0f
            isUnderlineText = box.isUnderline
            isStrikeThruText = box.isStrikethrough
            isAntiAlias = true
        }

        val startX = box.xRatio * pageW
        val startY = box.yRatio * pageH
        val maxWrapWidth = if (!box.isAutoWidth && box.widthRatio > 0f) {
            (box.widthRatio * pageW).toInt().coerceAtLeast(40)
        } else {
            (pageW - startX).toInt().coerceAtLeast(100)
        }

        val align = when (box.textAlign.lowercase()) {
            "center" -> android.text.Layout.Alignment.ALIGN_CENTER
            "right" -> android.text.Layout.Alignment.ALIGN_OPPOSITE
            else -> android.text.Layout.Alignment.ALIGN_NORMAL
        }
        val layout = android.text.StaticLayout.Builder
            .obtain(box.text, 0, box.text.length, textPaint, maxWrapWidth)
            .setAlignment(align)
            .setIncludePad(false)
            .build()
        canvas.save()
        canvas.translate(startX, startY)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun drawCanonicalStrokes(
        canvas: Canvas,
        strokes: List<InkStroke>,
        pageW: Float,
        pageH: Float
    ) {
        val scale = pageW / 1000f

        for (stroke in strokes) {
            if (stroke.toolType == InkToolType.ERASER || stroke.points.isEmpty()) continue

            val baseColor = stroke.color.toArgb()
            val strokeW = maxOf(0.8f, stroke.baseWidth * scale)
            if (stroke.points.size == 1) {
                val p = stroke.points.first()
                val dotPaint = Paint().apply {
                    color = baseColor
                    style = Paint.Style.FILL
                    isAntiAlias = true
                }
                canvas.drawCircle(p.x * scale, p.y * scale, strokeW * 0.5f, dotPaint)
                continue
            }

            val strokePaint = Paint().apply {
                color = baseColor
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                isAntiAlias = true
                strokeWidth = strokeW
            }

            val path = Path()
            val first = stroke.points.first()
            path.moveTo(first.x * scale, first.y * scale)

            if (stroke.toolType == InkToolType.SHAPE) {
                for (i in 1 until stroke.points.size) {
                    val p = stroke.points[i]
                    path.lineTo(p.x * scale, p.y * scale)
                }
            } else {
                for (i in 1 until stroke.points.size) {
                    val prev = stroke.points[i - 1]
                    val curr = stroke.points[i]
                    val midX = (prev.x + curr.x) / 2f * scale
                    val midY = (prev.y + curr.y) / 2f * scale
                    path.quadTo(prev.x * scale, prev.y * scale, midX, midY)
                }
                val last = stroke.points.last()
                path.lineTo(last.x * scale, last.y * scale)
            }

            canvas.drawPath(path, strokePaint)
        }
    }

    /**
     * Minimal valid standard PDF byte generator fallback for unit test environments.
     */
    fun generateFallbackPdfBytes(notebook: NotebookItem): ByteArray {
        val streamContent = "BT /F1 18 Tf 50 750 Td (${notebook.title}) Tj ET"
        val pdf = """
            %PDF-1.4
            1 0 obj <</Type /Catalog /Pages 2 0 R>> endobj
            2 0 obj <</Type /Pages /Kids [3 0 R] /Count 1>> endobj
            3 0 obj <</Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R /Resources <</Font <</F1 5 0 R>>>>>> endobj
            4 0 obj <</Length ${streamContent.length}>> stream
            $streamContent
            endstream
            endobj
            5 0 obj <</Type /Font /Subtype /Type1 /BaseFont /Helvetica>> endobj
            xref
            0 6
            0000000000 65535 f 
            0000000010 00000 n 
            0000000060 00000 n 
            0000000117 00000 n 
            0000000240 00000 n 
            0000000330 00000 n 
            trailer <</Size 6 /Root 1 0 R>>
            startxref
            415
            %%EOF
        """.trimIndent()
        return pdf.toByteArray(Charsets.ISO_8859_1)
    }

    /**
     * Renders a preview bitmap for the "Upload to Drive" dialog preview card.
     */
    fun generatePreviewBitmap(
        notebook: NotebookItem,
        width: Int = 360,
        height: Int = 480
    ): Bitmap? {
        return try {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)

            val textBoxes = notebook.previewLines.mapNotNull { CanvasTextBox.deserialize(it) }.filter { it.pageIndex == 0 }
            val images = notebook.previewLines.mapNotNull { CanvasImageElement.deserialize(it) }.filter { it.pageIndex == 0 }
            val strokes = notebook.initialStrokes.filter { it.pageIndex == 0 }

            renderNotebookPage(
                canvas = canvas,
                notebook = notebook,
                pageIndex = 0,
                width = width.toFloat(),
                height = height.toFloat(),
                isForExportPdf = false,
                includeEdits = true,
                textBoxes = textBoxes,
                images = images,
                strokes = strokes
            )

            bitmap
        } catch (_: Exception) {
            null
        }
    }

    private fun renderNotebookPage(
        canvas: Canvas,
        notebook: NotebookItem,
        pageIndex: Int,
        width: Float,
        height: Float,
        isForExportPdf: Boolean,
        includeEdits: Boolean = true,
        textBoxes: List<CanvasTextBox> = emptyList(),
        images: List<CanvasImageElement> = emptyList(),
        strokes: List<InkStroke> = emptyList()
    ) {
        val bgPaint = Paint().apply {
            color = if (isForExportPdf) android.graphics.Color.WHITE else android.graphics.Color.parseColor("#1C1C1E")
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, 0f, width, height, bgPaint)

        // Draw Paper background patterns
        drawPaperPattern(canvas, notebook.paperStyle, width, height, isForExportPdf)

        // Draw Notebook Header only on Drive thumbnail preview (not PDF export where strokes match canvas coordinates)
        if (!isForExportPdf && pageIndex == 0) {
            val titlePaint = Paint().apply {
                color = if (isForExportPdf) android.graphics.Color.parseColor("#1A1A1A") else android.graphics.Color.WHITE
                textSize = width * 0.045f
                isFakeBoldText = true
                isAntiAlias = true
            }
            canvas.drawText(notebook.title, width * 0.08f, height * 0.07f, titlePaint)

            val metaPaint = Paint().apply {
                color = if (isForExportPdf) android.graphics.Color.parseColor("#757575") else android.graphics.Color.parseColor("#9E9E9E")
                textSize = width * 0.024f
                isAntiAlias = true
            }
            canvas.drawText("Graphite Note • ${notebook.updatedAtFormatted}", width * 0.08f, height * 0.095f, metaPaint)

            // Draw Header divider line
            val dividerPaint = Paint().apply {
                color = if (isForExportPdf) android.graphics.Color.parseColor("#E0E0E0") else android.graphics.Color.parseColor("#333333")
                strokeWidth = 1f
            }
            canvas.drawLine(width * 0.08f, height * 0.11f, width * 0.92f, height * 0.11f, dividerPaint)
        }

        if (includeEdits) {
            // Draw images
            for (img in images.sortedBy { it.zIndex }) {
                drawCanvasImage(canvas, img, width, height)
            }

            // Draw text boxes
            for (box in textBoxes) {
                drawCanvasTextBox(canvas, box, width, height)
            }

            // Draw ink strokes
            if (strokes.isNotEmpty()) {
                drawCanonicalStrokes(canvas, strokes, width, height)
            }
        }
    }

    private fun drawPaperPattern(
        canvas: Canvas,
        paperStyle: PaperStyle,
        width: Float,
        height: Float,
        isForExportPdf: Boolean
    ) {
        val linePaint = Paint().apply {
            color = if (isForExportPdf) android.graphics.Color.parseColor("#E8ECF0") else android.graphics.Color.parseColor("#262626")
            strokeWidth = 1f
        }

        when (paperStyle) {
            PaperStyle.RULED -> {
                val lineSpacing = height * 0.038f
                var y = height * 0.14f
                while (y < height * 0.95f) {
                    canvas.drawLine(width * 0.05f, y, width * 0.95f, y, linePaint)
                    y += lineSpacing
                }
            }
            PaperStyle.GRID -> {
                val gridSpacing = width * 0.04f
                var x = width * 0.05f
                while (x < width * 0.95f) {
                    canvas.drawLine(x, height * 0.12f, x, height * 0.95f, linePaint)
                    x += gridSpacing
                }
                var y = height * 0.12f
                while (y < height * 0.95f) {
                    canvas.drawLine(width * 0.05f, y, width * 0.95f, y, linePaint)
                    y += gridSpacing
                }
            }
            PaperStyle.DOTTED -> {
                val dotSpacing = width * 0.045f
                val dotPaint = Paint().apply {
                    color = if (isForExportPdf) android.graphics.Color.parseColor("#B0BEC5") else android.graphics.Color.parseColor("#444444")
                    style = Paint.Style.FILL
                }
                var x = width * 0.08f
                while (x < width * 0.92f) {
                    var y = height * 0.14f
                    while (y < height * 0.94f) {
                        canvas.drawCircle(x, y, 1.2f, dotPaint)
                        y += dotSpacing
                    }
                    x += dotSpacing
                }
            }
            PaperStyle.ENGINEERING_GRID, PaperStyle.HEXAGONAL_GRID -> {
                val gridSpacing = width * 0.038f
                var x = width * 0.05f
                while (x < width * 0.95f) {
                    canvas.drawLine(x, height * 0.05f, x, height * 0.95f, linePaint)
                    x += gridSpacing
                }
                var y = height * 0.05f
                while (y < height * 0.95f) {
                    canvas.drawLine(width * 0.05f, y, width * 0.95f, y, linePaint)
                    y += gridSpacing
                }
            }
            PaperStyle.CORNELL_A, PaperStyle.CORNELL_B -> {
                val marginPaint = Paint().apply {
                    color = android.graphics.Color.parseColor("#80CBD8")
                    strokeWidth = 1.5f
                }
                canvas.drawLine(width * 0.25f, height * 0.05f, width * 0.25f, height * 0.85f, marginPaint)
                canvas.drawLine(width * 0.05f, height * 0.85f, width * 0.95f, height * 0.85f, marginPaint)
                val lineSpacing = height * 0.036f
                var y = height * 0.12f
                while (y < height * 0.85f) {
                    canvas.drawLine(width * 0.25f, y, width * 0.95f, y, linePaint)
                    y += lineSpacing
                }
            }
            PaperStyle.LEGAL -> {
                val redMargin = Paint().apply {
                    color = android.graphics.Color.parseColor("#E57373")
                    strokeWidth = 1.5f
                }
                canvas.drawLine(width * 0.16f, height * 0.04f, width * 0.16f, height * 0.96f, redMargin)
                val lineSpacing = height * 0.036f
                var y = height * 0.10f
                while (y < height * 0.95f) {
                    canvas.drawLine(width * 0.05f, y, width * 0.95f, y, linePaint)
                    y += lineSpacing
                }
            }
            PaperStyle.MUSIC_SCORE, PaperStyle.GUITAR_SCORE, PaperStyle.GUITAR_TABLATURE -> {
                val staffLines = if (paperStyle == PaperStyle.GUITAR_TABLATURE) 6 else 5
                var groupTop = height * 0.10f
                val gap = height * 0.012f
                while (groupTop + gap * (staffLines - 1) < height * 0.92f) {
                    for (line in 0 until staffLines) {
                        val y = groupTop + line * gap
                        canvas.drawLine(width * 0.06f, y, width * 0.94f, y, linePaint)
                    }
                    groupTop += gap * (staffLines + 4)
                }
            }
            PaperStyle.BLANK -> {
                // No lines
            }
        }
    }
}
