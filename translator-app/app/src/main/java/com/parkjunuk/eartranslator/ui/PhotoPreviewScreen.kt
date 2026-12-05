package com.parkjunuk.eartranslator.ui

import androidx.camera.view.PreviewView
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.parkjunuk.eartranslator.live.InterpreterController
import com.parkjunuk.eartranslator.prefs.OneTouchMode
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * The 1.0.14 viewfinder: the phone camera's live picture, full screen, with a shutter.
 *
 * This is the whole fix for "확인되지 않은 상태에서 사진 찍으니까": 📸 and 🔍 used to shoot the moment
 * they were pressed, so half the time the picture showed a bottle's edge or a blurry corner. Here
 * the user sees what the camera sees, aims, and only then presses **촬영해서 설명 듣기** — the still
 * is taken from the same open camera and the answer follows in the same second.
 *
 * 1.0.14 draws the picture with a CameraX [PreviewView] instead of a bare `TextureView` turned by
 * `Modifier.rotate`. 1.0.13's picture came out lying on its side on the user's Galaxy: a
 * `TextureView` fed a camera buffer knows nothing of the sensor's quarter turn. `PreviewView`
 * applies the sensor orientation and the display rotation to its own surface, so the view needs no
 * rotation, no required size and no aspect arithmetic — it simply fills the screen and crops
 * (`FILL_CENTER`). What is left to this file is the aiming experience: a tap on the picture focuses
 * that spot (a ring marks it), a torch button lights a dark label, and the shutter keeps the three
 * states it had — waiting for the camera, shooting, and the error card with 다시 시도 · 닫기.
 */
@Composable
internal fun PhotoPreviewDialog(
    action: InterpreterController.PhotoAction,
    oneTouch: OneTouchMode,
    ready: Boolean,
    shooting: Boolean,
    error: String?,
    hasFlash: Boolean,
    torchOn: Boolean,
    token: Long,
    onAttach: (PreviewView) -> Unit,
    onFocus: (Float, Float) -> Unit,
    onTorch: () -> Unit,
    onShoot: () -> Unit,
    onClose: () -> Unit,
    onRetry: () -> Unit,
) {
    val attach by rememberUpdatedState(onAttach)
    val focus by rememberUpdatedState(onFocus)
    val density = LocalDensity.current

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
            // The live picture. CameraX turns the camera's buffer upright for the screen, so the
            // view is simply the whole window; nothing here depends on the stream's size.
            key(token) {
                AndroidView(
                    factory = { viewContext ->
                        PreviewView(viewContext).apply {
                            scaleType = PreviewView.ScaleType.FILL_CENTER
                            // A TextureView inside the dialog: the app's own controls are drawn
                            // over the picture in the same window, which a SurfaceView may fight.
                            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                            // The camera is bound once the view is really in the window, so the
                            // surface request CameraX makes is not dropped by a detached view.
                            awaitAttach { attach(this) }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Where the user last tapped to focus. A short white ring, gone in a second, the way a
            // camera app says "focusing here".
            var focusPoint by remember { mutableStateOf<Offset?>(null) }
            var focusTick by remember { mutableIntStateOf(0) }
            LaunchedEffect(focusTick) {
                if (focusPoint != null) {
                    delay(1_100)
                    focusPoint = null
                }
            }

            // The aiming surface: every tap that is not on a control focuses that spot of the
            // picture. The fractions are of the picture's own box, which is the whole window.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(ready, token) {
                        detectTapGestures { point ->
                            if (ready && size.width > 0 && size.height > 0) {
                                focusPoint = point
                                focusTick++
                                focus(
                                    point.x / size.width,
                                    point.y / size.height,
                                )
                            }
                        }
                    },
            )

            focusPoint?.let { point ->
                val ring = 34.dp
                val ringPx = with(density) { ring.toPx() }
                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                (point.x - ringPx / 2f).roundToInt(),
                                (point.y - ringPx / 2f).roundToInt(),
                            )
                        }
                        .size(ring)
                        .border(2.dp, Color.White.copy(alpha = 0.85f), CircleShape),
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
                    if (hasFlash) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(
                                    if (torchOn) Color(0xFFFBBF24) else Color.White.copy(alpha = 0.14f),
                                )
                                .clickable { onTorch() }
                                .semantics {
                                    contentDescription = if (torchOn) "조명 끄기" else "조명 켜기"
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "🔦",
                                fontSize = 16.sp,
                                color = if (torchOn) Color(0xFF111827) else Color.White,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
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
                        "화면을 탭하면 그곳에 초점을 맞춥니다 · 가운데 맞춘 것을 중심으로 조금 넓게 찍힙니다"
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

/** Runs [onAttached] once the view is in the window (now, if it already is). */
private fun View.awaitAttach(onAttached: () -> Unit) {
    if (isAttachedToWindow) {
        onAttached()
        return
    }
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            view.removeOnAttachStateChangeListener(this)
            onAttached()
        }

        override fun onViewDetachedFromWindow(view: View) = Unit
    })
}

/** A translucent, white-outlined button for the dark viewfinder (다시 시도 · 닫기). */@Composable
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
