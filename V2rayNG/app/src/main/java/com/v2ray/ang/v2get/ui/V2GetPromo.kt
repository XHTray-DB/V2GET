package com.v2ray.ang.v2get.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.v2ray.ang.handler.MmkvManager

/** Which paid-plan banner is shown: the one of every third entry into the app, or the one in place of a connection that cannot start. */
enum class PromoKind { BANNER, BLOCKED }

/** The words of the paid-plan banner live here: change the list to change what the banner promises. */
object V2GetPromoText {
    const val TITLE = "پلن پولی V2GET"
    const val SUBTITLE = "اینترنت بدون محدودیت، بدون تبلیغ"
    val POINTS = listOf(
        "حذف کامل تبلیغات",
        "افزایش سرعت تا حداکثر",
        "حجم بدون محدودیت",
        "پشتیبانی اختصاصی",
    )
    const val BLOCKED = "زمان اتصال رایگان شما تمام شد. برای اتصال بعدی دوباره تبلیغ ببینید، یا اشتراک بخرید."
    const val BUY = "خرید اشتراک"
}

/** Counts the entries into the app: the banner is due on every third one (3rd, 6th, 9th ...). */
object V2GetPromoCounter {
    private const val KEY = "V2GET_PROMO_ENTRIES"
    const val EVERY = 3L

    @Synchronized
    fun entryDue(): Boolean {
        val n = MmkvManager.decodeSettingsLong(KEY, 0L) + 1L
        MmkvManager.encodeSettings(KEY, n)
        return n % EVERY == 0L
    }
}

@Composable
fun V2GetPromoDialog(kind: PromoKind, onBuy: () -> Unit, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Box(
                Modifier.padding(horizontal = 20.dp).fillMaxWidth()
                    .clip(RoundedCornerShape(30.dp)).background(V2G.BrandBrush),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 58.dp, bottom = 26.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("👑", fontSize = 44.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(V2GetPromoText.TITLE, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Black, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        V2GetPromoText.SUBTITLE, color = Color.White.copy(alpha = 0.9f), fontSize = 13.sp,
                        fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                    )
                    if (kind == PromoKind.BLOCKED) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            V2GetPromoText.BLOCKED, color = Color.White, fontSize = 13.sp, textAlign = TextAlign.Center,
                            modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.18f)).padding(12.dp),
                        )
                    }
                    Spacer(Modifier.height(18.dp))
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color.White.copy(alpha = 0.16f)).padding(16.dp),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                    ) {
                        V2GetPromoText.POINTS.forEach { point ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier.size(22.dp).clip(CircleShape).background(Color.White),
                                    contentAlignment = Alignment.Center,
                                ) { Text("✓", color = V2G.Rose, fontSize = 13.sp, fontWeight = FontWeight.Black) }
                                Spacer(Modifier.width(10.dp))
                                Text(point, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    Spacer(Modifier.height(22.dp))
                    BuyButton(onBuy)
                }
                // The X: drawn by hand, at the top corner; it only closes the banner.
                Box(
                    Modifier.align(Alignment.TopStart).padding(14.dp).size(40.dp).clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.22f))
                        .clickable(role = Role.Button, onClickLabel = "بستن", onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.size(14.dp)) {
                        val w = 2.4.dp.toPx()
                        drawLine(Color.White, Offset(0f, 0f), Offset(size.width, size.height), w, StrokeCap.Round)
                        drawLine(Color.White, Offset(size.width, 0f), Offset(0f, size.height), w, StrokeCap.Round)
                    }
                }
            }
        }
    }
}

/** The buy button: it grows a little under a finger or a mouse pointer (hover and press). */
@Composable
private fun BuyButton(onBuy: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.96f else if (hovered) 1.05f else 1f, tween(140), label = "buy")
    Box(
        Modifier.fillMaxWidth().height(56.dp).scale(scale).clip(RoundedCornerShape(28.dp))
            .background(if (hovered || pressed) Color(0xFFFFF3C4) else Color.White)
            .hoverable(source)
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onBuy),
        contentAlignment = Alignment.Center,
    ) {
        Text(V2GetPromoText.BUY, color = V2G.Rose, fontSize = 17.sp, fontWeight = FontWeight.Black)
    }
}
