package ai.kwayri.stickers.sample

import ai.kwayri.stickers.Asset
import ai.kwayri.stickers.KwayriAnimate
import ai.kwayri.stickers.KwayriClient
import ai.kwayri.stickers.KwayriConfig
import ai.kwayri.stickers.KwayriPickerView
import ai.kwayri.stickers.KwayriRepeat
import ai.kwayri.stickers.KwayriStickerView
import ai.kwayri.stickers.KwayriTrigger
import ai.kwayri.stickers.KwayriVariantPickerView
import ai.kwayri.stickers.VariantSelection
import ai.kwayri.stickers.compose.KwayriPicker
import ai.kwayri.stickers.compose.KwayriProvider
import ai.kwayri.stickers.compose.KwayriSticker
import ai.kwayri.stickers.compose.KwayriVariantPicker
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("kwayri_sample", Context.MODE_PRIVATE)
        val initialOrigin = intent.getStringExtra("origin")
            ?.takeIf { it.isNotBlank() }
            ?: BuildConfig.KWAYRI_ORIGIN
        val initialLang = intent.getStringExtra("lang")?.takeIf { it.isNotBlank() }
        val initialPickerLang = intent.getStringExtra("pickerLang")?.takeIf { it.isNotBlank() }
        val initialMode = intent.getStringExtra("mode")?.takeIf { it == "view" || it == "compose" } ?: "compose"
        val pinStage = intent.getBooleanExtra("pinStage", false)
        val initialStickerId = intent.getStringExtra("stickerId")
            ?.takeIf { it.isNotBlank() }
            ?: prefs.getString("last_sticker_id", null)
        val initialVariantId = intent.getStringExtra("variantId")
            ?.takeIf { it.isNotBlank() }
            ?: prefs.getString("last_variant_id", null)

        val client = SampleClient.get(applicationContext, initialOrigin, initialLang)

        setContent {
            KwayriProvider(client = client) {
                SampleScreen(
                    client = client,
                    initialMode = initialMode,
                    initialPickerLang = initialPickerLang,
                    pinStage = pinStage,
                    initialStickerId = initialStickerId,
                    initialVariantId = initialVariantId,
                    onPersistSelection = { id, variantId ->
                        prefs.edit()
                            .putString("last_sticker_id", id)
                            .apply {
                                if (variantId != null) putString("last_variant_id", variantId)
                                else remove("last_variant_id")
                            }
                            .apply()
                    }
                )
            }
        }
    }
}

/**
 * One client per process, like an app would keep it: rotating the screen or changing the device language recreates
 * the activity but keeps the client, which re-reads the language when the app comes back to the foreground.
 */
private object SampleClient {
    private var key: String? = null
    private var client: KwayriClient? = null

    @Synchronized
    fun get(context: Context, origin: String, lang: String?): KwayriClient {
        val k = "$origin|${lang.orEmpty()}"
        client?.let { if (key == k) return it }
        client?.close()
        return KwayriClient(context.applicationContext, KwayriConfig(lang = lang, origin = origin)).also {
            client = it
            key = k
        }
    }
}

@Composable
private fun SampleScreen(
    client: KwayriClient,
    initialMode: String,
    initialPickerLang: String?,
    pinStage: Boolean,
    initialStickerId: String?,
    initialVariantId: String?,
    onPersistSelection: (String, String?) -> Unit
) {
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(initialMode) }
    var pickerLang by remember { mutableStateOf(initialPickerLang) }
    var stageLoads by remember { mutableStateOf(0) }
    var repeatMode by remember { mutableStateOf(KwayriRepeat.ONCE) }
    var triggerMode by remember { mutableStateOf(KwayriTrigger.VISIBLE) }
    var selectedId by remember { mutableStateOf(initialStickerId) }
    var selectedVariantId by remember { mutableStateOf(initialVariantId) }
    var attributionText by remember { mutableStateOf<String?>(null) }
    var statusText by remember {
        mutableStateOf(
            if (initialStickerId != null) "Loading $initialStickerId (${initialVariantId ?: "still"})"
            else "Pick a sticker"
        )
    }

    val handleSelectSticker: (Asset) -> Unit = { asset ->
        Log.i("KwayriSample", "picker_select id=${asset.id} lang=${asset.lang} pinStage=$pinStage stageLoads=$stageLoads")
        if (!pinStage) {
            selectedId = asset.id
            selectedVariantId = null
            attributionText = asset.attribution.text
            onPersistSelection(asset.id, null)
        }
        statusText = "Selected: ${asset.id} (loads=$stageLoads)"
    }

    val handleSelectVariant: (VariantSelection) -> Unit = { sel ->
        selectedVariantId = sel.variantId
        statusText = "Variant: ${sel.variantId ?: "still"} · repeat=$repeatMode"
        onPersistSelection(sel.stickerId, sel.variantId)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF9FAFB))
            .safeDrawingPadding()
    ) {
        // Top mode toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            BasicText(
                text = "Kwayri Stickers",
                style = TextStyle(color = Color(0xFF111827), fontSize = 17.sp, fontWeight = FontWeight.Bold)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ModePill("P:KO", selected = pickerLang == "ko") {
                    pickerLang = if (pickerLang == "ko") null else "ko"
                }
                ModePill("Compose", selected = mode == "compose") { mode = "compose" }
                ModePill("View", selected = mode == "view") { mode = "view" }
            }
        }

        // Selected sticker stage + Variant picker
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White)
                .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(16.dp))
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .height(128.dp)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                val id = selectedId
                val activeAnimate = selectedVariantId ?: KwayriAnimate.OFF
                if (id != null) {
                    if (mode == "compose") {
                        KwayriSticker(
                            id = id,
                            size = 120.dp,
                            animate = activeAnimate,
                            trigger = triggerMode,
                            repeat = repeatMode,
                            client = client,
                            onLoad = { asset ->
                                stageLoads += 1
                                Log.i("KwayriSample", "stage_load mode=compose id=${asset.id} count=$stageLoads")
                                attributionText = asset.attribution.text
                                val vLabel = asset.variant?.id ?: "still"
                                statusText = "Loaded: ${asset.id} [$vLabel · loads=$stageLoads]"
                            },
                            onError = { err ->
                                statusText = "Error: ${err.message}"
                            }
                        )
                    } else {
                        AndroidView(
                            modifier = Modifier
                                .width(120.dp)
                                .height(120.dp),
                            factory = { ctx ->
                                FrameLayout(ctx).apply {
                                    val sv = KwayriStickerView(ctx)
                                    sv.onLoad = { asset ->
                                        stageLoads += 1
                                        Log.i("KwayriSample", "stage_load mode=view id=${asset.id} count=$stageLoads")
                                        attributionText = asset.attribution.text
                                        val vLabel = asset.variant?.id ?: "still"
                                        statusText = "Loaded (View): ${asset.id} [$vLabel · loads=$stageLoads]"
                                    }
                                    sv.onError = { err ->
                                        statusText = "Error (View): ${err.message}"
                                    }
                                    addView(
                                        sv,
                                        FrameLayout.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            Gravity.CENTER
                                        )
                                    )
                                    tag = sv
                                }
                            },
                            update = { container ->
                                val sv = container.tag as KwayriStickerView
                                sv.setSticker(
                                    id = id,
                                    client = client,
                                    animate = activeAnimate,
                                    trigger = triggerMode,
                                    repeat = repeatMode
                                )
                            }
                        )
                    }
                } else {
                    BasicText(
                        text = "—",
                        style = TextStyle(color = Color(0xFF9CA3AF), fontSize = 28.sp)
                    )
                }
            }

            // Playback controls (repeat & trigger + resolveVariant random)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ModePill("Once", selected = repeatMode == KwayriRepeat.ONCE) {
                    repeatMode = KwayriRepeat.ONCE
                }
                ModePill("Loop", selected = repeatMode == KwayriRepeat.LOOP) {
                    repeatMode = KwayriRepeat.LOOP
                }
                ModePill("Visible", selected = triggerMode == KwayriTrigger.VISIBLE) {
                    triggerMode = KwayriTrigger.VISIBLE
                }
                ModePill("Press", selected = triggerMode == KwayriTrigger.PRESS) {
                    triggerMode = KwayriTrigger.PRESS
                }
                if (selectedId != null) {
                    ModePill("Random", selected = false) {
                        val id = selectedId ?: return@ModePill
                        scope.launch {
                            val resolved = client.resolveVariant(
                                id = id,
                                animate = KwayriAnimate.RANDOM,
                                previousVariantId = selectedVariantId
                            )
                            selectedVariantId = resolved
                            statusText = "Resolved random: ${resolved ?: "still"}"
                            onPersistSelection(id, resolved)
                        }
                    }
                }
            }

            // Motion picker row (Compose or Android View)
            val currentId = selectedId
            if (currentId != null) {
                Spacer(modifier = Modifier.height(8.dp))
                if (mode == "compose") {
                    KwayriVariantPicker(
                        id = currentId,
                        value = selectedVariantId,
                        onSelect = handleSelectVariant,
                        client = client,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(72.dp),
                        factory = { ctx ->
                            KwayriVariantPickerView(ctx).apply {
                                this.onSelect = handleSelectVariant
                                setSticker(currentId, client = client, value = selectedVariantId)
                            }
                        },
                        update = { view ->
                            view.onSelect = handleSelectVariant
                            view.setSticker(currentId, client = client, value = selectedVariantId)
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
            BasicText(
                text = statusText,
                style = TextStyle(color = Color(0xFF374151), fontSize = 12.sp, fontWeight = FontWeight.Medium)
            )
            attributionText?.let { credit ->
                BasicText(
                    text = credit,
                    style = TextStyle(color = Color(0xFF6B7280), fontSize = 11.sp)
                )
            }
        }

        // Picker (Compose or View)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (mode == "compose") {
                KwayriPicker(
                    onSelect = handleSelectSticker,
                    client = client,
                    lang = pickerLang,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        KwayriPickerView(ctx).apply {
                            this.client = client
                            this.lang = pickerLang
                            this.onSelect = handleSelectSticker
                        }
                    },
                    update = { view ->
                        view.client = client
                        if (view.lang != pickerLang) view.lang = pickerLang
                        view.onSelect = handleSelectSticker
                    }
                )
            }
        }
    }
}

@Composable
private fun ModePill(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) Color(0xFF111827) else Color(0xFFF3F4F6))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            style = TextStyle(
                color = if (selected) Color.White else Color(0xFF111827),
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
            )
        )
    }
}
