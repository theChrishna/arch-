package com.instanthotspot.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat

@Composable
fun WebcamScreen(
    autoStartToken: Long = 0L,
    remoteStopToken: Long = 0L,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val streamer = remember { WebcamStreamer(context) }
    val isStreaming by streamer.isStreaming.collectAsState()
    val status by streamer.status.collectAsState()
    val stats by streamer.statsText.collectAsState()
    val bleState by com.instanthotspot.ble.BleStateBus.state.collectAsState()

    var host by remember { mutableStateOf(streamer.loadSavedHost()) }
    var portText by remember { mutableStateOf(streamer.loadSavedPort().toString()) }
    var useFront by remember { mutableStateOf(false) }
    var fullHd by remember { mutableStateOf(false) }
    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    fun currentDisplayRotationDegrees(): Int {
        val wm = context.getSystemService(WindowManager::class.java)
        @Suppress("DEPRECATION")
        return when (wm?.defaultDisplay?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    fun currentPort(): Int = portText.toIntOrNull() ?: WebcamStreamer.DEFAULT_PORT

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPerm = granted
        if (granted) {
            streamer.start(host, currentPort(), useFront, fullHd, currentDisplayRotationDegrees())
        }
    }

    LaunchedEffect(bleState.macEndpointHost) {
        val h = bleState.macEndpointHost
        if (!h.isNullOrBlank() && !isStreaming) {
            host = h
        }
    }

    LaunchedEffect(autoStartToken) {
        if (autoStartToken > 0L && !isStreaming) {
            val liveHost = bleState.macEndpointHost?.takeIf { it.isNotBlank() } ?: host
            host = liveHost
            if (hasCameraPerm) {
                streamer.start(liveHost, currentPort(), useFront, fullHd, currentDisplayRotationDegrees())
            } else {
                permLauncher.launch(Manifest.permission.CAMERA)
            }
        }
    }

    LaunchedEffect(remoteStopToken) {
        if (remoteStopToken > 0L && isStreaming) {
            streamer.stop()
        }
    }

    DisposableEffect(Unit) {
        onDispose { streamer.stop() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Mac Webcam",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            TextButton(onClick = {
                streamer.stop()
                onBack()
            }) {
                Text("Back")
            }
        }

        Text(
            text = "Enable 'Phone webcam (OBS feed)' on your Mac first, then tap Start.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = host,
                onValueChange = { host = it },
                label = { Text("Mac IP") },
                singleLine = true,
                enabled = !isStreaming,
                modifier = Modifier.weight(1.5f),
            )
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                label = { Text("Port") },
                singleLine = true,
                enabled = !isStreaming,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(0.9f),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = {
                    useFront = !useFront
                    if (isStreaming) {
                        streamer.stop()
                        streamer.start(host, currentPort(), useFront, fullHd, currentDisplayRotationDegrees())
                    }
                },
                modifier = Modifier.weight(1f),
            ) {
                Text(if (useFront) "Camera: Front" else "Camera: Back", maxLines = 1)
            }
            OutlinedButton(
                onClick = {
                    fullHd = !fullHd
                    if (isStreaming) {
                        streamer.stop()
                        streamer.start(host, currentPort(), useFront, fullHd, currentDisplayRotationDegrees())
                    }
                },
                modifier = Modifier.weight(1f),
            ) {
                Text(if (fullHd) "1080p · 30 fps" else "720p · 30 fps", maxLines = 1)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                streamer.setPreviewTexture(st)
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                streamer.setPreviewTexture(null)
                                return true
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (!isStreaming) {
                Text(
                    text = "Camera off",
                    color = Color.White.copy(alpha = 0.75f),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Button(
            onClick = {
                if (isStreaming) {
                    streamer.stop()
                } else if (hasCameraPerm) {
                    streamer.start(host, currentPort(), useFront, fullHd, currentDisplayRotationDegrees())
                } else {
                    permLauncher.launch(Manifest.permission.CAMERA)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (isStreaming) "Stop Webcam" else "Start Webcam")
        }

        Text(
            text = "Status: $status",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
        )
        Text(
            text = "Stream: $stats",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
