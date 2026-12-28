@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package app.yunting.expressive

import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

@Composable
internal fun EqualizerPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val eqState by EqualizerStore.state.collectAsState()
    val colors = MaterialTheme.colorScheme
    // Instant updates while dragging; spring morphing when switching presets/importing/toggling.
    var animateChanges by remember { mutableStateOf(true) }
    var editingBandIndex by remember { mutableStateOf<Int?>(null) }
    var editingPreamp by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val name = queryDisplayName(context, uri) ?: "import.txt"
        val content = runCatching {
            context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        }.getOrNull()
        if (content.isNullOrBlank()) {
            Toast.makeText(context, "无法读取配置文件", Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        EqConfigParser.parse(name, content)
            .onSuccess { preset ->
                animateChanges = true
                EqualizerStore.saveImportedPreset(preset)
                Toast.makeText(
                    context,
                    "已导入「${preset.name}」· ${preset.bands.size} 段 (${preset.sourceFormat})",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            .onFailure { error ->
                Toast.makeText(context, error.message ?: "配置文件格式不支持", Toast.LENGTH_LONG).show()
            }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val exported = EqConfigParser.exportEqualizerApo(eqState.activePresetName, eqState.preampDb, eqState.bands)
        val ok = runCatching {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(exported) }
            true
        }.getOrDefault(false)
        Toast.makeText(context, if (ok) "已导出标准 EqualizerAPO 配置" else "导出失败", Toast.LENGTH_SHORT).show()
    }

    val masterIconContainer by animateColorAsState(
        targetValue = if (eqState.enabled) colors.primaryContainer else colors.surfaceContainerHigh,
        animationSpec = tween(240),
        label = "eqIconBg",
    )
    val masterIconTint by animateColorAsState(
        targetValue = if (eqState.enabled) colors.onPrimaryContainer else colors.onSurfaceVariant,
        animationSpec = tween(240),
        label = "eqIconTint",
    )
    val displayedPreamp by animateFloatAsState(
        targetValue = eqState.preampDb.coerceIn(-12f, 12f),
        animationSpec = if (animateChanges) spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow) else tween(0),
        label = "eqPreamp",
    )

    Column(Modifier.fillMaxSize()) {
        PageHeading("均衡器 EQ", onBack) {
            TextButton(onClick = {
                animateChanges = true
                EqualizerStore.resetFlat()
            }) {
                Icon(Icons.Rounded.RestartAlt, null, Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("平直")
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 8.dp,
                bottom = 24.dp + LocalFloatingDockPadding.current,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("master-card") {
                Surface(
                    modifier = Modifier.fillMaxWidth().animateContentSize(
                        animationSpec = spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow),
                    ),
                    shape = RoundedCornerShape(28.dp),
                    color = colors.surfaceContainerLow,
                ) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = masterIconContainer,
                            ) {
                                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                                    AnimatedEqBars(
                                        active = eqState.enabled && eqState.hasEffect,
                                        color = masterIconTint,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                            }
                            Column(Modifier.weight(1f)) {
                                AnimatedContent(
                                    targetState = eqState.enabled,
                                    transitionSpec = {
                                        (slideInVertically(tween(200)) { it / 2 } + fadeIn(tween(180)))
                                            .togetherWith(slideOutVertically(tween(160)) { -it / 2 } + fadeOut(tween(140)))
                                    },
                                    label = "eqStatusTitle",
                                ) { enabled ->
                                    Text(
                                        if (enabled) "均衡器已开启" else "均衡器已关闭",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                Text(
                                    "${eqState.activePresetName} · ${eqState.bands.size} 段 · 前置 ${formatDb(displayedPreamp)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Switch(checked = eqState.enabled, onCheckedChange = {
                                animateChanges = true
                                EqualizerStore.setEnabled(it)
                            })
                        }

                        EqResponseCurve(
                            preampDb = eqState.preampDb,
                            bands = eqState.bands,
                            active = eqState.enabled,
                            animate = animateChanges,
                            onBandClick = { editingBandIndex = it },
                            modifier = Modifier.fillMaxWidth().height(156.dp),
                        )

                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalButton(
                                onClick = { importLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Rounded.FileUpload, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("导入配置")
                            }
                            OutlinedButton(
                                onClick = {
                                    val safeName = eqState.activePresetName.replace(Regex("""[\\/:*?"<>|]"""), "_")
                                    exportLauncher.launch("yunting-eq-$safeName.txt")
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Rounded.FileDownload, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("导出配置")
                            }
                        }
                    }
                }
            }

            item("vertical-faders") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(28.dp),
                    color = colors.surfaceContainerLow,
                ) {
                    Column(
                        Modifier.padding(vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("频段调节", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "点击数值可手动编辑",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                            )
                        }

                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            eqState.bands.forEachIndexed { index, band ->
                                VerticalEqBandColumn(
                                    band = band,
                                    masterEnabled = eqState.enabled,
                                    animate = animateChanges,
                                    onGainChange = { gain ->
                                        animateChanges = false
                                        EqualizerStore.setBandGain(index, gain)
                                    },
                                    onToggleEnabled = {
                                        animateChanges = true
                                        EqualizerStore.setBandEnabled(index, !band.enabled)
                                    },
                                    onEdit = { editingBandIndex = index },
                                )
                            }
                        }
                    }
                }
            }

            item("preamp") {
                val cardAlpha by animateFloatAsState(
                    targetValue = if (eqState.enabled) 1f else 0.65f,
                    animationSpec = tween(220),
                    label = "preampAlpha",
                )
                Surface(
                    modifier = Modifier.fillMaxWidth().graphicsLayer { alpha = cardAlpha },
                    shape = RoundedCornerShape(22.dp),
                    color = colors.surfaceContainerLow,
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("前置增益 (Preamp)", style = MaterialTheme.typography.titleSmall)
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (eqState.enabled) colors.primaryContainer else colors.surfaceContainerHigh,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { editingPreamp = true },
                            ) {
                                Text(
                                    formatDb(displayedPreamp),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (eqState.enabled) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                )
                            }
                        }
                        Slider(
                            value = displayedPreamp,
                            onValueChange = {
                                animateChanges = false
                                EqualizerStore.setPreamp(it)
                            },
                            valueRange = -12f..12f,
                            enabled = eqState.enabled,
                        )
                    }
                }
            }

            item("presets") {
                Column(
                    modifier = Modifier.animateContentSize(
                        animationSpec = spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow),
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("预设", style = MaterialTheme.typography.titleMedium)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for (preset in BUILT_IN_EQ_PRESETS) {
                            FilterChip(
                                selected = eqState.activePresetId == preset.id,
                                onClick = {
                                    animateChanges = true
                                    EqualizerStore.applyPreset(preset)
                                },
                                label = { Text(preset.name, maxLines = 1) },
                            )
                        }
                    }
                    AnimatedVisibility(
                        visible = eqState.importedPresets.isNotEmpty(),
                        enter = expandVertically(spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow)) + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "已导入预设",
                                style = MaterialTheme.typography.labelLarge,
                                color = colors.onSurfaceVariant,
                            )
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                for (preset in eqState.importedPresets) {
                                    FilterChip(
                                        selected = eqState.activePresetId == preset.id,
                                        onClick = {
                                            animateChanges = true
                                            EqualizerStore.applyPreset(preset)
                                        },
                                        label = { Text(preset.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        trailingIcon = {
                                            IconButton(
                                                onClick = {
                                                    animateChanges = true
                                                    EqualizerStore.deleteImportedPreset(preset.id)
                                                },
                                                modifier = Modifier.size(18.dp),
                                            ) {
                                                Icon(Icons.Rounded.Close, "删除预设", Modifier.size(14.dp))
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                    Text(
                        "支持 EqualizerAPO / AutoEQ 参数化 .txt、Wavelet GraphicEQ .txt 及标准 .json 配置文件。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (editingPreamp) {
        PreampEditDialog(
            initialDb = eqState.preampDb,
            onDismiss = { editingPreamp = false },
            onConfirm = { db ->
                animateChanges = true
                EqualizerStore.setPreamp(db)
                editingPreamp = false
            },
        )
    }

    editingBandIndex?.let { idx ->
        val band = eqState.bands.getOrNull(idx)
        if (band != null) {
            BandEditDialog(
                index = idx,
                band = band,
                onDismiss = { editingBandIndex = null },
                onConfirm = { freq, gain, q, type, enabled ->
                    animateChanges = true
                    EqualizerStore.setBandParams(idx, freq, gain, q, type, enabled)
                    editingBandIndex = null
                },
            )
        }
    }
}

@Composable
private fun VerticalEqBandColumn(
    band: EqBand,
    masterEnabled: Boolean,
    animate: Boolean,
    onGainChange: (Float) -> Unit,
    onToggleEnabled: () -> Unit,
    onEdit: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val bandActive = masterEnabled && band.enabled
    val displayedGain by animateFloatAsState(
        targetValue = band.gainDb.coerceIn(-12f, 12f),
        animationSpec = if (animate) spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow) else tween(0),
        label = "vBandGain",
    )
    val dbBg by animateColorAsState(
        targetValue = if (bandActive && abs(band.gainDb) > 0.05f) colors.primaryContainer else colors.surfaceContainerHigh,
        animationSpec = tween(180),
        label = "vBandBg",
    )
    val dbColor by animateColorAsState(
        targetValue = when {
            !bandActive -> colors.onSurfaceVariant.copy(alpha = 0.55f)
            abs(band.gainDb) > 0.05f -> colors.onPrimaryContainer
            else -> colors.onSurface
        },
        animationSpec = tween(180),
        label = "vBandDb",
    )
    val colAlpha by animateFloatAsState(
        targetValue = if (bandActive) 1f else 0.55f,
        animationSpec = tween(180),
        label = "vBandAlpha",
    )

    Column(
        modifier = Modifier.width(56.dp).graphicsLayer { alpha = colAlpha },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Clickable dB readout pill
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = dbBg,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onEdit),
        ) {
            Text(
                text = shortDb(displayedGain),
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 3.dp),
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = dbColor,
                maxLines = 1,
                textAlign = TextAlign.Center,
            )
        }

        // Vertical fader with subtle center 0 dB tick mark
        Box(
            modifier = Modifier.width(44.dp).height(196.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .width(28.dp)
                    .height(1.5.dp)
                    .background(colors.outlineVariant.copy(alpha = 0.7f), CircleShape),
            )
            Slider(
                value = displayedGain,
                onValueChange = onGainChange,
                valueRange = -12f..12f,
                enabled = bandActive && band.type !in setOf(EqFilterType.LP, EqFilterType.HP),
                modifier = Modifier
                    .graphicsLayer {
                        rotationZ = 270f
                        transformOrigin = TransformOrigin(0.5f, 0.5f)
                    }
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(
                            Constraints(
                                minWidth = constraints.minHeight,
                                maxWidth = constraints.maxHeight,
                                minHeight = constraints.minWidth,
                                maxHeight = constraints.maxWidth,
                            ),
                        )
                        layout(placeable.height, placeable.width) {
                            placeable.place(
                                x = -(placeable.width - placeable.height) / 2,
                                y = -(placeable.height - placeable.width) / 2,
                            )
                        }
                    }
                    .width(196.dp)
                    .height(44.dp),
            )
        }

        // Clickable frequency & Q/type readout
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onEdit)
                .padding(horizontal = 2.dp, vertical = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = compactFreq(band.frequency),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
            Text(
                text = String.format(Locale.US, "%s·%.1f", band.type.code, band.q),
                fontSize = 9.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1,
            )
        }

        // Compact band ON/OFF indicator dot
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .clickable(enabled = masterEnabled, onClick = onToggleEnabled),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(10.dp)
                    .background(
                        color = if (bandActive) colors.primary else colors.outlineVariant,
                        shape = CircleShape,
                    ),
            )
        }
    }
}

@Composable
private fun PreampEditDialog(
    initialDb: Float,
    onDismiss: () -> Unit,
    onConfirm: (Float) -> Unit,
) {
    var text by remember { mutableStateOf(String.format(Locale.US, "%.1f", initialDb)) }
    val parsed = text.trim().toFloatOrNull()
    val valid = parsed != null && parsed in -12f..12f

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑前置增益 (Preamp)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("增益 (dB)") },
                    supportingText = { Text("范围 -12.0 至 +12.0 dB") },
                    isError = !valid,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { parsed?.let(onConfirm) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun BandEditDialog(
    index: Int,
    band: EqBand,
    onDismiss: () -> Unit,
    onConfirm: (frequency: Float, gainDb: Float, q: Float, type: EqFilterType, enabled: Boolean) -> Unit,
) {
    var freqText by remember(band) { mutableStateOf(formatPlain(band.frequency)) }
    var gainText by remember(band) { mutableStateOf(String.format(Locale.US, "%.1f", band.gainDb)) }
    var qText by remember(band) { mutableStateOf(String.format(Locale.US, "%.2f", band.q)) }
    var type by remember(band) { mutableStateOf(band.type) }
    var enabled by remember(band) { mutableStateOf(band.enabled) }

    val freqVal = freqText.trim().toFloatOrNull()
    val gainVal = gainText.trim().toFloatOrNull()
    val qVal = qText.trim().toFloatOrNull()
    val hasGain = type !in setOf(EqFilterType.LP, EqFilterType.HP)
    val freqOk = freqVal != null && freqVal in 10f..24_000f
    val gainOk = !hasGain || (gainVal != null && gainVal in -12f..12f)
    val qOk = qVal != null && qVal in 0.1f..18f
    val valid = freqOk && gainOk && qOk

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑第 ${index + 1} 段参数") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("启用该滤波器", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    EqFilterType.entries.forEach { option ->
                        FilterChip(
                            selected = type == option,
                            onClick = { type = option },
                            label = { Text("${option.code} ${option.label}", style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }
                OutlinedTextField(
                    value = freqText,
                    onValueChange = { freqText = it },
                    label = { Text("频率 (Hz)") },
                    supportingText = { Text("范围 10 – 24000 Hz") },
                    isError = !freqOk,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                if (hasGain) {
                    OutlinedTextField(
                        value = gainText,
                        onValueChange = { gainText = it },
                        label = { Text("增益 (dB)") },
                        supportingText = { Text("范围 -12.0 至 +12.0 dB") },
                        isError = !gainOk,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                }
                OutlinedTextField(
                    value = qText,
                    onValueChange = { qText = it },
                    label = { Text("Q 值") },
                    supportingText = { Text("范围 0.10 – 18.00") },
                    isError = !qOk,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = {
                    onConfirm(
                        freqVal ?: band.frequency,
                        if (hasGain) (gainVal ?: band.gainDb) else 0f,
                        qVal ?: band.q,
                        type,
                        enabled,
                    )
                },
            ) { Text("应用") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun AnimatedEqBars(
    active: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "eqBars")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "eqBarPhase",
    )
    val energy by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow),
        label = "eqBarEnergy",
    )
    val restHeights = remember { listOf(0.42f, 0.72f, 0.92f, 0.62f, 0.36f) }
    val speeds = remember { listOf(1f, 1.35f, 1.15f, 1.5f, 0.95f) }
    val offsets = remember { listOf(0f, 1.2f, 2.4f, 3.6f, 4.8f) }

    Canvas(modifier) {
        val count = restHeights.size
        val barWidth = size.width / (count * 2f - 1f)
        val radius = CornerRadius(barWidth / 2f, barWidth / 2f)
        for (i in 0 until count) {
            val wave = ((sin(phase * speeds[i] + offsets[i]) + 1f) * 0.5f)
            val animatedFrac = (0.28f + wave * 0.68f).coerceIn(0.24f, 0.96f)
            val frac = restHeights[i] * (1f - energy) + animatedFrac * energy
            val barHeight = size.height * frac
            val left = i * barWidth * 2f
            val top = (size.height - barHeight) * 0.5f
            drawRoundRect(
                color = color,
                topLeft = Offset(left, top),
                size = Size(barWidth, barHeight),
                cornerRadius = radius,
            )
        }
    }
}

@Composable
private fun EqResponseCurve(
    preampDb: Float,
    bands: List<EqBand>,
    active: Boolean,
    animate: Boolean,
    onBandClick: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val sampleCount = 96
    val minLog = remember { ln(20.0) }
    val maxLog = remember { ln(20_000.0) }

    val targetSamples = remember(preampDb, bands, active) {
        FloatArray(sampleCount) { index ->
            if (!active) 0f else {
                val t = index / (sampleCount - 1).toDouble()
                val freq = exp(minLog + (maxLog - minLog) * t).toFloat()
                computeResponseDb(preampDb, bands, freq)
            }
        }
    }

    // Real-time instant snap while dragging; smooth spring morph on preset/import/toggle changes.
    var startSamples by remember { mutableStateOf(targetSamples) }
    var displayedSamples by remember { mutableStateOf(targetSamples) }
    val morph = remember { Animatable(1f) }
    LaunchedEffect(targetSamples, animate) {
        if (!animate) {
            morph.snapTo(1f)
            startSamples = targetSamples
            displayedSamples = targetSamples
            return@LaunchedEffect
        }
        startSamples = displayedSamples
        morph.snapTo(0f)
        morph.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioLowBouncy,
                stiffness = Spring.StiffnessMediumLow,
            ),
        ) {
            val f = value
            displayedSamples = FloatArray(sampleCount) { i ->
                startSamples[i] + (targetSamples[i] - startSamples[i]) * f
            }
        }
        displayedSamples = targetSamples
    }

    val curve = if (!animate) targetSamples else displayedSamples
    val lineColor by animateColorAsState(
        targetValue = if (active) colors.primary else colors.outline,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "eqCurveLine",
    )
    val fillAlpha by animateFloatAsState(
        targetValue = if (active) 0.30f else 0.10f,
        animationSpec = tween(220),
        label = "eqCurveFill",
    )
    val dotScale by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium),
        label = "eqCurveDots",
    )
    val gridColor = colors.outlineVariant.copy(alpha = 0.50f)
    val zeroLineColor = colors.outline.copy(alpha = 0.65f)
    val dotCenterColor = colors.surfaceContainer

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = colors.surfaceContainer,
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 10.dp)) {
            Canvas(Modifier.fillMaxWidth().weight(1f)) {
                val w = size.width
                val h = size.height
                val rangeDb = 15f
                fun dbToY(db: Float): Float = (h * 0.5f) - (db.coerceIn(-rangeDb, rangeDb) / rangeDb) * (h * 0.44f)

                drawLine(gridColor, Offset(0f, dbToY(12f)), Offset(w, dbToY(12f)), strokeWidth = 1f)
                drawLine(zeroLineColor, Offset(0f, dbToY(0f)), Offset(w, dbToY(0f)), strokeWidth = 1.5f)
                drawLine(gridColor, Offset(0f, dbToY(-12f)), Offset(w, dbToY(-12f)), strokeWidth = 1f)

                for (freq in listOf(62.0, 250.0, 1000.0, 4000.0, 16000.0)) {
                    val x = ((ln(freq) - minLog) / (maxLog - minLog)).toFloat() * w
                    drawLine(gridColor, Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
                }

                val linePath = Path()
                val fillPath = Path()
                val zeroY = dbToY(0f)
                for (i in 0 until sampleCount) {
                    val x = (i / (sampleCount - 1).toFloat()) * w
                    val y = dbToY(curve[i])
                    if (i == 0) {
                        linePath.moveTo(x, y)
                        fillPath.moveTo(x, zeroY)
                        fillPath.lineTo(x, y)
                    } else {
                        linePath.lineTo(x, y)
                        fillPath.lineTo(x, y)
                    }
                }
                fillPath.lineTo(w, zeroY)
                fillPath.close()

                drawPath(
                    path = fillPath,
                    brush = Brush.verticalGradient(listOf(lineColor.copy(alpha = fillAlpha), Color.Transparent)),
                )
                drawPath(
                    path = linePath,
                    color = lineColor,
                    style = Stroke(width = 3.5f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )

                if (dotScale > 0.05f) {
                    for (band in bands) {
                        if (!band.enabled) continue
                        val t = ((ln(band.frequency.toDouble().coerceIn(20.0, 20_000.0)) - minLog) / (maxLog - minLog)).toFloat()
                        val idx = (t * (sampleCount - 1)).toInt().coerceIn(0, sampleCount - 1)
                        val cx = t * w
                        val cy = dbToY(curve[idx])
                        drawCircle(lineColor.copy(alpha = 0.25f), radius = 9f * dotScale, center = Offset(cx, cy))
                        drawCircle(lineColor, radius = 4.6f * dotScale, center = Offset(cx, cy))
                        drawCircle(dotCenterColor, radius = 2.0f * dotScale, center = Offset(cx, cy))
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                for (label in listOf("20Hz", "62", "250", "1k", "4k", "16k")) {
                    Text(label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

private fun shortDb(db: Float): String =
    if (abs(db) < 0.05f) "0.0" else String.format(Locale.US, "%+.1f", db)

private fun compactFreq(freqHz: Float): String = when {
    freqHz >= 1000f -> {
        val khz = freqHz / 1000f
        if (abs(khz - khz.toInt()) < 0.05f) "${khz.toInt()}k"
        else String.format(Locale.US, "%.1fk", khz)
    }
    abs(freqHz - freqHz.toInt()) < 0.1f -> "${freqHz.toInt()}"
    else -> String.format(Locale.US, "%.1f", freqHz)
}

private fun formatPlain(value: Float): String =
    if (abs(value - value.toInt()) < 0.05f) value.toInt().toString()
    else String.format(Locale.US, "%.1f", value)

private fun queryDisplayName(context: android.content.Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()
