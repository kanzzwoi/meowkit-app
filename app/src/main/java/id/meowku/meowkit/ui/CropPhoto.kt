package id.meowku.meowkit.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import id.meowku.meowkit.render.CropTransform
import id.meowku.meowkit.render.VideoExporter
import id.meowku.meowkit.render.cropRectForTransform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Crop foto per slot ala templateviral: geser (drag) + zoom (pinch)
 * di dalam bingkai rasio template, simpan hasil crop sebagai file cache
 * yang kemudian dipakai preview + export menggantikan foto slot itu.
 */
@Composable
fun CropPhotoDialog(
    uri: Uri,
    frameAspect: Float,
    onDismiss: () -> Unit,
    onCropped: (Uri) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bitmap by remember(uri) { mutableStateOf<Bitmap?>(null) }
    var transform by remember(uri) { mutableStateOf(CropTransform()) }
    var saving by remember(uri) { mutableStateOf(false) }
    var error by remember(uri) { mutableStateOf<String?>(null) }

    LaunchedEffect(uri) {
        bitmap = try {
            withContext(Dispatchers.IO) { VideoExporter.decodePhoto(context, uri) }
        } catch (e: Exception) {
            error = "Foto tidak bisa dibaca untuk di-crop."
            null
        }
    }

    Dialog(onDismissRequest = { if (!saving) onDismiss() }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(Mk.Bg)
                .border(2.dp, Mk.Ink, RoundedCornerShape(18.dp))
                .padding(16.dp)
        ) {
            Text("Crop foto", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Mk.Ink)
            Spacer(Modifier.height(4.dp))
            Text(
                "Geser untuk memindah, cubit untuk zoom. Yang di dalam bingkai " +
                    "itu yang tampil di video.",
                fontSize = 12.sp, color = Mk.Muted
            )
            Spacer(Modifier.height(12.dp))

            val bmp = bitmap
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(frameAspect.coerceIn(0.45f, 1.8f))
                    .clip(RoundedCornerShape(14.dp))
                    .background(Mk.Ink)
                    .border(2.dp, Mk.Ink, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) {
                if (bmp == null) {
                    if (error == null) CircularProgressIndicator(color = Mk.Accent)
                    else Text(error!!, color = Mk.Accent, fontSize = 13.sp)
                } else {
                    // Foto ditampilkan cover-fit lalu di-zoom/digeser user.
                    // Transform yang sama dipakai cropRectForTransform saat simpan.
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Foto yang di-crop",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = transform.scale
                                scaleY = transform.scale
                                translationX = -transform.panX * size.width * transform.scale
                                translationY = -transform.panY * size.height * transform.scale
                            }
                            .pointerInput(uri) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    val frameW = size.width.toFloat().coerceAtLeast(1f)
                                    val frameH = size.height.toFloat().coerceAtLeast(1f)
                                    transform = CropTransform(
                                        scale = transform.scale * zoom,
                                        panX = transform.panX -
                                            pan.x / (frameW * transform.scale),
                                        panY = transform.panY -
                                            pan.y / (frameH * transform.scale)
                                    ).clamped()
                                }
                            }
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CropButton("Reset", Modifier.weight(1f), enabled = bmp != null && !saving) {
                    transform = CropTransform()
                }
                CropButton("Batal", Modifier.weight(1f), enabled = !saving) { onDismiss() }
                CropButton(
                    if (saving) "Menyimpan…" else "Simpan",
                    Modifier.weight(1f),
                    accent = true,
                    enabled = bmp != null && !saving
                ) {
                    val source = bmp ?: return@CropButton
                    saving = true
                    scope.launch {
                        try {
                            val outUri = withContext(Dispatchers.IO) {
                                val rect = cropRectForTransform(
                                    source.width, source.height, frameAspect, transform
                                )
                                val cropped = Bitmap.createBitmap(
                                    source, rect.left, rect.top, rect.width, rect.height
                                )
                                val dir = File(context.cacheDir, "crop").apply { mkdirs() }
                                val file = File(dir, "crop-${System.currentTimeMillis()}.jpg")
                                FileOutputStream(file).use { out ->
                                    cropped.compress(Bitmap.CompressFormat.JPEG, 92, out)
                                }
                                if (cropped !== source) cropped.recycle()
                                Uri.fromFile(file)
                            }
                            onCropped(outUri)
                        } catch (e: Exception) {
                            error = "Crop gagal disimpan, coba lagi."
                            saving = false
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CropButton(
    label: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (accent && enabled) Mk.Accent else Mk.Surface)
            .border(2.dp, Mk.Ink, RoundedCornerShape(12.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(vertical = 11.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = if (enabled) Mk.Ink else Mk.Faint
        )
    }
}
