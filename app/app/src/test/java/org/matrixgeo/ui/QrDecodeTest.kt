package org.matrixgeo.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.matrixgeo.matrix.PairingCode
import org.matrixgeo.matrix.Role
import java.nio.ByteBuffer
import kotlin.random.Random

class QrDecodeTest {
    private val code = PairingCode(
        homeserver = "http://localhost:8008",
        userId = "@observer:matrix-geo.local",
        role = Role.OBSERVER,
        secret = ByteArray(PairingCode.SECRET_BYTES) { it.toByte() },
    )

    @Test
    fun codeIsReadFromPaddedFrameWithShortLastRow() {
        val frame = frame(code.toUri(), width = 640, height = 480, rowStride = 704)
        val text = decodeQr(ByteBuffer.wrap(frame), rowStride = 704, width = 640, height = 480)
        assertEquals(code, text?.let(PairingCode::parse))
    }

    @Test
    fun frameWithoutCodeGivesNull() {
        val noise = Random(1).nextBytes(640 * 480)
        assertNull(decodeQr(ByteBuffer.wrap(noise), rowStride = 640, width = 640, height = 480))
    }

    @Test
    fun truncatedBufferGivesNullInsteadOfCrash() {
        val frame = frame(code.toUri(), width = 640, height = 480, rowStride = 704)
        val cut = frame.copyOf(frame.size - 1)
        assertNull(decodeQr(ByteBuffer.wrap(cut), rowStride = 704, width = 640, height = 480))
    }

    /**
     * Кадр как от камеры: белый фон, код по 4 точки на модуль со сдвигом от края,
     * в хвостах строк за шириной кадра мусор, у последней строки хвоста нет.
     */
    private fun frame(text: String, width: Int, height: Int, rowStride: Int): ByteArray {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2))
        val scale = 4
        val left = 120
        val top = 80
        val garbage = Random(2)
        val bytes = ByteArray((height - 1) * rowStride + width) { garbage.nextInt().toByte() }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val mx = (x - left) / scale
                val my = (y - top) / scale
                val inside = x >= left && y >= top && mx < m.width && my < m.height
                val dark = inside && m[mx, my]
                bytes[y * rowStride + x] = if (dark) 0 else 0xFF.toByte()
            }
        }
        return bytes
    }
}
