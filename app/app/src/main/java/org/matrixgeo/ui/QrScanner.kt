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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.matrixgeo.R
import org.matrixgeo.matrix.PairingCode
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
    val currentOnCode by rememberUpdatedState(onCode)

    DisposableEffect(owner) {
        // Исполнитель живёт столько же, сколько привязка камеры: созданный вне
        // эффекта, после смены owner он достался бы новой привязке уже закрытым.
        val executor = Executors.newSingleThreadExecutor()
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
                    ContextCompat.getMainExecutor(context).execute { currentOnCode(code) }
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

    Surface(Modifier.fillMaxSize(), color = Color.Black) {
        Box(Modifier.safeDrawingPadding()) {
            AndroidView({ previewView }, Modifier.fillMaxSize())
            Text(
                "Наведите на QR-код собеседника",
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(24.dp),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
            )
            FilledTonalButton(
                onClick = onClose,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(24.dp),
            ) { Text("Отмена") }
        }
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
