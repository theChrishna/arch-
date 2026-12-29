package com.instanthotspot.app

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.hypot

@Composable
fun RemoteInputScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val client = remember { RemoteInputClient(context) }
    val discovered by client.discoveredEndpoint.collectAsState()
    val status by client.status.collectAsState()
    val warning by client.warning.collectAsState()
    val bleState by com.instanthotspot.ble.BleStateBus.state.collectAsState()

    var host by remember { mutableStateOf(client.loadSavedHost()) }
    var portText by remember { mutableStateOf(client.loadSavedPort().toString()) }
    var textToSend by remember { mutableStateOf("") }
    var sensitivity by remember { mutableStateOf(client.loadSensitivity()) }
    var showSpeedSlider by remember { mutableStateOf(false) }
    var multiPinchEnabled by remember { mutableStateOf(MultiPinchGestureDetector.loadEnabled(context)) }
    val latestSensitivity by rememberUpdatedState(sensitivity)
    val latestMultiPinchEnabled by rememberUpdatedState(multiPinchEnabled)
    val latestText by rememberUpdatedState(textToSend)
    val scope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        client.warmUp()
        client.startDiscovery()
        onDispose { client.close() }
    }

    LaunchedEffect(bleState.macEndpointHost, bleState.macEndpointPort) {
        val h = bleState.macEndpointHost
        if (!h.isNullOrBlank()) {
            host = h
            portText = bleState.macEndpointPort.toString()
            client.saveEndpoint(h, bleState.macEndpointPort)
        }
    }

    LaunchedEffect(discovered) {
        discovered?.let { (h, p) ->
            val currentIsIpv6 = host.contains(':')
            val discoveredIsIpv4 = !h.contains(':')
            if (host.isBlank() || (currentIsIpv6 && discoveredIsIpv4)) {
                host = h
                portText = p.toString()
                client.saveEndpoint(h, p)
            }
        }
    }

    fun currentPort(): Int = portText.toIntOrNull() ?: RemoteInputClient.DEFAULT_PORT
    val trackpadHeight = (LocalConfiguration.current.screenHeightDp * 0.8f).dp
    val pageScrollState = rememberScrollState()
    val railWidth = 22.dp

    // Outer container with touch-scroll DISABLED so 3/4-finger trackpad swipes can NEVER scroll the page.
    // Scrolling happens exclusively via the dedicated draggable scrollbar rail on the right edge.
    Row(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .verticalScroll(pageScrollState, enabled = false)
                .padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Mac Trackpad & Keyboard",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { showSpeedSlider = !showSpeedSlider }) {
                Text("${String.format(java.util.Locale.US, "%.1f", sensitivity)}×")
            }
            TextButton(onClick = onBack) {
                Text("Back")
            }
        }

        if (showSpeedSlider) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Trackpad speed",
                    style = MaterialTheme.typography.bodySmall,
                )
                Slider(
                    value = sensitivity,
                    onValueChange = {
                        sensitivity = it
                        client.saveSensitivity(it)
                    },
                    valueRange = RemoteInputClient.MIN_SENSITIVITY..RemoteInputClient.MAX_SENSITIVITY,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${String.format(java.util.Locale.US, "%.1f", sensitivity)}×",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = host,
                onValueChange = { host = it },
                label = { Text("Mac IP") },
                singleLine = true,
                modifier = Modifier.weight(1.5f),
            )
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                label = { Text("Port") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(0.9f),
            )
            Button(
                onClick = {
                    val p = currentPort()
                    client.saveEndpoint(host, p)
                    client.sendPing(host, p)
                },
            ) {
                Text("Ping", maxLines = 1)
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (discovered != null) {
                    "Auto-found: ${discovered!!.first}:${discovered!!.second} · $status"
                } else {
                    "Enable 'Remote trackpad & keyboard' on your Mac · $status"
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            val d = discovered
            if (d != null && (host.trim() != d.first || currentPort() != d.second)) {
                TextButton(
                    onClick = {
                        host = d.first
                        portText = d.second.toString()
                        client.saveEndpoint(d.first, d.second)
                    },
                ) {
                    Text("Use")
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "3/4-finger spread & pinch (Desktop / Apps)",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = multiPinchEnabled,
                onCheckedChange = { enabled ->
                    multiPinchEnabled = enabled
                    MultiPinchGestureDetector.saveEnabled(context, enabled)
                },
            )
        }

        // Trackpad surface:
        // - 1 finger: move / tap left-click / double-tap-and-hold to drag
        // - 2 fingers: drag scroll / tap right-click / pinch zoom (⌘=/⌘-)
        // - 3 or 4 fingers: swipe up/down/left/right (Mission Control, App Exposé, Spaces)
        //   + optional spread/pinch (Show Desktop / restore windows or Apps in Spotlight)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(trackpadHeight)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .pointerInput(host, portText) {
                    // Use density-independent thresholds (dp -> px) so phone & tablet feel identically responsive.
                    val scrollSensitivity = (2.8f / density).coerceIn(1.0f, 2.4f) * 1.1f
                    val tapThresholdPx = 6.dp.toPx()
                    val tapMaxMs = 260L
                    val doubleTapWindowMs = 280L
                    val doubleTapHoldMs = 150L
                    val swipeThresholdPx = 48.dp.toPx()
                    val pinchStepPx = 28.dp.toPx()
                    val multiCooldownMs = 280L
                    val multiPinchDetector = MultiPinchGestureDetector(
                        spreadThresholdPx = 30.dp.toPx(),
                        swipeVetoPx = 22.dp.toPx(),
                    )
                    var lastSingleTapUpMs = 0L
                    var lastMultiGestureMs = 0L

                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = false)
                        // Consume down immediately so dragging inside the trackpad never scrolls the outer page.
                        first.consume()
                        val downTime = System.currentTimeMillis()
                        val isSecondTapCandidate = (downTime - lastSingleTapUpMs) <= doubleTapWindowMs
                        var isDragging = false
                        var maxPointers = 1
                        var totalDist = 0f
                        var prev1 = first.position
                        var prevMid = first.position
                        var hadMid = false
                        var prevPinchDist = 0f
                        var pinchAccum = 0f
                        var didPinch = false
                        var prevMultiPositions = emptyMap<androidx.compose.ui.input.pointer.PointerId, Offset>()
                        var multiDeltaX = 0f
                        var multiDeltaY = 0f
                        var multiFired = false

                        try {
                            do {
                                val event = awaitPointerEvent()
                                val active = event.changes.filter { it.pressed }
                                if (active.size > maxPointers) maxPointers = active.size

                                // If a second finger touches during a drag, cleanly release first.
                                if (isDragging && maxPointers >= 2) {
                                    client.sendClick(host, currentPort(), RemoteInputClient.BUTTON_LEFT, RemoteInputClient.ACTION_UP)
                                    isDragging = false
                                }

                                if (active.size == 1 && maxPointers == 1) {
                                    val pos = active[0].position
                                    val sens = latestSensitivity
                                    val dx = (pos.x - prev1.x) * sens
                                    val dy = (pos.y - prev1.y) * sens
                                    totalDist += hypot(pos.x - prev1.x, pos.y - prev1.y)
                                    prev1 = pos

                                    if (isSecondTapCandidate && !isDragging) {
                                        val heldMs = System.currentTimeMillis() - downTime
                                        if (totalDist >= tapThresholdPx || heldMs >= doubleTapHoldMs) {
                                            client.sendClick(
                                                host,
                                                currentPort(),
                                                RemoteInputClient.BUTTON_LEFT,
                                                RemoteInputClient.ACTION_DOWN,
                                            )
                                            isDragging = true
                                        }
                                    }

                                    if (abs(dx) > 0.25f || abs(dy) > 0.25f) {
                                        client.sendMove(host, currentPort(), dx, dy)
                                    }
                                    active[0].consume()
                                } else if (active.size == 2 && maxPointers == 2) {
                                    val p0 = active[0].position
                                    val p1 = active[1].position
                                    val mid = Offset((p0.x + p1.x) / 2f, (p0.y + p1.y) / 2f)
                                    val span = hypot(p1.x - p0.x, p1.y - p0.y)

                                    if (hadMid) {
                                        val spanDelta = span - prevPinchDist
                                        val midDelta = hypot(mid.x - prevMid.x, mid.y - prevMid.y)
                                        totalDist += midDelta
                                        pinchAccum += spanDelta

                                        if (abs(pinchAccum) >= pinchStepPx) {
                                            val gesture = if (pinchAccum > 0f) {
                                                RemoteInputClient.GESTURE_PINCH_OUT
                                            } else {
                                                RemoteInputClient.GESTURE_PINCH_IN
                                            }
                                            client.sendGesture(host, currentPort(), gesture)
                                            pinchAccum = 0f
                                            didPinch = true
                                        } else if (!didPinch && abs(spanDelta) < midDelta * 1.4f + 4f) {
                                            val sdx = (mid.x - prevMid.x) * scrollSensitivity
                                            val sdy = (mid.y - prevMid.y) * scrollSensitivity
                                            if (abs(sdx) > 0.5f || abs(sdy) > 0.5f) {
                                                client.sendScroll(host, currentPort(), sdx, sdy)
                                            }
                                        }
                                    }
                                    prevMid = mid
                                    prevPinchDist = span
                                    hadMid = true
                                    active.forEach { it.consume() }
                                } else if (active.size >= 3) {
                                    // Track per-pointer deltas by PointerId so a 4th finger landing or
                                    // lifting unevenly NEVER teleports the centroid in the opposite direction.
                                    val currMap = active.associate { it.id to it.position }
                                    val now = System.currentTimeMillis()
                                    if (!multiFired && latestMultiPinchEnabled && now - lastMultiGestureMs >= multiCooldownMs) {
                                        val multiPinchAction = multiPinchDetector.onMultiPointerFrame(currMap)
                                        if (multiPinchAction != null) {
                                            client.sendMultiGesture(host, currentPort(), multiPinchAction)
                                            lastMultiGestureMs = now
                                            multiFired = true
                                        }
                                    }
                                    if (!multiFired && currMap.size == prevMultiPositions.size) {
                                        var sumDx = 0f
                                        var sumDy = 0f
                                        var matched = 0
                                        for ((id, pos) in currMap) {
                                            val prevPos = prevMultiPositions[id] ?: continue
                                            sumDx += (pos.x - prevPos.x)
                                            sumDy += (pos.y - prevPos.y)
                                            matched++
                                        }
                                        if (matched >= 3) {
                                            multiDeltaX += sumDx / matched
                                            multiDeltaY += sumDy / matched
                                            if (now - lastMultiGestureMs >= multiCooldownMs &&
                                                hypot(multiDeltaX, multiDeltaY) >= swipeThresholdPx
                                            ) {
                                                val gesture = if (abs(multiDeltaX) > abs(multiDeltaY)) {
                                                    if (multiDeltaX > 0f) RemoteInputClient.GESTURE_SWIPE_RIGHT
                                                    else RemoteInputClient.GESTURE_SWIPE_LEFT
                                                } else {
                                                    if (multiDeltaY > 0f) RemoteInputClient.GESTURE_SWIPE_DOWN
                                                    else RemoteInputClient.GESTURE_SWIPE_UP
                                                }
                                                client.sendGesture(host, currentPort(), gesture)
                                                lastMultiGestureMs = now
                                                multiFired = true
                                            }
                                        }
                                    }
                                    prevMultiPositions = currMap
                                    active.forEach { it.consume() }
                                }
                            } while (event.changes.any { it.pressed })
                        } finally {
                            multiPinchDetector.reset()
                            if (isDragging) {
                                client.sendClick(
                                    host,
                                    currentPort(),
                                    RemoteInputClient.BUTTON_LEFT,
                                    RemoteInputClient.ACTION_UP,
                                )
                                lastSingleTapUpMs = 0L
                            }
                        }

                        if (!isDragging && !didPinch && !multiFired && maxPointers <= 2) {
                            val now = System.currentTimeMillis()
                            val elapsed = now - downTime
                            if (totalDist < tapThresholdPx && elapsed < tapMaxMs) {
                                val btn = if (maxPointers >= 2) {
                                    RemoteInputClient.BUTTON_RIGHT
                                } else {
                                    RemoteInputClient.BUTTON_LEFT
                                }
                                client.sendClick(host, currentPort(), btn)
                                lastSingleTapUpMs = if (btn == RemoteInputClient.BUTTON_LEFT && !isSecondTapCandidate) {
                                    now
                                } else {
                                    0L
                                }
                            } else {
                                lastSingleTapUpMs = 0L
                            }
                        } else if (!isDragging) {
                            lastSingleTapUpMs = 0L
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (multiPinchEnabled) {
                    "1 finger: move · tap click · double-tap & hold drag\n2 fingers: scroll · tap right-click · pinch zoom\n3 or 4 fingers: swipes · spread Desktop · pinch Apps"
                } else {
                    "1 finger: move · tap click · double-tap & hold drag\n2 fingers: scroll · tap right-click · pinch zoom\n3 or 4 fingers: Mission Control · App Exposé · Spaces"
                },
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { client.sendClick(host, currentPort(), RemoteInputClient.BUTTON_LEFT) },
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
            ) {
                Text("Left Click")
            }
            OutlinedButton(
                onClick = { client.sendClick(host, currentPort(), RemoteInputClient.BUTTON_RIGHT) },
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
            ) {
                Text("Right Click")
            }
        }

        // Special keys row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            KeyChip("Esc") { client.sendKey(host, currentPort(), RemoteInputClient.KEY_ESCAPE) }
            KeyChip("Tab") { client.sendKey(host, currentPort(), RemoteInputClient.KEY_TAB) }
            RepeatableKeyChip(
                label = "⌫",
                onPress = {
                    client.sendKey(host, currentPort(), RemoteInputClient.KEY_DELETE)
                    val cur = latestText
                    if (cur.isNotEmpty()) {
                        val lastIdx = cur.offsetByCodePoints(cur.length, -1)
                        textToSend = cur.substring(0, lastIdx)
                    }
                },
                scope = scope,
            )
            KeyChip("⏎") { client.sendKey(host, currentPort(), RemoteInputClient.KEY_RETURN) }
            KeyChip("Space") { client.sendKey(host, currentPort(), RemoteInputClient.KEY_SPACE) }
            KeyChip("←") { client.sendKey(host, currentPort(), RemoteInputClient.KEY_LEFT) }
            KeyChip("↑") { client.sendKey(host, currentPort(), RemoteInputClient.KEY_UP) }
            KeyChip("↓") { client.sendKey(host, currentPort(), RemoteInputClient.KEY_DOWN) }
            KeyChip("→") { client.sendKey(host, currentPort(), RemoteInputClient.KEY_RIGHT) }
            KeyChip("⌘C") { client.sendKey(host, currentPort(), RemoteInputClient.KEY_C, RemoteInputClient.FLAG_CMD) }
            KeyChip("⌘V") { client.sendKey(host, currentPort(), RemoteInputClient.KEY_V, RemoteInputClient.FLAG_CMD) }
            KeyChip("⌘Z") { client.sendKey(host, currentPort(), RemoteInputClient.KEY_Z, RemoteInputClient.FLAG_CMD) }
        }

        // Live-streaming Unicode text box: text stays visible on the phone and
        // streams immediately to the Mac (diffed for backspace/autocorrect/emoji; never logged!).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = textToSend,
                onValueChange = { next ->
                    streamTextDiff(
                        prev = textToSend,
                        next = next,
                        onBackspaces = { count -> client.sendBackspaces(host, currentPort(), count) },
                        onInsert = { added -> client.sendText(host, currentPort(), added) },
                    )
                    textToSend = next
                },
                label = { Text("Live typing to Mac") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        client.sendKey(host, currentPort(), RemoteInputClient.KEY_RETURN)
                        textToSend = ""
                    },
                ),
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = {
                    val cur = textToSend
                    if (cur.isNotEmpty()) {
                        val count = cur.codePointCount(0, cur.length)
                        client.sendBackspaces(host, currentPort(), count)
                        textToSend = ""
                    }
                    client.clearWarning()
                },
                enabled = textToSend.isNotEmpty(),
            ) {
                Text("Clear", maxLines = 1)
            }
        }

        if (warning != null) {
            Text(
                text = "⚠ $warning",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 14.dp),
            )
        }
        } // end scrollable Column

        // Dedicated right-edge scrollbar rail (drag or tap to scroll page).
        VerticalScrollbarRail(
            scrollState = pageScrollState,
            scope = scope,
            modifier = Modifier
                .width(railWidth)
                .fillMaxHeight()
                .padding(vertical = 12.dp),
        )
    } // end Row
}

/**
 * Computes the minimal backspace + insert diff between [prev] and [next] without
 * splitting UTF-16 surrogate pairs (e.g. emoji). Supports live typing, backspace,
 * paste, and autocorrect replacements. Never logs text contents.
 */
private fun streamTextDiff(
    prev: String,
    next: String,
    onBackspaces: (Int) -> Unit,
    onInsert: (String) -> Unit,
) {
    if (prev == next) return
    val maxPrefix = minOf(prev.length, next.length)
    var commonLen = 0
    while (commonLen < maxPrefix && prev[commonLen] == next[commonLen]) {
        commonLen++
    }
    // Avoid splitting a UTF-16 surrogate pair across the boundary.
    if (commonLen > 0 && commonLen < prev.length && prev[commonLen - 1].isHighSurrogate() && prev[commonLen].isLowSurrogate()) {
        commonLen--
    } else if (commonLen > 0 && commonLen < next.length && next[commonLen - 1].isHighSurrogate() && next[commonLen].isLowSurrogate()) {
        commonLen--
    }

    val deletedCodePoints = if (commonLen < prev.length) prev.codePointCount(commonLen, prev.length) else 0
    if (deletedCodePoints > 0) {
        onBackspaces(deletedCodePoints)
    }
    if (commonLen < next.length) {
        onInsert(next.substring(commonLen))
    }
}

@Composable
private fun VerticalScrollbarRail(
    scrollState: androidx.compose.foundation.ScrollState,
    scope: kotlinx.coroutines.CoroutineScope,
    modifier: Modifier = Modifier,
) {
    var railHeightPx by remember { mutableIntStateOf(1) }
    val maxScroll = scrollState.maxValue
    val frac = if (maxScroll > 0) (scrollState.value.toFloat() / maxScroll.toFloat()).coerceIn(0f, 1f) else 0f
    val thumbFraction = if (maxScroll > 0) {
        (railHeightPx.toFloat() / (railHeightPx.toFloat() + maxScroll.toFloat())).coerceIn(0.18f, 0.7f)
    } else {
        1f
    }
    val thumbHeightPx = (railHeightPx * thumbFraction).roundToInt().coerceAtLeast(36)
    val maxThumbOffset = (railHeightPx - thumbHeightPx).coerceAtLeast(0)
    val thumbOffsetY = (maxThumbOffset * frac).roundToInt()

    fun scrollToY(y: Float) {
        if (maxScroll <= 0 || maxThumbOffset <= 0) return
        val targetFrac = ((y - thumbHeightPx / 2f) / maxThumbOffset.toFloat()).coerceIn(0f, 1f)
        val targetPx = (targetFrac * maxScroll).roundToInt()
        scope.launch { scrollState.scrollTo(targetPx) }
    }

    Box(
        modifier = modifier
            .onSizeChanged { railHeightPx = it.height.coerceAtLeast(1) }
            .pointerInput(maxScroll, railHeightPx) {
                detectTapGestures { offset -> scrollToY(offset.y) }
            }
            .pointerInput(maxScroll, railHeightPx) {
                detectVerticalDragGestures { change, _ ->
                    change.consume()
                    scrollToY(change.position.y)
                }
            },
        contentAlignment = Alignment.TopCenter,
    ) {
        // Track
        Box(
            modifier = Modifier
                .width(6.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(3.dp))
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        )
        // Draggable thumb
        Box(
            modifier = Modifier
                .offset { IntOffset(0, thumbOffsetY) }
                .width(8.dp)
                .height(with(androidx.compose.ui.platform.LocalDensity.current) { thumbHeightPx.toDp() })
                .clip(RoundedCornerShape(4.dp))
                .background(
                    if (maxScroll > 0) MaterialTheme.colorScheme.primary.copy(alpha = 0.8f)
                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                ),
        )
    }
}

@Composable
private fun KeyChip(label: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(label)
    }
}

@Composable
private fun RepeatableKeyChip(
    label: String,
    onPress: () -> Unit,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    val latestOnPress by rememberUpdatedState(onPress)
    Surface(
        shape = RoundedCornerShape(20.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                latestOnPress()
                val repeatJob = scope.launch {
                    delay(380L)
                    while (true) {
                        latestOnPress()
                        delay(55L)
                    }
                }
                try {
                    waitForUpOrCancellation()
                } finally {
                    repeatJob.cancel()
                }
            }
        },
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}
