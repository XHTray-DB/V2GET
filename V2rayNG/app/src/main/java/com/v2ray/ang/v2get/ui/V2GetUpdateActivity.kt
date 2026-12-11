package com.v2ray.ang.v2get.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.v2ray.ang.v2get.V2GetApkInstaller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.extension.toast
import com.v2ray.ang.ui.base.BaseComponentActivity

/**
 * Shown when the panel refuses this app because a newer one exists. There is no way past it but the download
 * link: back only sends the app to the background, and the screens behind it check the version again when opened.
 */
class V2GetUpdateActivity : BaseComponentActivity() {

    companion object {
        const val EXTRA_VERSION = "v2get_update_version"
        const val EXTRA_URL = "v2get_update_url"
        const val EXTRA_NOTES = "v2get_update_notes"
        /** False for a release that is only announced: the screen may then be left with back. */
        const val EXTRA_FORCED = "v2get_update_forced"
    }

    /** Where the in-app download stands. */
    private sealed interface Dl {
        data object Idle : Dl
        /** [percent] is -1 when the server did not say how big the file is. */
        data class Busy(val percent: Int) : Dl
        data object Ready : Dl
        data class Failed(val text: String) : Dl
    }

    private var dl: Dl by mutableStateOf(Dl.Idle)
    private var job: Job? = null

    private fun startDownload(url: String) {
        if (job?.isActive == true) return
        dl = Dl.Busy(0)
        job = lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    V2GetApkInstaller.download(applicationContext, url) { done, total ->
                        dl = Dl.Busy(if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else -1)
                    }
                }
                dl = Dl.Ready
            } catch (e: CancellationException) {
                throw e
            } catch (e: V2GetApkInstaller.NotApk) {
                // The link is a web page or not this app's file: the browser is the way to it.
                dl = Dl.Idle
                open(url)
            } catch (e: Exception) {
                dl = Dl.Failed("دانلود کامل نشد؛ اینترنت را بررسی کنید و دوباره بزنید.")
            }
        }
    }

    private fun installNow() {
        val apk = V2GetApkInstaller.file(this)
        if (!apk.exists()) { dl = Dl.Idle; return }
        if (!V2GetApkInstaller.canInstall(this)) {
            toast("اجازه‌ی نصب را برای V2GET فعال کنید، برگردید و دوباره «نصب» را بزنید")
            V2GetApkInstaller.openInstallPermission(this)
            return
        }
        try {
            V2GetApkInstaller.install(this, apk)
        } catch (e: Exception) {
            dl = Dl.Failed("صفحه‌ی نصب باز نشد؛ دوباره دانلود کنید.")
        }
    }

    @Composable
    override fun ScreenContent() {
        val version = intent.getStringExtra(EXTRA_VERSION).orEmpty()
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        val notes = intent.getStringExtra(EXTRA_NOTES).orEmpty()
        val forced = intent.getBooleanExtra(EXTRA_FORCED, true)
        BackHandler { if (forced) moveTaskToBack(false) else finish() }
        V2GetThemeHost {
            UpdateScreen(version = version, url = url, notes = notes, onDownload = { if (V2GetApkInstaller.looksLikeApk(url)) startDownload(url) else open(url) })
        }
    }

    private fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.v2get_update_no_link))
        }
    }

    @Composable
    private fun UpdateScreen(version: String, url: String, notes: String, onDownload: () -> Unit) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .v2getBackground()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Pill(stringResource(R.string.v2get_brand), V2G.PinkSoft, V2G.Rose, mono = true)
                Spacer(Modifier.weight(1f))
                V2Logo(48.dp)
            }
            Spacer(Modifier.height(28.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(V2G.Magenta))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.v2get_update_badge), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = V2G.Magenta)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.v2get_update_headline),
                fontSize = 28.sp,
                fontWeight = FontWeight.Black,
                color = V2G.Ink,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.v2get_update_sub), fontSize = 13.sp, color = V2G.Muted, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(20.dp))

            GlassCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp)) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(V2G.LilacSoft).padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconBox(R.drawable.ic_v2g_refresh, size = 38.dp)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.v2get_update_new_version), fontSize = 11.sp, color = V2G.Muted)
                            Text(version.ifBlank { "—" }, fontSize = 16.sp, fontWeight = FontWeight.Bold, fontFamily = V2G.Mono, color = V2G.Ink)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(stringResource(R.string.v2get_update_your_version), fontSize = 11.sp, color = V2G.Muted)
                            Text(BuildConfig.VERSION_NAME, fontSize = 13.sp, fontFamily = V2G.Mono, color = V2G.Muted)
                        }
                    }
                    if (notes.isNotBlank()) {
                        Text(notes, fontSize = 13.sp, color = V2G.Ink, modifier = Modifier.fillMaxWidth())
                    }
                    if (url.isBlank()) {
                        Text(
                            stringResource(R.string.v2get_update_no_link),
                            color = V2G.Error,
                            fontSize = 13.sp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        when (val state = dl) {
                            is Dl.Busy -> {
                                Text(
                                    if (state.percent >= 0) "در حال دانلود… ${faDigits(state.percent)}٪" else "در حال دانلود…",
                                    fontSize = 15.sp, fontWeight = FontWeight.Bold, color = V2G.Ink,
                                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
                                )
                                Box(Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(6.dp)).background(V2G.PinkSoft)) {
                                    Box(
                                        Modifier.fillMaxWidth(if (state.percent >= 0) state.percent / 100f else 0.05f).height(12.dp)
                                            .clip(RoundedCornerShape(6.dp)).background(V2G.BrandBrush),
                                    )
                                }
                            }
                            is Dl.Ready -> {
                                Text(
                                    "دانلود تمام شد. برای نصب بزنید؛ صفحه‌ی نصب گوشی باز می‌شود.",
                                    fontSize = 13.sp, color = V2G.Ink, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
                                )
                                UpdateButton("نصب", onClick = { installNow() })
                            }
                            else -> {
                                if (state is Dl.Failed) {
                                    Text(state.text, color = V2G.Error, fontSize = 13.sp, modifier = Modifier.fillMaxWidth())
                                }
                                UpdateButton(
                                    if (state is Dl.Failed) "تلاش دوباره" else stringResource(R.string.v2get_update_cta),
                                    onClick = onDownload,
                                )
                                Text(
                                    stringResource(R.string.v2get_update_install_hint),
                                    fontSize = 11.sp,
                                    color = V2G.Muted,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun UpdateButton(label: String, onClick: () -> Unit) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .shadow(14.dp, RoundedCornerShape(50), ambientColor = V2G.Hot, spotColor = V2G.Hot)
                .clip(RoundedCornerShape(50))
                .background(V2G.BrandBrush)
                .clickable(role = Role.Button, onClick = onClick),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                V2Icon(R.drawable.ic_v2g_arrow_down, Color.White, 22.dp)
                Spacer(Modifier.width(8.dp))
                Text(label, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Black)
            }
        }
    }

    private fun faDigits(n: Int): String = n.toString().map { if (it in '0'..'9') '۰' + (it - '0') else it }.joinToString("")
}
