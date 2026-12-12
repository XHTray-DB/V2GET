package com.v2ray.ang.v2get.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection

/** When the paid-plan message is shown: before a connection starts, after it is up, or in place of a start that cannot happen. */
enum class PromoKind { BEFORE, AFTER, BLOCKED }

/** The words of the paid-plan message live here: change the list to change what the dialog promises. */
object V2GetPromoText {
    const val TITLE = "پلن پولی V2GET"
    val POINTS = listOf(
        "حذف کامل تبلیغات",
        "افزایش سرعت تا حداکثر",
        "حجم بدون محدودیت",
        "پشتیبانی اختصاصی",
    )
    const val BLOCKED = "حجم رایگان شما تمام شده و امکان دریافت حجم با تبلیغ فعلاً نیست."
    const val BUY = "خرید پلن"
}

@Composable
fun V2GetPromoDialog(kind: PromoKind, onBuy: () -> Unit, onContinue: () -> Unit, onClose: () -> Unit) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        AlertDialog(
            onDismissRequest = onClose,
            title = { Text(V2GetPromoText.TITLE) },
            text = {
                Text(
                    (if (kind == PromoKind.BLOCKED) V2GetPromoText.BLOCKED + "\n\n" else "") +
                        V2GetPromoText.POINTS.joinToString("\n") { "• $it" }
                )
            },
            confirmButton = { TextButton(onClick = onBuy) { Text(V2GetPromoText.BUY) } },
            dismissButton = {
                if (kind == PromoKind.BEFORE) {
                    TextButton(onClick = onContinue) { Text("ادامه‌ی اتصال") }
                } else {
                    TextButton(onClick = onClose) { Text("بستن") }
                }
            },
        )
    }
}
