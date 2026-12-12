package com.x9s.x10port

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.NavigationBar
import io.github.suqi8.coui.kmp.basic.NavigationBarItem
import io.github.suqi8.coui.kmp.basic.Slider
import io.github.suqi8.coui.kmp.basic.SmallTitle
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextButton
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.extended.Album
import io.github.suqi8.coui.kmp.icon.extended.GridView
import io.github.suqi8.coui.kmp.icon.extended.ChevronBackward
import io.github.suqi8.coui.kmp.icon.extended.Favorites
import io.github.suqi8.coui.kmp.icon.extended.Settings
import io.github.suqi8.coui.kmp.preference.ArrowPreference
import io.github.suqi8.coui.kmp.preference.SwitchPreference
import io.github.suqi8.coui.kmp.theme.COUITheme
import io.github.suqi8.coui.kmp.theme.darkColorScheme
import io.github.suqi8.coui.kmp.theme.lightColorScheme
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.Executors

private const val PREFS_NAME = "x10port_ui_prefs"
private const val CAM_DIR = "/data/user/0/com.oplus.camera/files"
private const val GAL_DIR = "/data/user/0/com.coloros.gallery3d/files"
private const val SHUTTER_COUNT_FILE = "/sdcard/Android/data/com.oplus.camera/files/x10port_shutter_count"

private enum class SubPage(val title: String) {
    NONE(""),
    MODES("影调 / GR / POP 模式"),
    FILTERS("滤镜与 Muse 色彩科学"),
    ZOOM_25MP("变焦与高像素"),
    HDR("HDR 显示与编辑均衡")
}

class SettingsActivity : ComponentActivity() {
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
        )
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = if (dark) darkColorScheme() else lightColorScheme()
            COUITheme(colors = colors) {
                OmniCamMainScreen(
                    prefs = prefs,
                    onMarker = { path, create, key, value ->
                        prefs.edit().putBoolean(key, value).apply()
                        io.execute {
                            runSu(if (create) "touch $path && chmod 666 $path" else "rm -f $path")
                        }
                    },
                    onValue = { path, text, key, value ->
                        prefs.edit().putFloat(key, value).apply()
                        io.execute {
                            runSu("printf '%s' '$text' > $path && chmod 666 $path")
                        }
                    },
                    onRestart = { pkg, label ->
                        io.execute {
                            runSu("am force-stop $pkg")
                            runOnUiThread {
                                Toast.makeText(this, "已重启$label", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onReset = {
                        prefs.edit().clear().apply()
                        io.execute {
                            runSu(
                                "rm -f $CAM_DIR/x10port_pop_pld_off $CAM_DIR/x10port_gr_off " +
                                    "$CAM_DIR/x10port_realme_filters_off $CAM_DIR/x10port_x10_filters_off " +
                                    "$CAM_DIR/x10port_aicomp_off $CAM_DIR/x10port_front_zoom_off " +
                                    "$CAM_DIR/x10port_front_zoom_max $CAM_DIR/x10port_preview_hdr_ratio " +
                                    "$GAL_DIR/x10port_live_hdr_headroom $GAL_DIR/x10port_editor_jump_fix_off"
                            )
                            runOnUiThread {
                                Toast.makeText(this, "已恢复默认配置", Toast.LENGTH_SHORT).show()
                                recreate()
                            }
                        }
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private fun runSu(cmd: String): String {
        return try {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val br = BufferedReader(InputStreamReader(p.inputStream))
            val sb = StringBuilder()
            while (true) {
                val line = br.readLine() ?: break
                sb.append(line).append('\n')
            }
            p.waitFor()
            sb.toString()
        } catch (_: Throwable) {
            ""
        }
    }
}

@Composable
private fun OmniCamMainScreen(
    prefs: SharedPreferences,
    onMarker: (String, Boolean, String, Boolean) -> Unit,
    onValue: (String, String, String, Float) -> Unit,
    onRestart: (String, String) -> Unit,
    onReset: () -> Unit
) {
    var tab by remember { mutableIntStateOf(0) }
    var subPage by remember { mutableStateOf(SubPage.NONE) }
    var showDonateQr by remember { mutableStateOf(false) }

    val dark = isSystemInDarkTheme()
    val pageBg = if (dark) Color(0xFF000000) else Color(0xFFF5F6F8)
    val subText = if (dark) Color(0x99FFFFFF) else Color(0x88000000)
    val ctx = LocalContext.current

    BackHandler(enabled = subPage != SubPage.NONE) {
        subPage = SubPage.NONE
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBg)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
            // Top COUI Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (subPage != SubPage.NONE) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { subPage = SubPage.NONE }
                            .padding(end = 12.dp, top = 4.dp, bottom = 4.dp)
                    ) {
                        io.github.suqi8.coui.kmp.basic.Icon(
                            imageVector = COUIIcons.ChevronBackward,
                            contentDescription = "返回",
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(text = subPage.title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Column {
                        val headerTitle = when (tab) {
                            0 -> "OmniCam X9s Pro"
                            1 -> "专业与交互"
                            2 -> "相册增强"
                            else -> "关于与操作"
                        }
                        Text(
                            text = headerTitle,
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Find X9s Pro · v4.1 · Author: Kharis",
                            fontSize = 12.sp,
                            color = subText
                        )
                    }
                }
            }

            // Content Area
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (subPage != SubPage.NONE) {
                    when (subPage) {
                        SubPage.MODES -> {
                            item {
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    var popPld by remember { mutableStateOf(prefs.getBoolean("pop_pld", true)) }
                                    SwitchPreference(
                                        title = "POP 拍立得画框独立开关",
                                        summary = "6点菜单水印键按预设独立记忆（Inst 默认开，其余默认关）",
                                        checked = popPld,
                                        onCheckedChange = {
                                            popPld = it
                                            onMarker("$CAM_DIR/x10port_pop_pld_off", !it, "pop_pld", it)
                                        }
                                    )
                                    var gr by remember { mutableStateOf(prefs.getBoolean("gr", true)) }
                                    SwitchPreference(
                                        title = "理光 GR 模式与水印",
                                        summary = "GT8 Pro 色彩、1920×1440 预览、原声快门、相册水印适配",
                                        checked = gr,
                                        onCheckedChange = {
                                            gr = it
                                            onMarker("$CAM_DIR/x10port_gr_off", !it, "gr", it)
                                        }
                                    )
                                    var vibe by remember { mutableStateOf(prefs.getBoolean("vibe_mode", true)) }
                                    SwitchPreference(
                                        title = "真我影调模式 (vibe · 预览)",
                                        summary = "开启 VibeCapMode 影调预览与模式入口（成片链路适配中）",
                                        checked = vibe,
                                        onCheckedChange = {
                                            vibe = it
                                            prefs.edit().putBoolean("vibe_mode", it).apply()
                                        }
                                    )
                                    var aiComp by remember { mutableStateOf(prefs.getBoolean("aicomp", true)) }
                                    SwitchPreference(
                                        title = "AI 构图（实景 + 灵感构图）",
                                        summary = "启用端侧实景与灵感构图辅助",
                                        checked = aiComp,
                                        onCheckedChange = {
                                            aiComp = it
                                            onMarker("$CAM_DIR/x10port_aicomp_off", !it, "aicomp", it)
                                        }
                                    )
                                }
                            }
                        }

                        SubPage.FILTERS -> {
                            item {
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    var realme by remember { mutableStateOf(prefs.getBoolean("realme_flt", true)) }
                                    SwitchPreference(
                                        title = "真我滤镜（海岛 / 山野 / 城市）",
                                        summary = "GT8 Pro 原生 3 款滤镜",
                                        checked = realme,
                                        onCheckedChange = {
                                            realme = it
                                            onMarker("$CAM_DIR/x10port_realme_filters_off", !it, "realme_flt", it)
                                        }
                                    )
                                    var x10 by remember { mutableStateOf(prefs.getBoolean("x10_flt", true)) }
                                    SwitchPreference(
                                        title = "X10 滤镜（清透 / 琥珀 / 霓虹）",
                                        summary = "X10 系列胶片与通透滤镜",
                                        checked = x10,
                                        onCheckedChange = {
                                            x10 = it
                                            onMarker("$CAM_DIR/x10port_x10_filters_off", !it, "x10_flt", it)
                                        }
                                    )
                                }
                            }
                            item {
                                SmallTitle(text = "Muse 大师色彩科学（7 款 32³ Meishe LUT）")
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text("• 哈苏 HNCS (muse_hncs.cube.rgb.bin)", fontSize = 14.sp)
                                        Text("• 徕卡 M9 (muse_leica_m9.cube.rgb.bin)", fontSize = 14.sp)
                                        Text("• 松下 Neo (muse_lumix_neo.cube.rgb.bin)", fontSize = 14.sp)
                                        Text("• 佳能 R5 (muse_canon_r5.cube.rgb.bin)", fontSize = 14.sp)
                                        Text("• AgX 胶片 (muse_agx_film.cube.rgb.bin)", fontSize = 14.sp)
                                        Text("• Portra 400 (muse_kodak_portra.cube.rgb.bin)", fontSize = 14.sp)
                                        Text("• 50D 电影 (muse_cinestill_50d.cube.rgb.bin)", fontSize = 14.sp)
                                    }
                                }
                            }
                        }

                        SubPage.ZOOM_25MP -> {
                            item {
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    var frontZoom by remember { mutableStateOf(prefs.getBoolean("front_zoom", true)) }
                                    SwitchPreference(
                                        title = "前置自由变焦（0.8x–4x 轮盘）",
                                        summary = "Reno17 Pro 原生逻辑，零改动后置变焦动画",
                                        checked = frontZoom,
                                        onCheckedChange = {
                                            frontZoom = it
                                            onMarker("$CAM_DIR/x10port_front_zoom_off", !it, "front_zoom", it)
                                        }
                                    )
                                    var fmax by remember { mutableFloatStateOf(prefs.getFloat("front_zoom_max", 4.0f)) }
                                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                                        Text(
                                            text = "前置最大倍率：${String.format(Locale.US, "%.1fx", fmax)}",
                                            fontSize = 14.sp
                                        )
                                        Slider(
                                            value = fmax,
                                            onValueChange = { fmax = it },
                                            onValueChangeFinished = {
                                                onValue(
                                                    "$CAM_DIR/x10port_front_zoom_max",
                                                    String.format(Locale.US, "%.1f", fmax),
                                                    "front_zoom_max",
                                                    fmax
                                                )
                                            },
                                            valueRange = 2.0f..4.0f,
                                            steps = 3
                                        )
                                    }
                                    var hpFlt by remember { mutableStateOf(prefs.getBoolean("opus_high_pixel_filters", true)) }
                                    SwitchPreference(
                                        title = "哈苏超清滤镜支持",
                                        summary = "解锁 HighPixel 模式滤镜与调色盘入口",
                                        checked = hpFlt,
                                        onCheckedChange = {
                                            hpFlt = it
                                            prefs.edit().putBoolean("opus_high_pixel_filters", it).apply()
                                        }
                                    )
                                    var xpanLive by remember { mutableStateOf(prefs.getBoolean("opus_xpan_live_photo", true)) }
                                    SwitchPreference(
                                        title = "XPAN 实况照片支持",
                                        summary = "解锁哈苏 XPAN 模式实况开关",
                                        checked = xpanLive,
                                        onCheckedChange = {
                                            xpanLive = it
                                            prefs.edit().putBoolean("opus_xpan_live_photo", it).apply()
                                        }
                                    )
                                }
                            }
                            item {
                                SmallTitle(text = "KernelSU 画质决策树")
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("• 普通模式 25MP 直出放宽：已激活（实测 5780×4352）", fontSize = 14.sp)
                                        Text("• 200MP 全像素：本机无大人脸门槛", fontSize = 13.sp, color = subText)
                                    }
                                }
                            }
                        }

                        SubPage.HDR -> {
                            item {
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    var camHdrOn by remember { mutableStateOf(prefs.getFloat("cam_hdr_on", 1f) > 0.5f) }
                                    var camHdrVal by remember { mutableFloatStateOf(prefs.getFloat("cam_hdr_val", 1.5f)) }
                                    SwitchPreference(
                                        title = "相机取景框 HDR 亮度均衡",
                                        summary = "收敛取景框过亮提亮幅度，保留 HDR 质感",
                                        checked = camHdrOn,
                                        onCheckedChange = {
                                            camHdrOn = it
                                            val v = if (it) camHdrVal else 5.0f
                                            onValue("$CAM_DIR/x10port_preview_hdr_ratio", String.format(Locale.US, "%.1f", v), "cam_hdr_on", if (it) 1f else 0f)
                                        }
                                    )
                                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                        Text("取景框上限：${String.format(Locale.US, "%.1fx", camHdrVal)}", fontSize = 14.sp)
                                        Slider(
                                            value = camHdrVal,
                                            onValueChange = { camHdrVal = it },
                                            onValueChangeFinished = {
                                                if (camHdrOn) onValue("$CAM_DIR/x10port_preview_hdr_ratio", String.format(Locale.US, "%.1f", camHdrVal), "cam_hdr_val", camHdrVal)
                                            },
                                            valueRange = 1.0f..3.0f
                                        )
                                    }
                                    var galHdrOn by remember { mutableStateOf(prefs.getFloat("gal_hdr_on", 1f) > 0.5f) }
                                    var galHdrVal by remember { mutableFloatStateOf(prefs.getFloat("gal_hdr_val", 1.6f)) }
                                    SwitchPreference(
                                        title = "相册实况 / 查看器 HDR 均衡",
                                        summary = "收敛实况到静态照片亮度骤降",
                                        checked = galHdrOn,
                                        onCheckedChange = {
                                            galHdrOn = it
                                            val v = if (it) galHdrVal else 0.0f
                                            onValue("$GAL_DIR/x10port_live_hdr_headroom", String.format(Locale.US, "%.1f", v), "gal_hdr_on", if (it) 1f else 0f)
                                        }
                                    )
                                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                        Text("相册上限：${String.format(Locale.US, "%.1fx", galHdrVal)}", fontSize = 14.sp)
                                        Slider(
                                            value = galHdrVal,
                                            onValueChange = { galHdrVal = it },
                                            onValueChangeFinished = {
                                                if (galHdrOn) onValue("$GAL_DIR/x10port_live_hdr_headroom", String.format(Locale.US, "%.1f", galHdrVal), "gal_hdr_val", galHdrVal)
                                            },
                                            valueRange = 1.0f..3.0f
                                        )
                                    }
                                    var jumpFix by remember { mutableStateOf(prefs.getBoolean("editor_jump_fix", true)) }
                                    SwitchPreference(
                                        title = "修复编辑松手色彩 / 亮度跳变",
                                        summary = "禁用编辑页松手重复 HdrTransform ToneMap（已实测 +1.7%）",
                                        checked = jumpFix,
                                        onCheckedChange = {
                                            jumpFix = it
                                            onMarker("$GAL_DIR/x10port_editor_jump_fix_off", !it, "editor_jump_fix", it)
                                        }
                                    )
                                }
                            }
                        }

                        SubPage.NONE -> {}
                    }
                } else {
                    when (tab) {
                        0 -> {
                            item {
                                SmallTitle(text = "画质与模式")
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    ArrowPreference(
                                        title = "影调 / GR / POP 模式",
                                        summary = "理光 GR、真我影调、POP 拍立得画框、AI 构图",
                                        onClick = { subPage = SubPage.MODES }
                                    )
                                    ArrowPreference(
                                        title = "滤镜与 Muse 色彩科学",
                                        summary = "哈苏 HNCS、徕卡 M9、松下 Neo、佳能 R5、AgX、Portra、50D",
                                        onClick = { subPage = SubPage.FILTERS }
                                    )
                                    ArrowPreference(
                                        title = "变焦与高像素 (25MP)",
                                        summary = "25MP 直出放宽、前置 0.8x–4x 轮盘、超清滤镜、XPAN 实况",
                                        onClick = { subPage = SubPage.ZOOM_25MP }
                                    )
                                    ArrowPreference(
                                        title = "HDR 显示与编辑均衡",
                                        summary = "取景框与实况亮度收敛、编辑松手无跳变",
                                        onClick = { subPage = SubPage.HDR }
                                    )
                                }
                            }
                        }

                        1 -> {
                            item {
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    var peaking by remember { mutableStateOf(prefs.getBoolean("opus_pro_peaking_af", true)) }
                                    SwitchPreference(
                                        title = "专业模式 AF 峰值对焦",
                                        summary = "自动对焦状态下同样显示峰值对焦边缘",
                                        checked = peaking,
                                        onCheckedChange = { peaking = it; prefs.edit().putBoolean("opus_pro_peaking_af", it).apply() }
                                    )
                                    var stateSplit by remember { mutableStateOf(prefs.getBoolean("opus_mode_state_split", true)) }
                                    SwitchPreference(
                                        title = "分模式独立闪光与实况状态",
                                        summary = "闪光灯、实况与 Auto/Pro 档位按模式独立记忆",
                                        checked = stateSplit,
                                        onCheckedChange = { stateSplit = it; prefs.edit().putBoolean("opus_mode_state_split", it).apply() }
                                    )
                                    var paramSplit by remember { mutableStateOf(prefs.getBoolean("opus_pro_params_split", true)) }
                                    SwitchPreference(
                                        title = "大师 / GR 独立专业参数",
                                        summary = "WB、ISO、快门、EV、对焦与色调各自保存",
                                        checked = paramSplit,
                                        onCheckedChange = { paramSplit = it; prefs.edit().putBoolean("opus_pro_params_split", it).apply() }
                                    )
                                    var v4k60 by remember { mutableStateOf(prefs.getBoolean("opus_video_filter_4k60", true)) }
                                    SwitchPreference(
                                        title = "4K / 60fps 视频滤镜解锁",
                                        summary = "解除高规格录像下的滤镜与美颜限制",
                                        checked = v4k60,
                                        onCheckedChange = { v4k60 = it; prefs.edit().putBoolean("opus_video_filter_4k60", it).apply() }
                                    )
                                    var seamless by remember { mutableStateOf(prefs.getBoolean("opus_seamless_guard", true)) }
                                    SwitchPreference(
                                        title = "前摄 POP 缩略图防崩溃",
                                        summary = "避免前摄超广角 POP 拍后点击缩略图闪退",
                                        checked = seamless,
                                        onCheckedChange = { seamless = it; prefs.edit().putBoolean("opus_seamless_guard", it).apply() }
                                    )
                                    var wmGuard by remember { mutableStateOf(prefs.getBoolean("opus_video_wm_guard", true)) }
                                    SwitchPreference(
                                        title = "视频水印空缓冲保护",
                                        summary = "缺少方向位图时跳过 HAL 写入",
                                        checked = wmGuard,
                                        onCheckedChange = { wmGuard = it; prefs.edit().putBoolean("opus_video_wm_guard", it).apply() }
                                    )
                                }
                            }
                            item {
                                SmallTitle(text = "快门音效风格")
                                val sounds = listOf("stock" to "原厂默认", "gr" to "理光 GR", "xpan" to "哈苏 XPAN", "silent" to "静音")
                                var cur by remember { mutableStateOf(prefs.getString("opus_shutter_sound", "stock") ?: "stock") }
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    sounds.forEach { (id, label) ->
                                        ArrowPreference(
                                            title = label,
                                            summary = if (cur == id) "当前已选" else null,
                                            onClick = {
                                                cur = id
                                                prefs.edit().putString("opus_shutter_sound", id).apply()
                                                Toast.makeText(ctx, "快门音效：$label", Toast.LENGTH_SHORT).show()
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        2 -> {
                            item {
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    var wmUnlock by remember { mutableStateOf(prefs.getBoolean("opus_gal_wm_unlock", true)) }
                                    SwitchPreference(
                                        title = "全系列水印解锁",
                                        summary = "解锁哈苏 / LUMO / 大师 / 理光 GR 水印系列",
                                        checked = wmUnlock,
                                        onCheckedChange = { wmUnlock = it; prefs.edit().putBoolean("opus_gal_wm_unlock", it).apply() }
                                    )
                                    var olive by remember { mutableStateOf(prefs.getBoolean("opus_gal_olive_limit", true)) }
                                    SwitchPreference(
                                        title = "实况照片导出时长解锁 (60s)",
                                        summary = "扩展 ExportOliveTask / tjk.b() 上限至 60000ms",
                                        checked = olive,
                                        onCheckedChange = { olive = it; prefs.edit().putBoolean("opus_gal_olive_limit", it).apply() }
                                    )
                                    var sortSize by remember { mutableStateOf(prefs.getBoolean("opus_gal_sort_size", true)) }
                                    SwitchPreference(
                                        title = "相册按文件大小排序",
                                        summary = "启用按体积升序 / 降序排列",
                                        checked = sortSize,
                                        onCheckedChange = { sortSize = it; prefs.edit().putBoolean("opus_gal_sort_size", it).apply() }
                                    )
                                }
                            }
                        }

                        else -> {
                            item {
                                val shutterCount = remember {
                                    try {
                                        val f = File(SHUTTER_COUNT_FILE)
                                        if (f.exists()) BufferedReader(FileReader(f)).use { it.readLine()?.trim() ?: "0" } else "0"
                                    } catch (_: Throwable) {
                                        "--"
                                    }
                                }
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text("OmniCam X9s Pro v4.1", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                                        Text("作者：Kharis", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                        Text("设备：OPPO Find X9s Pro (PME110 · ColorOS 17)", fontSize = 13.sp, color = subText)
                                        Text("累计快门计数：$shutterCount", fontSize = 13.sp, color = subText)
                                        Text("开源致谢：benbaobaoshigemi/OmniCam-Opus-Oss · suqi8/coui", fontSize = 12.sp, color = subText)
                                    }
                                }
                            }
                            item {
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    ArrowPreference(
                                        title = "赞赏支持（微信）",
                                        summary = "点击查看作者 Kharis 微信赞赏码",
                                        onClick = { showDonateQr = true }
                                    )
                                }
                            }
                            item {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    TextButton(
                                        text = "重启相机",
                                        onClick = { onRestart("com.oplus.camera", "相机") },
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(
                                        text = "重启相册",
                                        onClick = { onRestart("com.coloros.gallery3d", "相册") },
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(
                                        text = "恢复默认",
                                        onClick = onReset,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Bottom COUI NavigationBar (小白条沉浸)
            if (subPage == SubPage.NONE) {
                NavigationBar(
                    modifier = Modifier.navigationBarsPadding()
                ) {
                    NavigationBarItem(
                        selected = tab == 0,
                        onClick = { tab = 0 },
                        icon = COUIIcons.GridView,
                        label = "影像"
                    )
                    NavigationBarItem(
                        selected = tab == 1,
                        onClick = { tab = 1 },
                        icon = COUIIcons.Settings,
                        label = "专业"
                    )
                    NavigationBarItem(
                        selected = tab == 2,
                        onClick = { tab = 2 },
                        icon = COUIIcons.Album,
                        label = "相册"
                    )
                    NavigationBarItem(
                        selected = tab == 3,
                        onClick = { tab = 3 },
                        icon = COUIIcons.Favorites,
                        label = "关于"
                    )
                }
            } else {
                Spacer(modifier = Modifier.navigationBarsPadding())
            }
        }

        if (showDonateQr) {
            Dialog(onDismissRequest = { showDonateQr = false }) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("赞赏支持 · Kharis", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                        Image(
                            painter = painterResource(id = R.drawable.wechat_donate_qr),
                            contentDescription = "微信赞赏码",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .size(240.dp)
                                .clip(RoundedCornerShape(14.dp))
                        )
                        Text(
                            text = "感谢支持 OmniCam X9s Pro 开源维护",
                            fontSize = 12.sp,
                            color = subText
                        )
                        TextButton(
                            text = "关闭",
                            onClick = { showDonateQr = false },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}
