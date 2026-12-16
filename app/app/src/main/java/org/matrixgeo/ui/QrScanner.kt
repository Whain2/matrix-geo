package org.matrixgeo.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.matrixgeo.matrix.PairingCode
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Кнопка сканера; разрешение на камеру спрашивается по нажатию, а не заранее. */
@Composable
fun ScanCodeButton(onCode: (PairingCode) -> Unit) {
    val context = LocalContext.current
    var scanning by rememberSaveable { mutableStateOf(false) }
    var denied by rememberSaveable { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        scanning = granted
        denied = !granted
    }
    if (scanning) {
        QrScanner(
            onCode = { code ->
                scanning = false
                onCode(code)
            },
            onClose = { scanning = false },
        )
        return
    }
    OutlinedButton(onClick = {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (granted) scanning = true else ask.launch(Manifest.permission.CAMERA)
    }) { Text("Сканировать QR-код") }
    if (denied) Text("Нет доступа к камере")
}

/**
 * Сканер кода связывания. Не каждая системная камера открывает ссылку со своей
 * схемой, часть показывает её текстом, поэтому код читается здесь же: CameraX
 * отдаёт кадры, ZXing ищет QR в яркостной плоскости кадра. Камера работает,
 * только пока сканер на экране.
 */
@Composable
fun QrScanner(onCode: (PairingCode) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context) }
    val done = remember { AtomicBoolean(false) }
    val executor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(owner) {
        // Камера отдаётся асинхронно. Если сканер закрыли раньше, привязывать её
        // нельзя: она осталась бы включённой до конца жизни экрана.
        var active = true
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!active) return@addListener
            val provider = future.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(executor) { image ->
                val text = image.use {
                    val luma = it.planes[0]
                    decodeQr(luma.buffer, luma.rowStride, it.width, it.height)
                }
                val code = text?.let(PairingCode::parse)
                if (code != null && done.compareAndSet(false, true)) {
                    ContextCompat.getMainExecutor(context).execute { onCode(code) }
                }
            }
            provider.unbindAll()
            provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            active = false
            if (future.isDone) future.get().unbindAll()
            executor.shutdown()
        }
    }

    Column {
        Text("Наведите камеру на QR-код на экране собеседника")
        AndroidView({ previewView }, Modifier.fillMaxWidth().aspectRatio(3f / 4f))
        OutlinedButton(onClick = onClose) { Text("Отмена") }
    }
}

private val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))

/**
 * Текст QR из яркостной плоскости кадра или null. В YUV_420_888 первая плоскость
 * и есть яркость, по байту на точку. Строки бывают выровнены, и rowStride больше
 * ширины: ширина данных задаётся по rowStride, а область поиска по ширине кадра.
 */
internal fun decodeQr(luma: ByteBuffer, rowStride: Int, width: Int, height: Int): String? {
    val bytes = ByteArray(luma.remaining()).also(luma::get)
    // У последней строки выравнивания может не быть, тогда буфер короче rowStride * height.
    if (bytes.size < (height - 1) * rowStride + width) return null
    val source = PlanarYUVLuminanceSource(bytes, rowStride, height, 0, 0, width, height, false)
    return try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text
    } catch (e: ReaderException) {
        null
    }
}
