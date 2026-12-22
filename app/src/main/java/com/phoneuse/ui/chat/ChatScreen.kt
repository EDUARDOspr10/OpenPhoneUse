package com.phoneuse.ui.chat

import com.phoneuse.i18n.tr
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.withFrameNanos
import com.phoneuse.chat.MessageRole
import kotlinx.coroutines.launch
import com.phoneuse.app.GiovannaSpeaker
import com.phoneuse.app.GeminiLiveSession
import com.phoneuse.app.MessageWatcher
import com.phoneuse.app.TermuxBridge
import androidx.compose.material3.FloatingActionButton
import java.time.ZonedDateTime
import com.phoneuse.app.ChatCard
import com.phoneuse.chat.Attachment
import com.phoneuse.files.AttachmentStore
import com.phoneuse.phone.NotificationStore
import com.phoneuse.proactive.ProactiveSystem
import com.phoneuse.today.TodayLoader
import com.phoneuse.today.TodaySummary
import com.phoneuse.today.TodayTile
import com.phoneuse.ui.home.runNudgeAction
import com.phoneuse.ui.theme.FastTag
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.pu
import com.phoneuse.ui.fold.FoldLayoutPolicy

/** Where the chat pane sits in the fold layouts (FoldLayoutPolicy). */
enum class ChatPaneLayout {
    NORMAL,

    /** Beside the unfolded result pane: the pane's card is not repeated in the conversation. */
    BESIDE_RESULT,

    /** A small window beside the app being operated (board UnfoldedSplit): progress header and the current request only. */
    PROGRESS,
}

/**
 * The chat screen: top bar (☰, model chip, 새 대화), the home screen or the conversation,
 * a question card when the agent asks, and the composer. Lays itself out above the keyboard.
 * The composer draft ([input]) is owned by the caller so it survives moving between layouts (fold/unfold).
 */
@Composable
fun ChatScreen(
    vm: ChatViewModel,
    current: Long?,
    attach: AttachActions,
    model: String,
    fast: Boolean,
    showMenuButton: Boolean,
    onMenu: () -> Unit,
    onModelChip: () -> Unit,
    input: TextFieldValue,
    onInput: (TextFieldValue) -> Unit,
    onAppendSpeech: (String) -> Unit,
    modifier: Modifier = Modifier,
    memoryIds: Set<Long>? = null,
    onForgetMemory: (Long) -> Unit = {},
    memoryTexts: Set<String>? = null,
    onRestoreMemory: (com.phoneuse.chat.ForgottenMemory) -> Unit = {},
    onOpenMemory: () -> Unit = {},
    layout: ChatPaneLayout = ChatPaneLayout.NORMAL,
    /** Board Digest, from the home notification tile. */
    onOpenDigest: () -> Unit = {},
    /** Scroll position and attach sheet; held by the caller so they survive flex mode, where no chat is drawn. */
    paneState: ChatPaneState = remember { ChatPaneState() },
) {
    val c = pu
    val messages by vm.messages.collectAsState()
    val conversations by vm.conversations.collectAsState()
    val live by vm.live.collectAsState()
    val running by vm.running.collectAsState()
    val runningHere by vm.runningHere.collectAsState()
    val active by vm.activeConversation.collectAsState()
    val streaming by vm.streamingText.collectAsState()
    val liveSteps by vm.liveSteps.collectAsState()
    val liveSearches by vm.liveSearches.collectAsState()
    // Only the card of the run shown here; another chat's question shows as the banner below.
    val card by vm.cardHere.collectAsState()
    val anyCard by vm.card.collectAsState()
    val pending by vm.pending.collectAsState()

    val context = LocalContext.current
    LaunchedEffect(Unit) { com.phoneuse.app.GiovannaHabits.init(context) }
    LaunchedEffect(Unit) { com.phoneuse.app.GiovannaConnectors.init(context) }
    val scope = rememberCoroutineScope()
    val store = remember { AttachmentStore(context) }
    var attachOpen by paneState::attachOpen
    val focus = remember { FocusRequester() }
    var focusRequest by remember { mutableStateOf(0) }
    LaunchedEffect(focusRequest) {
        if (focusRequest > 0) runCatching { focus.requestFocus() }
    }

    val home = current == null && messages.isEmpty()
    val listState = paneState.listState(current)
    // Newest content is item 0 of the reversed list. The list keeps its position by item key, so a new
    // message would land below the screen: follow new messages and the start/end of a live answer.
    // Only for a change: coming back from flex mode keeps the position the user scrolled to.
    val followKey = Triple(current, messages.lastOrNull()?.id, live)
    val reveal = paneState.reveal
    LaunchedEffect(followKey, reveal) {
        if (paneState.follow.shouldFollow(followKey) && !home) listState.animateScrollToItem(0)
        // Opened from a result notification: once that conversation's answer is here, show it from its start.
        val newest = messages.lastOrNull()
        if (reveal != null && reveal == current && !live && newest?.conversationId == reveal && newest.role == MessageRole.ASSISTANT) {
            paneState.reveal = null
            withFrameNanos { }
            revealNewestStart(listState)
        }
    }
    val liveCallOn by GeminiLiveSession.isConnected.collectAsState()
    val liveMuted by GeminiLiveSession.isMuted.collectAsState()
    val livePaused by GeminiLiveSession.isPaused.collectAsState()
    val liveStatus by GeminiLiveSession.connectionStatus.collectAsState()
    val liveTokens by GeminiLiveSession.liveTokens.collectAsState()
    val liveTranscript by GeminiLiveSession.liveTranscript.collectAsState()
    val lastMsg = messages.lastOrNull()
        LaunchedEffect(messages.size, lastMsg?.id, live, liveCallOn) {
        val attDir = java.io.File(context.filesDir, com.phoneuse.chat.AttachmentFiles.DIR)
        var latestImgUri: String? = null
        val summaryLines = messages.takeLast(8).mapNotNull { m ->
            val who = if (m.role == MessageRole.USER) "Eduardo" else "Giovanna (Chat)"
            val imgAtt = m.attachments.lastOrNull { it.kind == com.phoneuse.chat.AttachmentKind.IMAGE }
            if (imgAtt != null) {
                val f = com.phoneuse.chat.AttachmentFiles.resolve(imgAtt, attDir)
                if (f != null && f.exists()) {
                    latestImgUri = android.net.Uri.fromFile(f).toString()
                }
            }
            val clean = m.text.trim()
            val tag = if (imgAtt != null) " [Imagem anexada]" else ""
            if (clean.isBlank() && tag.isEmpty()) null else "$who:$tag ${clean.take(300)}".trim()
        }
        context.applicationContext.getSharedPreferences("live_voice_prefs", android.content.Context.MODE_PRIVATE)
            .edit().putString("recent_text_chat_image", latestImgUri.orEmpty()).apply()

        val arrivedNow = !live && lastMsg != null && lastMsg.role == MessageRole.ASSISTANT && lastMsg.text.isNotBlank()
        GeminiLiveSession.syncChatContext(context, summaryLines, notifyIfInCall = arrivedNow && liveCallOn)

        if (arrivedNow && !liveCallOn && !GeminiLiveSession.isConnected.value) {
            com.phoneuse.app.AppDebugLog.log("TTS", "Voz Neural lendo resposta (${lastMsg!!.text.length} chars)")
            GiovannaSpeaker.speak(context, lastMsg.text)
        } else if (liveCallOn && lastMsg != null && lastMsg.role == MessageRole.ASSISTANT) {
            com.phoneuse.app.AppDebugLog.log("TTS_BLOCKED", "Voz Neural bloqueada durante Chamada Ao Vivo")
        }
    }

    fun submit() {
        val t = input.text
        if (t.isBlank() && pending.isEmpty()) return
        if (liveCallOn && (t.isNotBlank() || pending.isNotEmpty())) {
            val attDir = java.io.File(context.filesDir, com.phoneuse.chat.AttachmentFiles.DIR)
            val imageUris = mutableListOf<String>()
            val extraTexts = mutableListOf<String>()
            pending.forEach { att ->
                if (att.kind == com.phoneuse.chat.AttachmentKind.IMAGE) {
                    val imgFile = com.phoneuse.chat.AttachmentFiles.resolve(att, attDir)
                    if (imgFile != null && imgFile.exists()) {
                        imageUris.add(android.net.Uri.fromFile(imgFile).toString())
                    }
                } else if (!att.text.isNullOrBlank()) {
                    extraTexts.add("Arquivo anexado (${att.name ?: "texto"}):\n${att.text}")
                }
            }
            val caption = buildString {
                if (t.isNotBlank()) append(t.trim())
                if (extraTexts.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append(extraTexts.joinToString("\n\n"))
                }
            }.ifBlank { "Olha essa imagem que eu acabei de te mandar! O que você vê nela?" }

            if (imageUris.isNotEmpty()) {
                GeminiLiveSession.sendImageAndTextInCall(context, imageUris, caption)
              pending.toList().forEach { runCatching { vm.detach(it) } }
            } else {
                GeminiLiveSession.sendTextInCall(caption)
            }
            onInput(TextFieldValue(""))
            attachOpen = false
            return
        }
    


        when {
                
            vm.send(t) -> {
                onInput(TextFieldValue(""))
                attachOpen = false
            }
            
            pending.isNotEmpty() && (running || card != null) ->
                Toast.makeText(context, tr("You can send photos and files when the current task finishes", "사진과 파일은 지금 작업이 끝나면 보낼 수 있어요"), Toast.LENGTH_SHORT).show()
            runningHere -> Toast.makeText(context, tr("Your instruction is still here. Try Send again when the task finishes.", "지시가 입력창에 남아 있어요. 작업이 끝나면 다시 보내 주세요."), Toast.LENGTH_SHORT).show()
            running -> Toast.makeText(context, tr("You can send when the task in the other chat finishes", "다른 대화의 작업이 끝나면 보낼 수 있어요"), Toast.LENGTH_SHORT).show()
        }
    }

    val progress = layout == ChatPaneLayout.PROGRESS
    Column(modifier.fillMaxSize().background(c.bg)) {
        if (progress) {
            ProgressHeader(onStop = { vm.stop() })
        } else {
            TopBar(model, fast, showMenuButton, onMenu, onModelChip, onNewChat = { vm.newChat() })
        }
            
                    androidx.compose.runtime.DisposableEffect(liveCallOn) {
            val activity = context as? android.app.Activity
            activity?.volumeControlStream = if (liveCallOn) {
                android.media.AudioManager.STREAM_VOICE_CALL
            } else {
                android.media.AudioManager.USE_DEFAULT_STREAM_TYPE
            }
            onDispose {
                activity?.volumeControlStream = android.media.AudioManager.USE_DEFAULT_STREAM_TYPE
            }
                    }
        if (liveCallOn) {
            var callVol by remember { mutableStateOf(GeminiLiveSession.getSavedVolume(context)) }
            val (inTok, outTok, totTok) = liveTokens
            val estOut = if (outTok > 0) outTok else (liveTranscript.length / 4)
            val estTot = if (totTok > 0) totTok else (inTok + estOut)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Status: $liveStatus",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = c.text,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "Tokens: ${inTok}↑ ${estOut}↓ (${estTot})",
                    fontSize = 11.sp,
                    color = androidx.compose.ui.graphics.Color(0xFF38BDF8)
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                androidx.compose.material3.FilterChip(
                    selected = liveMuted,
                    onClick = { GeminiLiveSession.toggleMute() },
                    label = { Text(if (liveMuted) "Mic Mutado" else "Mutar Mic", fontSize = 11.sp) }
                )
                Spacer(Modifier.width(6.dp))
                androidx.compose.material3.FilterChip(
                    selected = livePaused,
                    onClick = { GeminiLiveSession.togglePause() },
                    label = { Text(if (livePaused) "Retomar" else "Pausar", fontSize = 11.sp) }
                )
                Spacer(Modifier.width(8.dp))
                Text("Vol:", fontSize = 12.sp, color = c.textSub)
                androidx.compose.material3.Slider(
                    value = callVol,
                    onValueChange = {
                        callVol = it
                        GeminiLiveSession.setCallVolume(context, it)
                    },
                    valueRange = 0.05f..1.0f,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
            }

                if (liveTranscript.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(androidx.compose.ui.graphics.Color(0xFF1E293B))
                        .padding(10.dp)
                ) {
                    Text(
                        text = "Giovanna: ${liveTranscript.trim().takeLast(350)}",
                        color = androidx.compose.ui.graphics.Color.White,
                        fontSize = 13.sp
                    )
                }
                }
                
                }
                
            
        val watchingOn by MessageWatcher.isWatching.collectAsState()
            Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp)
        ) {
                
            FloatingActionButton(
                onClick = { GeminiLiveSession.toggle(context) { ordem -> vm.startCardPrompt(ordem) } }
            ) {
                Text(
                    text = if (liveCallOn) "Encerrar Ao Vivo" else "Chamada Ao Vivo",
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
            }
                val vigiaSeconds by MessageWatcher.currentSeconds.collectAsState()
            var showVigiaDialog by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }

            FloatingActionButton(
                onClick = {
                    if (watchingOn) {
                        MessageWatcher.stop()
                        android.widget.Toast.makeText(context, "Vigia desativado", android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        showVigiaDialog = true
                    }
                },
                modifier = Modifier.padding(start = 8.dp)
            ) {
                val tempoLabel = MessageWatcher.formatLabel(vigiaSeconds)
                Text(
                    text = if (watchingOn) "Vigia $tempoLabel: ON" else "Vigia $tempoLabel: OFF",
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
            }

                    if (showVigiaDialog) {
                var vigiaPromptText by remember {
                    mutableStateOf(MessageWatcher.getSavedPrompt(context))
                }
                var allowedApps by remember {
                    mutableStateOf(MessageWatcher.getAllowedPackages(context))
                }
                var selectedSeconds by remember {
                    mutableStateOf(MessageWatcher.getSavedSeconds(context))
                }
                val timeOptions = listOf(0 to "Auto", 15 to "15s", 30 to "30s", 60 to "1 min", 300 to "5 min")

                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { showVigiaDialog = false },
                    title = { Text("Configurar Vigia Invisível") },
                    text = {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                            Text(
                                text = "Modo de disparo:",
                                modifier = Modifier.padding(bottom = 6.dp)
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(bottom = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                timeOptions.forEach { (sec, label) ->
                                    androidx.compose.material3.FilterChip(
                                        selected = selectedSeconds == sec,
                                        onClick = { selectedSeconds = sec },
                                        label = { Text(label) }
                                    )
                                }
                            }
                            Text(
                                text = "Quais apps ela pode responder por baixo dos panos?",
                                modifier = Modifier.padding(bottom = 6.dp)
                            )
                            MessageWatcher.SUPPORTED_APPS.forEach { (pkg, label) ->
                                val isChecked = allowedApps.contains(pkg)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            allowedApps = if (isChecked) allowedApps - pkg else allowedApps + pkg
                                        }
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    androidx.compose.material3.Checkbox(
                                        checked = isChecked,
                                        onCheckedChange = { checked ->
                                            allowedApps = if (checked) allowedApps + pkg else allowedApps - pkg
                                        }
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(text = label)
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            androidx.compose.material3.OutlinedTextField(
                                value = vigiaPromptText,
                                onValueChange = { vigiaPromptText = it },
                                label = { Text("Instrução de resposta (ex: responder só fulano)") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 2,
                                maxLines = 4
                            )
                        }
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(
                            onClick = {
                                if (allowedApps.isEmpty()) {
                                    Toast.makeText(context, "Marque pelo menos 1 aplicativo!", Toast.LENGTH_SHORT).show()
                                    return@TextButton
                                }
                                MessageWatcher.setAllowedPackages(context, allowedApps)
                                showVigiaDialog = false
                                MessageWatcher.startWithConfig(context, vigiaPromptText, selectedSeconds) { prompt ->
                                    vm.startCardPrompt(prompt)
                                }
                            }
                        ) {
                            Text("Iniciar")
                        }
                    },
                    dismissButton = {
                        androidx.compose.material3.TextButton(
                            onClick = { showVigiaDialog = false }
                        ) {
                            Text("Cancelar")
                        }
                    }
                )
                    }
                    
            
                        FloatingActionButton(
                onClick = {
                    val cmd = input.text.trim()
                    TermuxBridge.sendCommand(context, cmd)
                },
                modifier = Modifier.padding(start = 8.dp)
            ) {
                Text(
                    text = "Termux",
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
                        }
                        
                    var showVoiceDialog by remember { mutableStateOf(false) }
            var currentVoiceEngine by remember {
                mutableStateOf(GiovannaSpeaker.getSelectedEngine(context))
            }

            FloatingActionButton(
                onClick = { showVoiceDialog = true },
                modifier = Modifier.padding(start = 8.dp)
            ) {
                Text(
                    text = "Voz: ${GiovannaSpeaker.getEngineLabel(currentVoiceEngine)}",
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
            }

            if (showVoiceDialog) {
                var selectedEngine by remember { mutableStateOf(currentVoiceEngine) }
                var apiKeysInput by remember {
                    mutableStateOf(GiovannaSpeaker.getSavedApiKeysRaw(context, currentVoiceEngine))
                }
                val engines = listOf(
                    GiovannaSpeaker.ENGINE_ANDROID to "Celular",
                    GiovannaSpeaker.ENGINE_ELEVEN to "ElevenLabs",
                    GiovannaSpeaker.ENGINE_GROQ to "Groq TTS"
                )

                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { showVoiceDialog = false },
                    title = { Text("Voz da Giovanna") },
                    text = {
                        Column {
                            Text(
                                text = "Motor de voz (se a chave falhar/acabar, usa o Celular automaticamente):",
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                engines.forEach { (id, label) ->
                                    androidx.compose.material3.FilterChip(
                                        selected = selectedEngine == id,
                                        onClick = {
                                            selectedEngine = id
                                            apiKeysInput = GiovannaSpeaker.getSavedApiKeysRaw(context, id)
                                        },
                                        label = { Text(label) }
                                    )
                                }
                            }
                            if (selectedEngine != GiovannaSpeaker.ENGINE_ANDROID) {
                                androidx.compose.material3.OutlinedTextField(
                                    value = apiKeysInput,
                                    onValueChange = { apiKeysInput = it },
                                    label = { Text("Cole 1 ou várias chaves (uma por linha)") },
                                    modifier = Modifier.fillMaxWidth(),
                                    minLines = 2,
                                    maxLines = 4
                                )
                            }
                                                        Spacer(Modifier.height(10.dp))
                            var liveKeyInput by remember {
                                mutableStateOf(GeminiLiveSession.getLiveApiKey(context))
                            }
                            androidx.compose.material3.OutlinedTextField(
                                value = liveKeyInput,
                                onValueChange = {
                                    liveKeyInput = it
                                    GeminiLiveSession.saveLiveApiKey(context, it)
                                },
                                label = { Text("Chave Gemini (AIza...) para Chamada Ao Vivo") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                        }
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(
                            onClick = {
                                GiovannaSpeaker.saveConfig(context, selectedEngine, apiKeysInput)
                                currentVoiceEngine = selectedEngine
                                showVoiceDialog = false
                                GiovannaSpeaker.speak(
                                    context,
                                    "Voz salva! Se a chave acabar ou falhar, eu uso a voz do celular automaticamente."
                                )
                            }
                        ) {
                            Text("Salvar")
                        }
                    },
                    dismissButton = {
                        androidx.compose.material3.TextButton(
                            onClick = { showVoiceDialog = false }
                        ) {
                            Text("Cancelar")
                        }
                    }
                )
            }
                        var showHabitsDialog by remember { mutableStateOf(false) }

            FloatingActionButton(
                onClick = { showHabitsDialog = true },
                modifier = Modifier.padding(start = 8.dp)
            ) {
                Text(
                    text = "Memória",
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
            }

            if (showHabitsDialog) {
                var habitsList by remember {
                    mutableStateOf(com.phoneuse.app.GiovannaHabits.getHabits(context))
                }
                var newHabitInput by remember { mutableStateOf("") }

                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { showHabitsDialog = false },
                    title = { Text("Memória Permanente") },
                    text = {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                            Text(
                                text = "Regras e atalhos que a Giovanna sempre obedece:",
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                            habitsList.forEachIndexed { idx, habit ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "${idx + 1}. $habit",
                                        modifier = Modifier.weight(1f),
                                        fontSize = 13.sp
                                    )
                                    androidx.compose.material3.TextButton(
                                        onClick = {
                                            com.phoneuse.app.GiovannaHabits.removeHabitAt(context, idx)
                                            habitsList = com.phoneuse.app.GiovannaHabits.getHabits(context)
                                        }
                                    ) {
                                        Text("X")
                                    }
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            androidx.compose.material3.OutlinedTextField(
                                value = newHabitInput,
                                onValueChange = { newHabitInput = it },
                                label = { Text("Nova regra (ex: não abrir Termux)") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 2,
                                maxLines = 3
                            )
                        }
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(
                            onClick = {
                                if (newHabitInput.isNotBlank()) {
                                    com.phoneuse.app.GiovannaHabits.addHabit(newHabitInput, context)
                                    habitsList = com.phoneuse.app.GiovannaHabits.getHabits(context)
                                    newHabitInput = ""
                                } else {
                                    showHabitsDialog = false
                                }
                            }
                        ) {
                            Text(if (newHabitInput.isNotBlank()) "Adicionar" else "Fechar")
                        }
                    },
                    dismissButton = {
                        androidx.compose.material3.TextButton(
                            onClick = { showHabitsDialog = false }
                        ) {
                            Text("Sair")
                        }
                    }
                )
            }
                        val panelVisible by com.phoneuse.app.AgentCommandCenter.isPanelVisible.collectAsState()
            val activeAgents by com.phoneuse.app.AgentCommandCenter.agents.collectAsState()

            FloatingActionButton(
                onClick = { com.phoneuse.app.AgentCommandCenter.togglePanel() },
                modifier = Modifier.padding(start = 8.dp)
            ) {
                Text(
                    text = if (activeAgents.isEmpty()) "Central" else "Central (${activeAgents.size})",
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
            }
                   var showConnectorsDialog by remember { mutableStateOf(false) }
            val preview3d by com.phoneuse.app.GiovannaConnectors.active3dPreview.collectAsState()

            FloatingActionButton(
                onClick = { showConnectorsDialog = true },
                modifier = Modifier.padding(start = 8.dp)
            ) {
                Text(
                    text = "Conectores",
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
            }
            var showLogsDialog by remember { mutableStateOf(false) }
            FloatingActionButton(
                onClick = { showLogsDialog = true },
                modifier = Modifier.padding(start = 8.dp)
            ) {
                Text(
                    text = "Logs",
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
            }
         var show3dFilesDialog by remember { mutableStateOf(false) }
         FloatingActionButton(
             onClick = { show3dFilesDialog = true },
             modifier = Modifier.padding(start = 8.dp)
         ) {
             Text(
                 text = "3D",
                 modifier = Modifier.padding(horizontal = 12.dp)
             )
         }
         var showBuildsDialog by remember { mutableStateOf(false) }
         FloatingActionButton(
             onClick = { showBuildsDialog = true },
             modifier = Modifier.padding(start = 8.dp)
         ) {
             Text(
                 text = "Builds",
                 modifier = Modifier.padding(horizontal = 12.dp)
             )
         }
         if (showBuildsDialog) {
             BuildHistoryDialog(onDismiss = { showBuildsDialog = false })
         }

         if (show3dFilesDialog) {
             val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
             val modelsList = remember(show3dFilesDialog) {
                 downloadsDir?.listFiles()
                     ?.filter { it.isFile && (it.name.endsWith(".glb", true) || it.name.endsWith(".obj", true)) }
                     ?.sortedByDescending { it.lastModified() }
                     .orEmpty()
             }
             androidx.compose.material3.AlertDialog(
                 onDismissRequest = { show3dFilesDialog = false },
                 title = { Text("Modelos 3D (Downloads)") },
                 text = {
                     Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                         if (modelsList.isEmpty()) {
                             Text("Nenhum arquivo .glb ou .obj encontrado em Downloads.", fontSize = 13.sp)
                         } else {
                             modelsList.forEach { file ->
                                 Row(
                                     modifier = Modifier
                                         .fillMaxWidth()
                                         .padding(vertical = 4.dp)
                                         .clip(RoundedCornerShape(10.dp))
                                         .background(androidx.compose.ui.graphics.Color(0xFF1E293B))
                                         .clickable {
                                             show3dFilesDialog = false
                                             com.phoneuse.app.GiovannaConnectors.openLocalPreview(file.absolutePath, "Arquivo Local")
                                         }
                                         .padding(12.dp),
                                     verticalAlignment = Alignment.CenterVertically
                                 ) {
                                     Column(modifier = Modifier.weight(1f)) {
                                         Text(file.name, color = androidx.compose.ui.graphics.Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                         Text("${file.length() / 1024} KB", color = androidx.compose.ui.graphics.Color(0xFF94A3B8), fontSize = 11.sp)
                                     }
                                     Text("Abrir ▶", color = androidx.compose.ui.graphics.Color(0xFF38BDF8), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                 }
                             }
                         }
                     }
                 },
                 confirmButton = {
                     androidx.compose.material3.TextButton(onClick = { show3dFilesDialog = false }) { Text("Fechar") }
                 }
             )
         }

            if (showLogsDialog) {
                val currentLogs by com.phoneuse.app.AppDebugLog.logText.collectAsState()
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { showLogsDialog = false },
                    title = { Text("Diagnóstico & Logs Ao Vivo") },
                    text = {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState())
                                .clip(RoundedCornerShape(8.dp))
                                .background(androidx.compose.ui.graphics.Color(0xFF0F172A))
                                .padding(10.dp)
                        ) {
                            Text(
                                text = currentLogs,
                                color = androidx.compose.ui.graphics.Color(0xFF38BDF8),
                                fontSize = 11.sp
                            )
                        }
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(
                            onClick = { com.phoneuse.app.AppDebugLog.copyToClipboard(context) }
                        ) { Text("Copiar Log") }
                    },
                    dismissButton = {
                        Row {
                            androidx.compose.material3.TextButton(
                                onClick = { com.phoneuse.app.AppDebugLog.clear() }
                            ) { Text("Limpar") }
                            androidx.compose.material3.TextButton(
                                onClick = { showLogsDialog = false }
                            ) { Text("Fechar") }
                        }
                    }
                )
            }


            if (showConnectorsDialog) {
                var connList by remember {
                    mutableStateOf(com.phoneuse.app.GiovannaConnectors.getConnectors(context))
                }
                var editingId by remember { mutableStateOf<String?>(null) }
                var editKeyText by remember { mutableStateOf("") }
                var editModelText by remember { mutableStateOf("") }

                var newName by remember { mutableStateOf("") }
                var newCat by remember { mutableStateOf("TEXT") }
                var newUrl by remember { mutableStateOf("https://openrouter.ai") }
                var newModel by remember { mutableStateOf("") }
                var newKey by remember { mutableStateOf("") }

                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { showConnectorsDialog = false },
                    title = { Text("Conectores de IAs (MCP)") },
                    text = {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                            Text(
                                text = "Escolha quais IAs conectar e configure suas chaves:",
                                fontSize = 12.sp,
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                            connList.forEach { item ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(androidx.compose.ui.graphics.Color(0xFF1E293B))
                                        .padding(8.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        androidx.compose.material3.Checkbox(
                                            checked = item.enabled,
                                            onCheckedChange = { checked ->
                                                com.phoneuse.app.GiovannaConnectors.toggleConnector(context, item.id, checked)
                                                connList = com.phoneuse.app.GiovannaConnectors.getConnectors(context)
                                            }
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(item.name, color = androidx.compose.ui.graphics.Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                            Text("Tipo: ${item.category} | Chave: ${if (item.apiKey.isBlank()) "Não configurada" else "Salva ✓"}", color = androidx.compose.ui.graphics.Color(0xFF94A3B8), fontSize = 11.sp)
                                        }
                                        androidx.compose.material3.TextButton(
                                            onClick = {
                                                if (editingId == item.id) {
                                                    editingId = null
                                                } else {
                                                    editingId = item.id
                                                    editKeyText = item.apiKey
                                                    editModelText = item.modelId
                                                }
                                            }
                                        ) { Text("Chave", fontSize = 12.sp) }
                                        if (!item.id.startsWith("builtin_")) {
                                            androidx.compose.material3.TextButton(
                                                onClick = {
                                                    com.phoneuse.app.GiovannaConnectors.removeConnector(context, item.id)
                                                    connList = com.phoneuse.app.GiovannaConnectors.getConnectors(context)
                                                }
                                            ) { Text("X", fontSize = 12.sp) }
                                        }
                                    }

                                    if (editingId == item.id) {
                                        Spacer(Modifier.height(4.dp))
                                        androidx.compose.material3.OutlinedTextField(
                                            value = editKeyText,
                                            onValueChange = { editKeyText = it },
                                            label = { Text("API Key (${item.name})") },
                                            modifier = Modifier.fillMaxWidth(),
                                            singleLine = true
                                        )
                                        if (item.category == "TEXT") {
                                            Spacer(Modifier.height(4.dp))
                                            androidx.compose.material3.OutlinedTextField(
                                                value = editModelText,
                                                onValueChange = { editModelText = it },
                                                label = { Text("Modelo (ex: deepseek/deepseek-r1:free)") },
                                                modifier = Modifier.fillMaxWidth(),
                                                singleLine = true
                                            )
                                        }
                                        androidx.compose.material3.TextButton(
                                            onClick = {
                                                com.phoneuse.app.GiovannaConnectors.updateApiKey(context, item.id, editKeyText, editModelText)
                                                connList = com.phoneuse.app.GiovannaConnectors.getConnectors(context)
                                                editingId = null
                                                Toast.makeText(context, "Chave salva!", Toast.LENGTH_SHORT).show()
                                            }
                                        ) { Text("Salvar Chave") }
                                    }
                                }
                            }
                                                        Spacer(Modifier.height(12.dp))
                            Text("+ Adicionar Nova IA na Hora:", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Spacer(Modifier.height(4.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("TEXT" to "Texto/Código", "3D" to "3D", "IMAGE" to "Imagem").forEach { (cat, label) ->
                                    androidx.compose.material3.FilterChip(
                                        selected = newCat == cat,
                                        onClick = {
                                            newCat = cat
                                            newUrl = when (cat) {
                                                "3D" -> "https://tripo3d.ai"
                                                "IMAGE" -> "https://pollinations.ai"
                                                else -> "https://openrouter.ai"
                                            }
                                        },
                                        label = { Text(label, fontSize = 11.sp) }
                                    )
                                }
                            }
                            androidx.compose.material3.OutlinedTextField(
                                value = newName,
                                onValueChange = { newName = it },
                                label = { Text("Nome da IA (ex: Groq, Meshy, Qwen)") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            Spacer(Modifier.height(4.dp))
                            androidx.compose.material3.OutlinedTextField(
                                value = newUrl,
                                onValueChange = { newUrl = it },
                                label = { Text("URL da API") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            Spacer(Modifier.height(4.dp))
                            androidx.compose.material3.OutlinedTextField(
                                value = newModel,
                                onValueChange = { newModel = it },
                                label = { Text("ID do Modelo (ex: llama-3.3-70b-versatile)") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            Spacer(Modifier.height(4.dp))
                            androidx.compose.material3.OutlinedTextField(
                                value = newKey,
                                onValueChange = { newKey = it },
                                label = { Text("Sua API Key") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                        }
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(
                            onClick = {
                                if (newName.isNotBlank() && newKey.isNotBlank()) {
                                    com.phoneuse.app.GiovannaConnectors.addConnector(context, newName, newCat, newUrl, newModel, newKey)
                                    connList = com.phoneuse.app.GiovannaConnectors.getConnectors(context)
                                    newName = ""
                                    newModel = ""
                                    newKey = ""
                                    Toast.makeText(context, "Nova IA conectada!", Toast.LENGTH_SHORT).show()
                                } else {
                                    showConnectorsDialog = false
                                }
                            }
                        ) {
                            Text(if (newName.isNotBlank() && newKey.isNotBlank()) "Conectar IA" else "Concluir")
                        }
                    },
                    dismissButton = {
                        androidx.compose.material3.TextButton(
                            onClick = { showConnectorsDialog = false }
                        ) { Text("Fechar") }
                    }
                )
            }

            preview3d?.let { model ->
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { com.phoneuse.app.GiovannaConnectors.closePreview(deleteTemp = false) },
                    title = {
                        Column {
                            Text("Prévia 3D Interativa")
                            Text("Modelado por: ${model.sourceAi}", fontSize = 12.sp)
                        }
                    },
                    text = {
                        Column {
                            val host3d = listOf("appassets", "androidplatform", "net").joinToString(".")
                            val virtualUrl = "https://$host3d/model.glb"
                            androidx.compose.ui.viewinterop.AndroidView(
                                factory = { ctx ->
                                    android.webkit.WebView(ctx).apply {
                                        settings.javaScriptEnabled = true
                                        settings.domStorageEnabled = true
                                        webViewClient = object : android.webkit.WebViewClient() {
                                            override fun shouldInterceptRequest(
                                                view: android.webkit.WebView?,
                                                request: android.webkit.WebResourceRequest?
                                            ): android.webkit.WebResourceResponse? {
                                                if (request?.url?.toString()?.endsWith("/model.glb") == true) {
                                                    val f = java.io.File(model.tempFilePath)
                                                    if (f.exists()) {
                                                        val headers = mapOf("Access-Control-Allow-Origin" to "*")
                                                        return android.webkit.WebResourceResponse(
                                                            "model/gltf-binary",
                                                            "UTF-8",
                                                            200,
                                                            "OK",
                                                            headers,
                                                            java.io.FileInputStream(f)
                                                        )
                                                    }
                                                }
                                                return super.shouldInterceptRequest(view, request)
                                            }
                                        }
                                        val cdnHost = listOf("ajax", "googleapis", "com").joinToString(".")
                                        val scriptSrc = "https://$cdnHost/ajax/libs/model-viewer/3.5.0/model-viewer.min.js"
                                        val html = "<!DOCTYPE html><html><head>" +
                                            "<script type=\"module\" src=\"$scriptSrc\"></script>" +
                                            "<style>body{margin:0;background:#101622;} model-viewer{width:100%;height:260px;--poster-color:#101622;}</style>" +
                                            "</head><body>" +
                                            "<model-viewer src=\"$virtualUrl\" auto-rotate camera-controls shadow-intensity=\"1\" exposure=\"1.5\" environment-image=\"neutral\" bounds=\"tight\"></model-viewer>" +
                                            "</body></html>"
                                        loadDataWithBaseURL("https://$host3d/", html, "text/html", "UTF-8", null)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().height(260.dp)
                            )
                            Spacer(Modifier.height(6.dp))
                            Text("Gire com o dedo para conferir antes de salvar.", fontSize = 12.sp)
                        }
                    },
                    confirmButton = {
                        Row {
                            androidx.compose.material3.TextButton(
                                onClick = { com.phoneuse.app.GiovannaConnectors.approveAndSavePreview(context, openPrisma = false) }
                            ) { Text("Aprovar") }
                            androidx.compose.material3.TextButton(
                                onClick = { com.phoneuse.app.GiovannaConnectors.approveAndSavePreview(context, openPrisma = true) }
                            ) { Text("Aprovar + Prisma 3D") }
                        }
                    },
                    dismissButton = {
                        androidx.compose.material3.TextButton(
                            onClick = {
                                val p = model.prompt
                                com.phoneuse.app.GiovannaConnectors.closePreview(deleteTemp = false)
                                vm.startCardPrompt("Não aprovei o modelo anterior ($p). Crie uma nova versão diferente usando Termux + Trimesh!")
                            }
                        ) { Text("Refazer") }
                    }
                )
            }

                                            

            }
            
          
            val panelVisibleOuter by com.phoneuse.app.AgentCommandCenter.isPanelVisible.collectAsState()
        if (panelVisibleOuter) {
            val agentsList by com.phoneuse.app.AgentCommandCenter.agents.collectAsState()
            val logsList by com.phoneuse.app.AgentCommandCenter.logs.collectAsState()
            val totalTasks by com.phoneuse.app.AgentCommandCenter.tasksCount.collectAsState()
            val totalErrors by com.phoneuse.app.AgentCommandCenter.errorsCount.collectAsState()
            val successRate = if (totalTasks + totalErrors == 0) 100 else (totalTasks * 100) / (totalTasks + totalErrors)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(androidx.compose.ui.graphics.Color(0xFF101622))
                    .padding(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "AI Command Center - Giovanna Chief",
                        color = androidx.compose.ui.graphics.Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        modifier = Modifier.weight(1f)
                    )
                    androidx.compose.material3.TextButton(
                        onClick = { com.phoneuse.app.AgentCommandCenter.closePanel() }
                    ) {
                        Text("Fechar", color = androidx.compose.ui.graphics.Color(0xFF94A3B8))
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        Triple("${agentsList.size}", "Online", androidx.compose.ui.graphics.Color(0xFF22C55E)),
                        Triple("$totalTasks", "Tarefas", androidx.compose.ui.graphics.Color(0xFF38BDF8)),
                        Triple("$successRate%", "Sucesso", androidx.compose.ui.graphics.Color(0xFFA855F7)),
                        Triple("$totalErrors", "Erros", androidx.compose.ui.graphics.Color(0xFFEF4444))
                    ).forEach { (num, label, accent) ->
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(androidx.compose.ui.graphics.Color(0xFF1E293B))
                                .padding(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(num, color = accent, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text(label, color = androidx.compose.ui.graphics.Color(0xFF94A3B8), fontSize = 11.sp)
                        }
                    }
                }

                if (agentsList.isEmpty()) {
                    Text(
                        text = "Nenhum agente em execução. Peça para a Giovanna criar um!",
                        color = androidx.compose.ui.graphics.Color(0xFF94A3B8),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 6.dp)
                    )
                } else {
                    agentsList.forEach { ag ->
                        val statusColor = when (ag.status) {
                            com.phoneuse.app.AgentCommandCenter.AgentStatus.EXECUTING -> androidx.compose.ui.graphics.Color(0xFF22C55E)
                            com.phoneuse.app.AgentCommandCenter.AgentStatus.ANALYZING -> androidx.compose.ui.graphics.Color(0xFF38BDF8)
                            com.phoneuse.app.AgentCommandCenter.AgentStatus.WAITING -> androidx.compose.ui.graphics.Color(0xFFF59E0B)
                            com.phoneuse.app.AgentCommandCenter.AgentStatus.COMPLETED -> androidx.compose.ui.graphics.Color(0xFF22C55E)
                                com.phoneuse.app.AgentCommandCenter.AgentStatus.ERROR -> androidx.compose.ui.graphics.Color(0xFFEF4444)
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(androidx.compose.ui.graphics.Color(0xFF1E293B))
                                .padding(10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = ag.name,
                                    color = androidx.compose.ui.graphics.Color.White,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = "● ${ag.status.label}",
                                    color = statusColor,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Parar",
                                    color = androidx.compose.ui.graphics.Color(0xFFEF4444),
                                    fontSize = 11.sp,
                                    modifier = Modifier.clickable {
                                        com.phoneuse.app.AgentCommandCenter.stopAgent(ag.id)
                                    }
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            androidx.compose.material3.LinearProgressIndicator(
                                progress = { ag.progress },
                                modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(4.dp)),
                                color = statusColor,
                                trackColor = androidx.compose.ui.graphics.Color(0xFF334155)
                            )
                            Spacer(Modifier.height(4.dp))
                                                    var expanded by androidx.compose.runtime.remember(ag.id) { androidx.compose.runtime.mutableStateOf(true) }
                        Text(
                            text = if (expanded) "Ocultar detalhes ▲" else "Ler resposta completa ▼",
                            color = androidx.compose.ui.graphics.Color(0xFF38BDF8),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable { expanded = !expanded }.padding(vertical = 2.dp)
                        )
                        Text(
                            text = ag.lastOutput,
                            color = androidx.compose.ui.graphics.Color(0xFFCBD5E1),
                            fontSize = 12.sp,
                            maxLines = if (expanded) Int.MAX_VALUE else 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        }
                    }
                }

                if (logsList.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "LOG DE EVENTOS AO VIVO",
                        color = androidx.compose.ui.graphics.Color(0xFF64748B),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                                        androidx.compose.foundation.layout.Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 200.dp)
                            .verticalScroll(androidx.compose.foundation.rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        logsList.forEach { log ->
                            Text(
                                text = "[${log.time}] [${log.level}] ${log.message}",
                                color = androidx.compose.ui.graphics.Color(0xFF94A3B8),
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }
        }
        

        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (home) {
                val notifications = remember { NotificationStore.get(context) }
                val notificationVersion by notifications.changes.collectAsState()
                // Board Main "오늘 챙길 것": read again whenever a notification arrives or the home is shown.
                // A burst of notifications reads once: each arrival restarts this, and only the first read is
                // immediate (the loader queries SMS, the calendar and the notification store).
                val tilesLoaded = remember { booleanArrayOf(false) }
                val tiles by produceState(emptyList<TodayTile>(), notificationVersion) {
                    if (tilesLoaded[0]) kotlinx.coroutines.delay(TILES_DEBOUNCE_MS)
                    tilesLoaded[0] = true
                    value = try {
                        val now = ZonedDateTime.now()
                        TodaySummary.build(now, TodayLoader.load(context, now))
                    } catch (e: Exception) {
                        emptyList()
                    }
                }
                val proactive = remember { ProactiveSystem.get(context) }
                val nudgeLog by proactive.log.entries.collectAsState()
                HomeContent(
                    latest = conversations.firstOrNull(),
                    onQuickAction = { qa ->
                        onInput(TextFieldValue(qa.prompt, TextRange(qa.prompt.length)))
                        focusRequest++
                    },
                    onContinue = { vm.select(it) },
                    modifier = Modifier.fillMaxSize(),
                    tiles = tiles,
                    tileActions = TodayTileActions(
                        onParcel = {
                            onInput(TextFieldValue(TodaySummary.PARCEL_PROMPT, TextRange(TodaySummary.PARCEL_PROMPT.length)))
                            focusRequest++
                        },
                        onDigest = onOpenDigest,
                        // The event by its time only (its title may come from someone else's invitation).
                        onEvent = { item ->
                            if (!vm.startCardPrompt(tr("Show my ${item.time} event today as a card", "오늘 ${item.time} 일정 카드로 보여줘"))) {
                                Toast.makeText(context, tr("You can do that when the current task finishes", "지금 작업이 끝나면 할 수 있어요"), Toast.LENGTH_SHORT).show()
                            }
                        },
                    ),
                    nudgeLog = nudgeLog,
                    onNudgeAction = { sent, action -> runNudgeAction(context, sent.dedupeKey, action) { vm.startCardPrompt(it) } },
                    onNudgeClose = { proactive.ignored(it.dedupeKey) },
                )
            } else {
                MessageList(
                    if (progress) FoldLayoutPolicy.latestExchange(messages) else messages,
                    live, streaming, liveSteps, listState, Modifier.fillMaxSize(),
                    liveSearches = liveSearches,
                    memoryIds = memoryIds,
                    onForgetMemory = onForgetMemory,
                    memoryTexts = memoryTexts,
                    onRestoreMemory = onRestoreMemory,
                    onOpenMemory = onOpenMemory,
                    paneCardKey = if (layout == ChatPaneLayout.BESIDE_RESULT) FoldLayoutPolicy.resultCard(messages)?.key else null,
                    // A card button that needs the agent sends its text as the next message here.
                    onCardPrompt = { text ->
                        if (!vm.sendCardPrompt(text)) Toast.makeText(context, tr("You can do that when the current task finishes", "지금 작업이 끝나면 할 수 있어요"), Toast.LENGTH_SHORT).show()
                    },
                )
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom))
                .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AnimatedVisibility(
                visible = card != null,
                enter = fadeIn() + slideInVertically { it / 3 },
                exit = fadeOut() + slideOutVertically { it / 3 },
            ) {
                // Keep showing the last card while it animates out.
                var shown by remember { mutableStateOf<ChatCard?>(null) }
                card?.let { shown = it }
                shown?.let { ChatCardView(it, onAnswer = { id, text -> vm.answer(id, text) }) }
            }
            if (running && !runningHere) {
                OtherRunBanner(asking = anyCard != null && card == null, onShow = { active?.let { vm.select(it) } })
            }
            if (pending.isNotEmpty() || attach.busy()) {
                PendingAttachments(
                    pending,
                    busy = attach.busy(),
                    onRemove = { a ->
                        vm.detach(a)
                        scope.launch { store.discard(listOf(a)) }
                    },
                )
            }
            AnimatedVisibility(
                visible = attachOpen,
                enter = fadeIn() + slideInVertically { it / 3 },
                exit = fadeOut() + slideOutVertically { it / 3 },
            ) {
                AttachSheet(attach)
            }
            Composer(
                conversationId = current,
                value = input,
                onValueChange = onInput,
                onAppendSpeech = onAppendSpeech,
                placeholder = when {
                    card is ChatCard.Confirm -> tr("Say here if you want it different", "다르게 하려면 여기에 말해요")
                    card is ChatCard.Ask -> tr("You can type another answer", "다른 답을 써도 돼요")
                    progress && runningHere -> tr("Instruct differently", "다르게 지시")
                    runningHere -> tr("You can instruct while I work", "작업 중에도 지시할 수 있어요")
                    attachOpen || pending.isNotEmpty() -> tr("Ask with the photo", "사진과 함께 물어보기")
                    home -> tr("Ask me anything", "무엇이든 말해 주세요")
                    else -> tr("Message or task", "메시지 또는 할 일")
                },
                // Stop and steering belong to the run shown here; another conversation's run has the banner.
                running = runningHere,
                showMic = card !is ChatCard.Confirm,
                onSend = { submit() },
                onStop = { vm.stop() },
                focusRequester = focus,
                attachOpen = attachOpen,
                onAttach = { attachOpen = !attachOpen },
                hasAttachments = pending.isNotEmpty(),
            )
        }
    }
}

@Composable
private fun TopBar(
    model: String,
    fast: Boolean,
    showMenuButton: Boolean,
    onMenu: () -> Unit,
    onModelChip: () -> Unit,
    onNewChat: () -> Unit,
) {
    val c = pu
    Row(
        Modifier.fillMaxWidth().height(56.dp).padding(start = 6.dp, end = 6.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showMenuButton) IconBtn(PuIcons.Menu, tr("Conversations", "대화 목록"), onMenu) else Spacer(Modifier.width(44.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Row(
                Modifier
                    .height(34.dp)
                    .clip(RoundedCornerShape(17.dp))
                    .clickable(role = Role.Button, onClick = onModelChip)
                    .semantics { contentDescription = tr("Model: ${modelDisplayName(model)}${if (fast) ", fast mode" else ""}. Change", "모델: ${modelDisplayName(model)}${if (fast) ", 빠른 모드" else ""}. 바꾸기") }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    modelChipName(model),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (fast) FastTag()
                Icon(PuIcons.ChevronDown, null, tint = c.textSub, modifier = Modifier.size(14.dp))
            }
        }
        IconBtn(PuIcons.Plus, tr("New chat", "새 대화"), onNewChat)
    }
}

/** Board UnfoldedSplit: "● 다른 앱 조작 중 [■ 중단]" in place of the top bar. */
@Composable
private fun ProgressHeader(onStop: () -> Unit) {
    val c = pu
    Row(
        Modifier.fillMaxWidth().height(56.dp).padding(start = 18.dp, end = 12.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentDot()
        Spacer(Modifier.width(10.dp))
        Text(tr("Operating another app", "다른 앱 조작 중"), Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.text, maxLines = 1)
        Row(
            Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(c.dangerSoft)
                .clickable(role = Role.Button, onClickLabel = tr("Stop task", "작업 중단"), onClick = onStop)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(c.danger))
            Text(tr("Stop", "중단"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c.danger)
        }
    }
}

/** Shown when the agent is working in a different conversation than the one on screen. */
@Composable
private fun OtherRunBanner(asking: Boolean, onShow: () -> Unit) {
    val c = pu
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(c.liveBg)
            .clickable(role = Role.Button, onClick = onShow)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentDot()
        Spacer(Modifier.width(10.dp))
        Text(
            if (asking) tr("A question is waiting in another chat", "다른 대화에서 답을 기다리고 있어요") else tr("Working in another chat", "다른 대화에서 작업 중이에요"),
            Modifier.weight(1f),
            fontSize = 13.5.sp,
            color = c.liveText,
        )
        Text(tr("View", "보기"), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = c.liveText)
    }
}

/**
 * Scrolls the reversed message list so the newest item (index 0) shows from its top: an answer taller than the
 * list would otherwise show only its end. A short answer is left where it is.
 */
private suspend fun revealNewestStart(state: LazyListState) {
    val info = state.layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == 0 } ?: return
    val viewport = info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding
    if (viewport <= 0 || item.size <= viewport) return
    state.scrollToItem(0, item.size - viewport)
}

/** Notifications arriving within this of each other re-read the home tiles once. */
private const val TILES_DEBOUNCE_MS = 2_000L
