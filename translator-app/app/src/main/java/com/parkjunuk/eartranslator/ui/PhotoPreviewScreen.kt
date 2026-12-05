package com.parkjunuk.eartranslator.ui

import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.parkjunuk.eartranslator.live.InterpreterController
import com.parkjunuk.eartranslator.live.PreviewGeometry
import com.parkjunuk.eartranslator.prefs.OneTouchMode

/**
 * The 1.0.13 viewfinder: the phone camera's live picture, full screen, with a shutter.
 *
 * This is the whole fix for "확인되지 않은 상태에서 사진 찍으니까": 📸 and 🔍 used to shoot the moment
 * they were pressed, so half the time the picture showed a bottle's edge or a blurry corner. Here
 * the user sees exactly what the camera sees, aims, and only then presses **촬영해서 설명 듣기** —
 * the still is taken from the same open camera and the answer follows in the same second.
 *
 * The picture is a [TextureView] laid out at the camera stream's own aspect ratio and turned by
 * [rotation] ([PreviewGeometry] works out both sizes), so nothing is stretched, and the top bar and
 * the shutter sit over it in the app's own light card style. [onAttach] hands the surface to the
 * camera; everything else is state from [InterpreterController].
 */
@Composable
internal fun PhotoPreviewDialog(
    action: InterpreterController.PhotoAction,
    oneTouch: OneTouchMode,
    ready: Boolean,
    shooting: Boolean,
    error: String?,
    streamWidth: Int,
    streamHeight: Int,
    rotation: Int,
    token: Long,
    onAttach: (SurfaceTexture, Int, Int) -> Unit,
    onShoot: () -> Unit,
    onClose: () -> Unit,
    onRetry: () -> Unit,
) {
    val attach by rememberUpdatedState(onAttach)
    Dialog(
        onDismissRequest = { if (!shooting) onClose() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clipToBounds(),
        ) {
            val viewWidth = constraints.maxWidth
            val viewHeight = constraints.maxHeight
            val density = LocalDensity.current

            // The live picture. It is built before the stream size is known (the camera needs the
            // surface to pick one), then resized and turned once the camera reports its size.
            val pictureModifier = if (streamWidth > 0 && streamHeight > 0) {
                val (preWidth, preHeight) = PreviewGeometry.layout(
                    viewWidth = viewWidth,
                    viewHeight = viewHeight,
                    bufferWidth = streamWidth,
                    bufferHeight = streamHeight,
                    rotationDegrees = rotation,
                )
                Modifier
                    .requiredSize(
                        with(density) { preWidth.toDp() },
                        with(density) { preHeight.toDp() },
                    )
                    .rotate(rotation.toFloat())
                    .align(Alignment.Center)
            } else {
                Modifier.fillMaxSize()
            }

            key(token) {
                AndroidView(
                    factory = { context ->
                        TextureView(context).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(
                                    surface: SurfaceTexture,
                                    width: Int,
                                    height: Int,
                                ) {
                                    if (width > 0 && height > 0) attach(surface, width, height)
                                }

                                override fun onSurfaceTextureSizeChanged(
                                    surface: SurfaceTexture,
                                    width: Int,
                                    height: Int,
                                ) = Unit

                                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

                                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                            }
                        }
                    },
                    modifier = pictureModifier,
                )
            }

            // Black above and below the picture, so white text is readable over a bright scene.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(160.dp)
                    .align(Alignment.TopCenter)
                    .background(Color.Black.copy(alpha = 0.45f)),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(230.dp)
                    .align(Alignment.BottomCenter)
                    .background(Color.Black.copy(alpha = 0.55f)),
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = when (action) {
                                InterpreterController.PhotoAction.ASK -> "📸 지금 보는 것 물어보기"
                                InterpreterController.PhotoAction.ANALYZE -> "🔍 정밀 사진 분석"
                            },
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "${oneTouch.chip} 모드 · 찍고 싶은 것을 화면 가운데에 두세요",
                            color = Color(0xFFCBD5E1),
                            fontSize = 11.5.sp,
                            modifier = Modifier.padding(top = 3.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        TextButton(
                            onClick = { if (!shooting) onClose() },
                            contentPadding = PaddingValues(0.dp),
                            modifier = Modifier.size(38.dp),
                        ) {
                            Text("✕", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Spacer(Modifier.weight(1f))

                if (!ready || error != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xCC101828))
                            .padding(18.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (error != null) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = error,
                                    color = Color.White,
                                    fontSize = 13.5.sp,
                                    textAlign = TextAlign.Center,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OutlinedLightButton("다시 시도", onRetry)
                                    OutlinedLightButton("닫기", onClose)
                                }
                            }
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = Color.White,
                                )
                                Spacer(Modifier.width(12.dp))
                                Text("카메라 여는 중…", color = Color.White, fontSize = 14.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                }

                Text(
                    text = if (ready) {
                        "화면에 보이는 그대로 찍힙니다. 초점이 맞을 때까지 잠깐 멈춰 주세요."
                    } else {
                        "카메라를 준비하고 있습니다."
                    },
                    color = Color(0xFFE2E8F0),
                    fontSize = 11.5.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))

                Button(
                    onClick = onShoot,
                    enabled = ready && !shooting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(58.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = EarPalette.Primary,
                        contentColor = Color.White,
                        disabledContainerColor = Color(0xFF334155),
                        disabledContentColor = Color(0xFFCBD5E1),
                    ),
                ) {
                    if (shooting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = Color.White,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("촬영 중…", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    } else {
                        Text(
                            text = when (action) {
                                InterpreterController.PhotoAction.ASK -> "촬영해서 설명 듣기"
                                InterpreterController.PhotoAction.ANALYZE -> "촬영해서 정밀 분석"
                            },
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                TextButton(
                    onClick = { if (!shooting) onClose() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("취소", color = Color(0xFFE2E8F0), fontSize = 13.sp)
                }
            }
        }
    }
}

/** A translucent, white-outlined button for the dark viewfinder (다시 시도 · 닫기). */
@Composable
private fun OutlinedLightButton(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, Color.White.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.10f))
            .padding(horizontal = 18.dp, vertical = 9.dp)
            .clickable(onClick = onClick),
    ) {
        Text(text, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}
