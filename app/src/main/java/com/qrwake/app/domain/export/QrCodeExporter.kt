package com.qrwake.app.domain.export

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.qrwake.app.domain.model.ExportResult
import com.qrwake.app.domain.model.OneTimeQrSecret
import com.qrwake.app.domain.model.QrExporter
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Generates crisp ZXing QR bitmaps and exports printable unlock-key cards as PNG or PDF.
 *
 * The plaintext QR payload is only ever held in memory during generation/rendering; exported
 * artifacts go to MediaStore (API 29+) or app-private filesDir/exports via FileProvider (API 26-28).
 */
class QrCodeExporter : QrExporter {

    override fun generateQrBitmap(payload: String, sizePx: Int): Bitmap {
        require(payload.isNotEmpty()) { "QR payload must not be empty" }
        val targetSize = sizePx.coerceAtLeast(MIN_QR_SIZE_PX)

        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.H,
            EncodeHintType.MARGIN to QR_MARGIN_MODULES,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(
            payload,
            BarcodeFormat.QR_CODE,
            targetSize,
            targetSize,
            hints
        )
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }

    override fun exportPng(context: Context, secret: OneTimeQrSecret): ExportResult {
        var card: Bitmap? = null
        return try {
            card = renderPngCard(secret)
            val fileName = buildFileName(secret, "png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                savePngToMediaStore(context, card, fileName)
            } else {
                saveBitmapToAppStorage(context, card, fileName)
            }
        } catch (t: Throwable) {
            ExportResult.Error(t.message ?: "Failed to export PNG")
        } finally {
            card?.recycle()
        }
    }

    override fun exportPdf(context: Context, secret: OneTimeQrSecret): ExportResult {
        val document = PdfDocument()
        return try {
            val pageInfo = PdfDocument.PageInfo.Builder(PDF_PAGE_WIDTH, PDF_PAGE_HEIGHT, 1).create()
            val page = document.startPage(pageInfo)
            try {
                drawPdfPoster(page.canvas, secret)
            } finally {
                document.finishPage(page)
            }

            val fileName = buildFileName(secret, "pdf")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                savePdfToMediaStore(context, document, fileName)
            } else {
                savePdfToAppStorage(context, document, fileName)
            }
        } catch (t: Throwable) {
            ExportResult.Error(t.message ?: "Failed to export PDF")
        } finally {
            document.close()
        }
    }

    override fun createShareIntent(
        context: Context,
        uriString: String,
        mimeType: String,
        title: String
    ): Intent {
        val uri = Uri.parse(uriString)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TITLE, title)
            clipData = ClipData.newRawUri(title, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, title).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // PNG card rendering (1200 x 1560)
    // ---------------------------------------------------------------------------------------------

    private fun renderPngCard(secret: OneTimeQrSecret): Bitmap {
        val card = Bitmap.createBitmap(PNG_CARD_WIDTH, PNG_CARD_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(card)
        canvas.drawColor(Color.WHITE)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = COLOR_INK
            pathEffect = DashPathEffect(floatArrayOf(18f, 14f), 0f)
        }
        canvas.drawRoundRect(
            RectF(36f, 36f, PNG_CARD_WIDTH - 36f, PNG_CARD_HEIGHT - 36f),
            28f,
            28f,
            borderPaint
        )

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK
            textSize = 56f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "QuakeUp — Alarm Unlock Key",
            centerX = PNG_CARD_WIDTH / 2f,
            baselineY = 148f,
            paint = titlePaint,
            maxWidth = PNG_CARD_WIDTH - 200f,
            minTextSize = 34f
        )

        val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_BODY
            textSize = 34f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "Account: ${secret.username}  •  Key #v${secret.keyVersion}",
            centerX = PNG_CARD_WIDTH / 2f,
            baselineY = 218f,
            paint = subtitlePaint,
            maxWidth = PNG_CARD_WIDTH - 180f,
            minTextSize = 24f
        )

        val qrBitmap = generateQrBitmap(secret.payload, PNG_QR_SIZE)
        val qrLeft = (PNG_CARD_WIDTH - PNG_QR_SIZE) / 2f
        val qrTop = 280f
        val qrFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = COLOR_FRAME
        }
        canvas.drawRect(
            RectF(qrLeft - 14f, qrTop - 14f, qrLeft + PNG_QR_SIZE + 14f, qrTop + PNG_QR_SIZE + 14f),
            qrFramePaint
        )
        val qrDrawPaint = Paint().apply {
            isFilterBitmap = false
            isAntiAlias = false
        }
        canvas.drawBitmap(qrBitmap, qrLeft, qrTop, qrDrawPaint)
        qrBitmap.recycle()

        val timestampPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 26f
            textAlign = Paint.Align.CENTER
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "Generated: ${formatTimestamp(secret.createdAt)}",
            centerX = PNG_CARD_WIDTH / 2f,
            baselineY = 1246f,
            paint = timestampPaint,
            maxWidth = PNG_CARD_WIDTH - 200f,
            minTextSize = 20f
        )

        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_FRAME
            strokeWidth = 2f
            pathEffect = DashPathEffect(floatArrayOf(10f, 10f), 0f)
        }
        canvas.drawLine(110f, 1288f, PNG_CARD_WIDTH - 110f, 1288f, dividerPaint)

        val instructionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_BODY
            textSize = 30f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "Print & stick far from your bed. Shown once only — old keys are invalid.",
            centerX = PNG_CARD_WIDTH / 2f,
            baselineY = 1364f,
            paint = instructionPaint,
            maxWidth = PNG_CARD_WIDTH - 140f,
            minTextSize = 20f
        )

        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 23f
            textAlign = Paint.Align.CENTER
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "Keep this key away from your bedside • Scan with QuakeUp to silence a ringing alarm",
            centerX = PNG_CARD_WIDTH / 2f,
            baselineY = 1446f,
            paint = footerPaint,
            maxWidth = PNG_CARD_WIDTH - 160f,
            minTextSize = 16f
        )

        return card
    }

    // ---------------------------------------------------------------------------------------------
    // PDF poster rendering (A4 595 x 842 points)
    // ---------------------------------------------------------------------------------------------

    private fun drawPdfPoster(canvas: Canvas, secret: OneTimeQrSecret) {
        canvas.drawColor(Color.WHITE)
        val centerX = PDF_PAGE_WIDTH / 2f

        // Dashed cut / tape border around the printable poster.
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f
            color = COLOR_INK
            pathEffect = DashPathEffect(floatArrayOf(7f, 5f), 0f)
        }
        canvas.drawRoundRect(RectF(24f, 24f, PDF_PAGE_WIDTH - 24f, PDF_PAGE_HEIGHT - 24f), 8f, 8f, borderPaint)

        // Corner tape markers.
        val tapePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE5E7EB.toInt()
            style = Paint.Style.FILL
        }
        val tapeSize = 34f
        val tapeInset = 36f
        canvas.drawRect(tapeInset, tapeInset, tapeInset + tapeSize, tapeInset + 12f, tapePaint)
        canvas.drawRect(PDF_PAGE_WIDTH - tapeInset - tapeSize, tapeInset, PDF_PAGE_WIDTH - tapeInset, tapeInset + 12f, tapePaint)
        canvas.drawRect(tapeInset, PDF_PAGE_HEIGHT - tapeInset - 12f, tapeInset + tapeSize, PDF_PAGE_HEIGHT - tapeInset, tapePaint)
        canvas.drawRect(PDF_PAGE_WIDTH - tapeInset - tapeSize, PDF_PAGE_HEIGHT - tapeInset - 12f, PDF_PAGE_WIDTH - tapeInset, PDF_PAGE_HEIGHT - tapeInset, tapePaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK
            textSize = 25f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "QuakeUp — Alarm Unlock Key",
            centerX = centerX,
            baselineY = 88f,
            paint = titlePaint,
            maxWidth = PDF_PAGE_WIDTH - 100f,
            minTextSize = 16f
        )

        val overlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 8.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
            letterSpacing = 0.12f
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "PRINTABLE WALL POSTER  •  ONE-TIME ALARM UNLOCK KEY",
            centerX = centerX,
            baselineY = 108f,
            paint = overlinePaint,
            maxWidth = PDF_PAGE_WIDTH - 110f,
            minTextSize = 6.5f
        )

        val accountPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK
            textSize = 16f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "Account: ${secret.username}",
            centerX = centerX,
            baselineY = 146f,
            paint = accountPaint,
            maxWidth = PDF_PAGE_WIDTH - 120f,
            minTextSize = 11f
        )

        val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_BODY
            textSize = 10.5f
            textAlign = Paint.Align.CENTER
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "Key #v${secret.keyVersion}  •  Generated: ${formatTimestamp(secret.createdAt)}",
            centerX = centerX,
            baselineY = 168f,
            paint = metaPaint,
            maxWidth = PDF_PAGE_WIDTH - 120f,
            minTextSize = 7.5f
        )

        val qrBitmap = generateQrBitmap(secret.payload, PDF_QR_SIZE)
        val qrLeft = ((PDF_PAGE_WIDTH - PDF_QR_SIZE) / 2).toFloat()
        val qrTop = 204f
        val qrFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f
            color = COLOR_FRAME
        }
        canvas.drawRect(
            RectF(qrLeft - 7f, qrTop - 7f, qrLeft + PDF_QR_SIZE + 7f, qrTop + PDF_QR_SIZE + 7f),
            qrFramePaint
        )
        val qrDrawPaint = Paint().apply {
            isFilterBitmap = false
            isAntiAlias = false
        }
        canvas.drawBitmap(qrBitmap, qrLeft, qrTop, qrDrawPaint)
        qrBitmap.recycle()

        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_FRAME
            strokeWidth = 0.8f
            pathEffect = DashPathEffect(floatArrayOf(4f, 4f), 0f)
        }
        canvas.drawLine(70f, 614f, PDF_PAGE_WIDTH - 70f, 614f, dividerPaint)

        val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK
            textSize = 10.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
            letterSpacing = 0.08f
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "HOW TO USE THIS WALL POSTER",
            centerX = centerX,
            baselineY = 642f,
            paint = headingPaint,
            maxWidth = PDF_PAGE_WIDTH - 110f,
            minTextSize = 8f
        )

        val instructions = listOf(
            "1. Print at full size and tape this poster on a wall far from your bed.",
            "2. When your alarm rings, open QuakeUp and scan this QR code to unlock it.",
            "3. Shown once only. Generating a new key immediately invalidates this poster."
        )
        val instructionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_BODY
            textSize = 10f
            textAlign = Paint.Align.CENTER
        }
        var baseline = 668f
        for (line in instructions) {
            drawFittedCenteredText(
                canvas = canvas,
                text = line,
                centerX = centerX,
                baselineY = baseline,
                paint = instructionPaint,
                maxWidth = PDF_PAGE_WIDTH - 96f,
                minTextSize = 7.5f
            )
            baseline += 23f
        }

        val warningPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 8.5f
            textAlign = Paint.Align.CENTER
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "Anyone who can scan this code can silence your alarm — keep it away from your bedside.",
            centerX = centerX,
            baselineY = 758f,
            paint = warningPaint,
            maxWidth = PDF_PAGE_WIDTH - 100f,
            minTextSize = 6.5f
        )

        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 8f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        drawFittedCenteredText(
            canvas = canvas,
            text = "QuakeUp offline alarm unlock poster  •  Key #v${secret.keyVersion}",
            centerX = centerX,
            baselineY = 792f,
            paint = footerPaint,
            maxWidth = PDF_PAGE_WIDTH - 110f,
            minTextSize = 6.5f
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Storage helpers
    // ---------------------------------------------------------------------------------------------

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun savePngToMediaStore(context: Context, bitmap: Bitmap, fileName: String): ExportResult {
        val resolver = context.contentResolver
        val relativePath = Environment.DIRECTORY_PICTURES + "/" + EXPORT_FOLDER
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_PNG)
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val uri = resolver.insert(collection, values)
            ?: return ExportResult.Error("Could not create image entry in MediaStore")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw IllegalStateException("PNG compression failed")
                }
            } ?: throw IllegalStateException("Could not open output stream for PNG export")

            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            val updated = resolver.update(uri, done, null, null)
            if (updated <= 0) {
                throw IllegalStateException("Failed to publish PNG in MediaStore")
            }
            return ExportResult.Success(
                uriString = uri.toString(),
                displayPath = "$relativePath/$fileName",
                mimeType = MIME_PNG
            )
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            return ExportResult.Error(t.message ?: "Failed to save PNG to MediaStore")
        }
    }

    private fun saveBitmapToAppStorage(context: Context, bitmap: Bitmap, fileName: String): ExportResult {
        val exportsDir = File(context.filesDir, EXPORT_DIR_NAME).apply { mkdirs() }
        val file = File(exportsDir, fileName)
        FileOutputStream(file).use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw IllegalStateException("PNG compression failed")
            }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return ExportResult.Success(
            uriString = uri.toString(),
            displayPath = file.absolutePath,
            mimeType = MIME_PNG
        )
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun savePdfToMediaStore(context: Context, document: PdfDocument, fileName: String): ExportResult {
        val resolver = context.contentResolver
        val relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + EXPORT_FOLDER
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, MIME_PDF)
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = resolver.insert(collection, values)
            ?: return ExportResult.Error("Could not create document entry in MediaStore")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                document.writeTo(out)
            } ?: throw IllegalStateException("Could not open output stream for PDF export")

            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            val updated = resolver.update(uri, done, null, null)
            if (updated <= 0) {
                throw IllegalStateException("Failed to publish PDF in MediaStore")
            }
            return ExportResult.Success(
                uriString = uri.toString(),
                displayPath = "$relativePath/$fileName",
                mimeType = MIME_PDF
            )
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            return ExportResult.Error(t.message ?: "Failed to save PDF to MediaStore")
        }
    }

    private fun savePdfToAppStorage(context: Context, document: PdfDocument, fileName: String): ExportResult {
        val exportsDir = File(context.filesDir, EXPORT_DIR_NAME).apply { mkdirs() }
        val file = File(exportsDir, fileName)
        FileOutputStream(file).use { out -> document.writeTo(out) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return ExportResult.Success(
            uriString = uri.toString(),
            displayPath = file.absolutePath,
            mimeType = MIME_PDF
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Drawing helpers
    // ---------------------------------------------------------------------------------------------

    private fun drawFittedCenteredText(
        canvas: Canvas,
        text: String,
        centerX: Float,
        baselineY: Float,
        paint: Paint,
        maxWidth: Float,
        minTextSize: Float
    ) {
        val originalSize = paint.textSize
        paint.textAlign = Paint.Align.LEFT
        var size = originalSize
        paint.textSize = size
        while (size > minTextSize && paint.measureText(text) > maxWidth) {
            size -= 1f
            paint.textSize = size
        }
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(text, centerX, baselineY, paint)
        paint.textSize = originalSize
    }

    private fun formatTimestamp(timestampMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timestampMs))

    private fun buildFileName(secret: OneTimeQrSecret, extension: String): String {
        val safeUser = secret.username.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "user" }
        return "quakeup_key_v${secret.keyVersion}_${safeUser}_${secret.createdAt}.$extension"
    }

    companion object {
        private const val EXPORT_FOLDER = "QuakeUp"
        private const val EXPORT_DIR_NAME = "exports"
        private const val MIME_PNG = "image/png"
        private const val MIME_PDF = "application/pdf"

        const val QR_MARGIN_MODULES = 4
        private const val MIN_QR_SIZE_PX = 64

        private const val PNG_CARD_WIDTH = 1200
        private const val PNG_CARD_HEIGHT = 1560
        private const val PNG_QR_SIZE = 880

        private const val PDF_PAGE_WIDTH = 595
        private const val PDF_PAGE_HEIGHT = 842
        private const val PDF_QR_SIZE = 380

        private const val COLOR_INK = 0xFF111827.toInt()
        private const val COLOR_BODY = 0xFF374151.toInt()
        private const val COLOR_MUTED = 0xFF6B7280.toInt()
        private const val COLOR_FRAME = 0xFFD1D5DB.toInt()
    }
}
