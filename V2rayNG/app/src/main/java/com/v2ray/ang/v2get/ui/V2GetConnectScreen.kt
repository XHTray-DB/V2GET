package com.v2ray.ang.v2get.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.alpha
import com.v2ray.ang.core.AetherCore
import com.v2ray.ang.v2get.V2GetGuest
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.v2ray.ang.v2get.V2GetQuota
import com.v2ray.ang.v2get.V2GetSession
import kotlin.math.cos
import kotlin.math.sin

/**
 * The usage bar: for a guest the volume left (an ad adds to it), for an account the use of its quota.
 * It turns amber at 75% and red at 95%. An account without a quota shows the figure only.
 */
@Composable
fun DailyUsageBar(session: V2GetSession?, modifier: Modifier = Modifier) {
    if (session == null) return
    val guest = session.token.isEmpty()
    val limited = session.quotaBytes > 0
    val fraction by animateFloatAsState(V2GetQuota.usedFraction(session), tween(600), label = "usage")
    val color = when {
        fraction >= 0.95f -> Color(0xFFEF4444)
        fraction >= 0.75f -> Color(0xFFF59E0B)
        else -> V2G.Rose
    }
    GlassCard(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (guest) "حجم باقی‌مانده" else "حجم مصرفی",
                    fontSize = 14.sp, fontWeight = FontWeight.Bold, color = V2G.Ink,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    if (guest && limited) V2GetQuota.formatBytes(V2GetQuota.remainingBytes(session))
                    else if (limited) "${V2GetQuota.formatBytes(session.usedBytes)} / ${V2GetQuota.formatBytes(session.quotaBytes)}"
                    else V2GetQuota.formatBytes(session.usedBytes),
                    fontSize = 12.sp, fontFamily = V2G.Mono, color = V2G.Muted,
                )
            }
            if (limited) {
                Spacer(Modifier.height(10.dp))
                Box(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)).background(V2G.PinkSoft)) {
                    Box(Modifier.fillMaxWidth(fraction).height(10.dp).clip(RoundedCornerShape(5.dp)).background(color))
                }
                Spacer(Modifier.height(6.dp))
                if (!guest) {
                    Text(
                        "باقی‌مانده: ${V2GetQuota.formatBytes(V2GetQuota.remainingBytes(session))}",
                        fontSize = 11.sp, color = V2G.Muted,
                    )
                }
            }
            // A guest may watch an ad to get the day's quota back, a few times a day (the panel sets how many).
            val adContext = androidx.compose.ui.platform.LocalContext.current
            if (guest && V2GetGuest.adAvailable()) {
                Spacer(Modifier.height(12.dp))
                Box(
                    Modifier.fillMaxWidth().height(46.dp).clip(RoundedCornerShape(23.dp)).background(V2G.BrandBrush)
                        .clickable(role = Role.Button) {
                            adContext.startActivity(android.content.Intent(adContext, V2GetAdActivity::class.java))
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "تماشای تبلیغ و دریافت ${V2GetQuota.formatBytes(V2GetGuest.limitBytes())} حجم (${V2GetGuest.adResetsLeft()} بار امروز)",
                        color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

/**
 * The full-screen connection page: spinning rings with orbiting dots around a pulsing core, the percentage of the
 * connection in the middle, a progress bar under it, and a close button at the top that cancels the connection.
 * The percentage follows the real steps: servers tested, fastest path found, tunnel started, connected.
 */
@Composable
fun ConnectingOverlay(connection: V2GetConnection, phase: V2GetPhase, verifying: Boolean, detail: String, cycle: Int, onClose: () -> Unit) {
    // What the Aether core is doing: the first time it fetches the WARP keys, and the page must not be left meanwhile.
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    var coreStarting by remember { mutableStateOf(false) }
    var corePercent by remember { mutableStateOf(0) }
    var coreFirstRun by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            val snap = AetherCore.snapshot(appContext)
            coreStarting = snap.starting
            corePercent = snap.percent
            coreFirstRun = snap.firstRun
            kotlinx.coroutines.delay(250)
        }
    }
    val holdFirst = coreStarting && coreFirstRun
    BackHandler { if (!holdFirst) onClose() }
    val connected = connection == V2GetConnection.Connected && !verifying
    val infinite = rememberInfiniteTransition(label = "connecting")
    val spin by infinite.animateFloat(0f, 360f, infiniteRepeatable(tween(2600, easing = LinearEasing)), label = "spin")
    val pulse by infinite.animateFloat(0.92f, 1.08f, infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pulse")

    // The bar only goes forward within one attempt (a new attempt, after a server switch, starts it again).
    val peak = remember(cycle) { floatArrayOf(0f) }
    val raw = when {
        connected -> 1f
        connection == V2GetConnection.Connected -> 0.9f
        phase == V2GetPhase.RealPing -> 0.22f
        phase == V2GetPhase.Tcping -> 0.1f
        // Nothing measured yet: the account and the list are being prepared.
        peak[0] < 0.1f -> 0.03f
        // The tests are done and the tunnel is starting.
        else -> 0.3f
    }
    if (raw > peak[0]) peak[0] = raw
    val creep by animateFloatAsState(0.06f, tween(10_000, easing = LinearEasing), label = "creep")
    // While the core starts, its own progress (read from its log) fills the bar from 30% to 97%; the first time, the whole bar.
    if (coreStarting && !holdFirst) {
        val fromCore = 0.3f + 0.67f * corePercent / 100f
        if (fromCore > peak[0]) peak[0] = fromCore
    }
    val target = when {
        connected -> 1f
        holdFirst -> (corePercent / 100f).coerceIn(0.02f, 0.99f)
        else -> (peak[0] + (if (coreStarting) 0f else creep)).coerceAtMost(0.97f)
    }
    val progress by animateFloatAsState(target, tween(700), label = "progress")
    val label = when {
        connected -> "متصل شدید ✓"
        holdFirst -> "در حال دریافت کلید وارپ (فقط بار اول)…"
        coreStarting && corePercent >= 80 -> "در حال کامل شدن اتصال هسته…"
        connection == V2GetConnection.Connected -> "در حال تست عبور ترافیک و سرعت…"
        phase == V2GetPhase.Tcping -> "در حال بررسی سرورها…"
        phase == V2GetPhase.RealPing -> "در حال یافتن سریع‌ترین مسیر…"
        else -> "در حال برقراری اتصال امن…"
    }
    val ringA = if (connected) V2G.Green else V2G.Pink
    val ringB = if (connected) V2G.Green else V2G.Magenta

    Box(
        Modifier.fillMaxSize().v2getBackground()
            // The page covers the screen: taps do not reach what is under it.
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .safeDrawingPadding(),
    ) {
        // The close button: an X drawn by hand, so no icon library is needed.
        Box(
            Modifier.align(Alignment.TopStart).padding(16.dp).size(44.dp).alpha(if (holdFirst) 0f else 1f).clip(CircleShape)
                .background(V2G.Surface).clickable(enabled = !holdFirst, role = Role.Button, onClickLabel = "لغو اتصال", onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(16.dp)) {
                val w = 2.2.dp.toPx()
                drawLine(V2G.Ink, Offset(0f, 0f), Offset(size.width, size.height), w, StrokeCap.Round)
                drawLine(V2G.Ink, Offset(size.width, 0f), Offset(0f, size.height), w, StrokeCap.Round)
            }
        }

        Column(
            Modifier.fillMaxSize().padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
        ) {
            Box(Modifier.size(260.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val c = Offset(size.width / 2, size.height / 2)
                    fun ring(inset: Float, sweep: Float, angle: Float, width: Float, a: Color, b: Color) {
                        rotate(angle, c) {
                            drawArc(
                                brush = Brush.sweepGradient(listOf(a.copy(alpha = 0f), a, b), c),
                                startAngle = 0f, sweepAngle = sweep, useCenter = false,
                                topLeft = Offset(inset, inset), size = Size(size.width - 2 * inset, size.height - 2 * inset),
                                style = Stroke(width, cap = StrokeCap.Round),
                            )
                        }
                    }
                    // Three rings turning at different speeds and in different directions.
                    ring(4.dp.toPx(), 250f, spin, 6.dp.toPx(), ringA, ringB)
                    ring(26.dp.toPx(), 200f, -spin * 1.6f, 5.dp.toPx(), ringB, ringA)
                    ring(48.dp.toPx(), 150f, spin * 0.8f, 4.dp.toPx(), ringA, ringB)
                    // Dots orbiting on the outer ring.
                    val r = size.width / 2 - 4.dp.toPx()
                    for (i in 0 until 3) {
                        val ang = Math.toRadians((spin * 2f + i * 120f).toDouble())
                        drawCircle(ringA, 5.dp.toPx(), Offset(c.x + r * cos(ang).toFloat(), c.y + r * sin(ang).toFloat()))
                    }
                    // The pulsing core.
                    drawCircle(
                        Brush.radialGradient(listOf(ringA.copy(alpha = 0.55f), ringB.copy(alpha = 0f)), c, 60.dp.toPx() * pulse),
                        60.dp.toPx() * pulse, c,
                    )
                }
                Text("${(progress * 100).toInt()}٪".let { toPersianDigits(it) }, fontSize = 38.sp, fontWeight = FontWeight.Black, color = V2G.Ink)
            }
            Spacer(Modifier.height(28.dp))
            Text(label, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = V2G.Ink, textAlign = TextAlign.Center)
            if (detail.isNotEmpty() && !connected) {
                Spacer(Modifier.height(4.dp))
                Text(detail, fontSize = 12.sp, color = V2G.Muted, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(18.dp))
            Box(Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(6.dp)).background(V2G.PinkSoft)) {
                Box(
                    Modifier.fillMaxWidth(progress).height(12.dp).clip(RoundedCornerShape(6.dp))
                        .background(Brush.horizontalGradient(listOf(ringA, ringB))),
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                if (holdFirst) "لطفاً صبر کنید؛ این مرحله فقط بار اول انجام می‌شود" else "برای لغو، دکمه ✕ را بزنید",
                fontSize = 11.sp, color = V2G.Muted, textAlign = TextAlign.Center,
            )
        }
    }
}

private fun toPersianDigits(text: String): String =
    text.map { if (it in '0'..'9') ('۰' + (it - '0')) else it }.joinToString("")
