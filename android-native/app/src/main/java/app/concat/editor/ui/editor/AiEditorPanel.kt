// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 TernakRejeki (TerKlipCut)

package app.concat.editor.ui.editor

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.concat.editor.ai.AiChatMessage
import app.concat.editor.ai.AiConfig
import app.concat.editor.ai.AiEditorClient
import app.concat.editor.ai.AiMode
import app.concat.editor.ai.AiSettings
import app.concat.editor.api.Commands
import app.concat.editor.api.ProjectView
import app.concat.editor.concat
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

data class AiEditorUi(
    val messages: List<AiChatMessage> = emptyList(),
    val thinking: Boolean = false,
    val settings: AiSettings = AiSettings(),
)

class AiEditorViewModel(application: Application) : AndroidViewModel(application) {
    private val _ui = MutableStateFlow(AiEditorUi(settings = AiConfig.load(application)))
    val ui: StateFlow<AiEditorUi> = _ui

    fun reloadSettings() {
        _ui.update { it.copy(settings = AiConfig.load(getApplication())) }
    }

    fun saveSettings(settings: AiSettings) {
        AiConfig.save(getApplication(), settings)
        _ui.update { it.copy(settings = settings) }
    }

    fun clearChat() {
        _ui.update { it.copy(messages = emptyList()) }
    }

    fun send(prompt: String, editor: EditorViewModel) {
        val text = prompt.trim()
        if (text.isEmpty() || _ui.value.thinking) return
        val settings = AiConfig.load(getApplication())
        _ui.update { it.copy(settings = settings) }
        if (!settings.isReady) {
            _ui.update {
                it.copy(
                    messages = it.messages + AiChatMessage(
                        role = "assistant",
                        text = if (settings.mode == AiMode.GEMINI) {
                            "Masukkan Gemini API Key gratis dulu lewat tombol Atur AI di kanan atas."
                        } else {
                            "Masukkan URL Server / Local Bridge dulu lewat tombol Atur AI di kanan atas."
                        },
                        isError = true,
                    ),
                )
            }
            return
        }

        val historyBefore = _ui.value.messages
        _ui.update {
            it.copy(
                thinking = true,
                messages = it.messages + AiChatMessage(role = "user", text = text),
            )
        }

        viewModelScope.launch {
            try {
                val editorState = editor.ui.value
                val snapshot = AiEditorClient.buildProjectSnapshot(
                    view = editorState.view,
                    position = editorState.position,
                    selectedClipId = editorState.selected,
                )
                val plan = AiEditorClient.planEdit(settings, text, historyBefore, snapshot)
                val appliedCount = executeCommands(plan.commands, editor)
                _ui.update {
                    it.copy(
                        thinking = false,
                        messages = it.messages + AiChatMessage(
                            role = "assistant",
                            text = plan.reply,
                            appliedOps = appliedCount,
                        ),
                    )
                }
            } catch (error: Exception) {
                _ui.update {
                    it.copy(
                        thinking = false,
                        messages = it.messages + AiChatMessage(
                            role = "assistant",
                            text = "Gagal: ${error.message ?: "terjadi kesalahan"}",
                            isError = true,
                        ),
                    )
                }
            }
        }
    }

    private fun executeCommands(commands: List<JSONObject>, editor: EditorViewModel): Int {
        if (commands.isEmpty()) return 0
        val api = getApplication<Application>().concat.api
        val path = editor.path

        val wireOps = mutableListOf<JSONObject>()
        var specialCount = 0

        for (cmd in commands) {
            when (cmd.optString("op")) {
                "_undo" -> {
                    editor.undo()
                    specialCount++
                }
                "_redo" -> {
                    editor.redo()
                    specialCount++
                }
                "_seek" -> {
                    editor.scrubTo(cmd.optDouble("time", 0.0))
                    specialCount++
                }
                "_setVideo" -> {
                    val w = cmd.optInt("width", 1080)
                    val h = cmd.optInt("height", 1920)
                    editor.setAspect(w, h)
                    specialCount++
                }
                else -> {
                    if (cmd.optString("op").isNotBlank()) wireOps.add(cmd)
                }
            }
        }

        if (wireOps.isNotEmpty()) {
            editor.edit("AI Editor") {
                val payload = if (wireOps.size == 1) wireOps[0] else Commands.batch(wireOps)
                api.apply(path, payload)
            }
        }
        return wireOps.size + specialCount
    }
}

@Composable
fun AiEditorPanel(
    ai: AiEditorViewModel,
    editor: EditorViewModel,
    onClose: () -> Unit,
) {
    val state by ai.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var draft by remember { mutableStateOf("") }
    var showConfig by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) { ai.reloadSettings() }
    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) {
            listState.animateScrollToItem(state.messages.lastIndex)
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 260.dp, max = 380.dp)
            .clip(RoundedCornerShape(topStart = Radii.lg, topEnd = Radii.lg))
            .background(ConcatColors.launchPanel)
            .border(1.dp, ConcatColors.line, RoundedCornerShape(topStart = Radii.lg, topEnd = Radii.lg))
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
    ) {
        // Header
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ConcatIcon(ConcatIcons.Sparkle, tint = ConcatColors.accent, size = 18.dp)
            Spacer(Modifier.width(6.dp))
            Text("TerKlipCut AI", style = ConcatType.heading, color = ConcatColors.fg)
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .clip(RoundedCornerShape(Radii.sm))
                    .background(if (state.settings.isReady) ConcatColors.panel else Color(0xFF3A2323))
                    .clickable { showConfig = true }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                val badge = when {
                    !state.settings.isReady -> "Atur AI"
                    state.settings.mode == AiMode.GEMINI -> "Gemini"
                    else -> "Bridge"
                }
                Text(
                    badge,
                    style = ConcatType.badge.copy(fontSize = 11.sp),
                    color = if (state.settings.isReady) ConcatColors.accent else Color(0xFFFF8A80),
                )
            }
            Spacer(Modifier.weight(1f))
            if (state.messages.isNotEmpty()) {
                TextButton(onClick = ai::clearChat) {
                    Text("Reset", color = ConcatColors.fgMuted, fontSize = 12.sp)
                }
            }
            IconAction(ConcatIcons.Sliders, "Atur AI", onClick = { showConfig = true }, size = 18.dp, box = 34.dp)
            IconAction(ConcatIcons.Close, "Tutup AI", onClick = onClose, size = 18.dp, box = 34.dp)
        }

        Spacer(Modifier.height(6.dp))

        // Chat area or quick prompts
        if (state.messages.isEmpty()) {
            Column(
                Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    if (state.settings.isReady) {
                        "Ketik perintah edit video bertahap. Timeline & preview langsung ter-update."
                    } else {
                        "Hubungkan Gemini API Key gratis (AI Studio) atau Local Bridge dulu."
                    },
                    style = ConcatType.label,
                    color = ConcatColors.fgMuted,
                )
                Spacer(Modifier.height(10.dp))
                val suggestions = listOf(
                    "Potong klip di playhead",
                    "Tambah judul hook 3 detik di awal",
                    "Percepat klip ini jadi 1.5x",
                    "Kecilkan volume klip ini jadi 25%",
                    "Ubah rasio jadi 9:16",
                )
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    suggestions.forEach { suggestion ->
                        ChoiceChip(
                            text = suggestion,
                            selected = false,
                            onClick = {
                                if (!state.settings.isReady) {
                                    showConfig = true
                                } else {
                                    ai.send(suggestion, editor)
                                }
                            },
                        )
                    }
                }
                if (!state.settings.isReady) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(onClick = { showConfig = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("Atur Gemini API Key / Local Bridge")
                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(state.messages) { msg ->
                    val isUser = msg.role == "user"
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
                    ) {
                        Column(
                            Modifier
                                .fillMaxWidth(0.88f)
                                .clip(RoundedCornerShape(Radii.md))
                                .background(
                                    when {
                                        msg.isError -> Color(0xFF3A1F1F)
                                        isUser -> ConcatColors.accent.copy(alpha = 0.18f)
                                        else -> ConcatColors.panel
                                    },
                                )
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                        ) {
                            Text(
                                msg.text,
                                style = ConcatType.label.copy(fontSize = 13.sp),
                                color = if (msg.isError) Color(0xFFFF9E9E) else ConcatColors.fg,
                            )
                            if (msg.appliedOps > 0) {
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    "✓ ${msg.appliedOps} aksi diterapkan ke timeline",
                                    style = ConcatType.badge.copy(fontSize = 10.sp),
                                    color = ConcatColors.accent,
                                )
                            }
                        }
                    }
                }
                if (state.thinking) {
                    item {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(vertical = 4.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = ConcatColors.accent,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("AI sedang menyusun edit...", style = ConcatType.label, color = ConcatColors.fgMuted)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // Input row
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radii.md))
                .background(ConcatColors.panel)
                .border(1.dp, ConcatColors.lineStrong, RoundedCornerShape(Radii.md))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) {
                if (draft.isEmpty()) {
                    Text(
                        "Contoh: potong detik ke-2, tambah judul...",
                        style = ConcatType.label,
                        color = ConcatColors.fgDim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    textStyle = ConcatType.label.copy(color = ConcatColors.fg, fontSize = 14.sp),
                    cursorBrush = SolidColor(ConcatColors.accent),
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.width(8.dp))
            val canSend = draft.isNotBlank() && !state.thinking
            Box(
                Modifier
                    .clip(RoundedCornerShape(Radii.sm))
                    .background(if (canSend) ConcatColors.accent else ConcatColors.raised)
                    .clickable(enabled = canSend) {
                        val toSend = draft
                        draft = ""
                        ai.send(toSend, editor)
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    "Kirim",
                    style = ConcatType.badge.copy(fontWeight = FontWeight.SemiBold),
                    color = if (canSend) Color.Black else ConcatColors.fgDim,
                )
            }
        }
    }

    if (showConfig) {
        AiSettingsDialog(
            initial = state.settings,
            onDismiss = { showConfig = false },
            onSave = { updated ->
                ai.saveSettings(updated)
                showConfig = false
            },
            onOpenAiStudio = { AiConfig.openAiStudioKeyPage(context) },
        )
    }
}

@Composable
fun AiSettingsDialog(
    initial: AiSettings,
    onDismiss: () -> Unit,
    onSave: (AiSettings) -> Unit,
    onOpenAiStudio: () -> Unit,
) {
    var mode by remember { mutableStateOf(initial.mode) }
    var geminiKey by remember { mutableStateOf(initial.geminiApiKey) }
    var geminiModel by remember { mutableStateOf(initial.geminiModel) }
    var bridgeUrl by remember { mutableStateOf(initial.bridgeUrl) }
    var bridgeToken by remember { mutableStateOf(initial.bridgeToken) }
    var showKey by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pengaturan TerKlipCut AI") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip("Gemini Gratis", selected = mode == AiMode.GEMINI, onClick = { mode = AiMode.GEMINI })
                    ChoiceChip("Server / Bridge", selected = mode == AiMode.BRIDGE, onClick = { mode = AiMode.BRIDGE })
                }

                if (mode == AiMode.GEMINI) {
                    Text(
                        "Pakai API Key gratis dari Google AI Studio (tanpa langganan bulanan).",
                        fontSize = 12.sp,
                        color = ConcatColors.fgMuted,
                    )
                    OutlinedButton(onClick = onOpenAiStudio, modifier = Modifier.fillMaxWidth()) {
                        Text("Ambil Gemini API Key Gratis")
                    }
                    OutlinedTextField(
                        value = geminiKey,
                        onValueChange = { geminiKey = it },
                        label = { Text("Gemini API Key") },
                        singleLine = true,
                        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { showKey = !showKey }) {
                                Text(if (showKey) "Hide" else "Show", fontSize = 11.sp)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = geminiModel,
                        onValueChange = { geminiModel = it },
                        label = { Text("Model Gemini") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(
                        "Arahkan ke Local Dev Bridge (laptop via adb reverse / WiFi) atau Backend VPS/Vercel kamu.",
                        fontSize = 12.sp,
                        color = ConcatColors.fgMuted,
                    )
                    OutlinedTextField(
                        value = bridgeUrl,
                        onValueChange = { bridgeUrl = it },
                        label = { Text("Endpoint URL") },
                        placeholder = { Text("http://127.0.0.1:8787/api/chat") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = bridgeToken,
                        onValueChange = { bridgeToken = it },
                        label = { Text("Bearer Token (opsional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        AiSettings(
                            mode = mode,
                            geminiApiKey = geminiKey,
                            geminiModel = geminiModel,
                            bridgeUrl = bridgeUrl,
                            bridgeToken = bridgeToken,
                        ),
                    )
                },
            ) {
                Text("Simpan")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Batal") }
        },
    )
}
