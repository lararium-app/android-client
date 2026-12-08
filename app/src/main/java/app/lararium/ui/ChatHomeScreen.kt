package app.lararium.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.lararium.R
import app.lararium.assistant.ScreenContextPolicy
import app.lararium.assistant.ScreenContextProvider
import app.lararium.hearth.ConnectionState
import app.lararium.hearth.connectionDotColorArgb
import app.lararium.hearth.HearthChatClient
import app.lararium.hearth.badge.BadgeLogic
import app.lararium.service.AssistantService
import app.lararium.service.AssistantState
import app.lararium.service.VoiceCaptureOrigin

/**
 * Full-height chat screen occupying the primary content area under a minimal top bar.
 * Both user (primaryContainer) and assistant (surfaceVariant) messages render inside symmetric bubbles with timestamp captions.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChatHomeScreen(
    assistantService: AssistantService?,
    hearthEndpoint: Triple<String, String, String>?,
    pendingApprovals: Int,
    onOpenDrawer: () -> Unit,
    onOpenApprovals: () -> Unit,
    onNewChat: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ChatViewModel? = null,
    onRepair: (() -> Unit)? = null,
    showMenuButton: Boolean = true
) {
    val context = LocalContext.current
    val settingsManager = remember { SettingsManager(context) }
    var textInput by remember { mutableStateOf("") }
    val contextEntries = remember { mutableStateListOf<ContextEntry>() }
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) {
        runCatching {
            val snap = ScreenContextProvider.snapshot(settingsManager)
            ScreenContextPolicy.chipRows(snap) { ScreenContextProvider.appLabel(context, it) }
                .forEach { contextEntries.add(ContextEntry(it)) }
        }
    }

    val messages = (viewModel?.chatMessages ?: assistantService?.chatMessages)?.collectAsStateWithLifecycle()?.value ?: emptyList()
    val state = (viewModel?.assistantState ?: assistantService?.assistantState)?.collectAsStateWithLifecycle()?.value ?: AssistantState.Idle
    val streamingResponse = (viewModel?.streamingResponse ?: assistantService?.response)?.collectAsStateWithLifecycle()?.value ?: ""
    val connectionState = (viewModel?.connectionState ?: assistantService?.connectionState)?.collectAsStateWithLifecycle()?.value ?: ConnectionState.Unknown
    val failedSend = (viewModel?.failedSend ?: assistantService?.failedSend)?.collectAsStateWithLifecycle()?.value
    val awaitingApproval = (viewModel?.awaitingApproval ?: assistantService?.awaitingApproval)?.collectAsStateWithLifecycle()?.value ?: false
    var showConnectionDialog by remember { mutableStateOf(false) }

    val isTurnOpen = ChatStateLogic.isInFlight(state, streamingResponse)
    val isGenerating = isTurnOpen || state is AssistantState.Speaking

    val showStatusDot = connectionState !is ConnectionState.Unknown || hearthEndpoint != null

    // Auto-scroll to latest token / message (also when the keyboard opens, so the
    // newest bubble stays visible above the composer).
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(messages.size, streamingResponse.length, isTurnOpen, imeBottom, failedSend != null, awaitingApproval) {
        val totalItems = messages.size +
            (if (streamingResponse.isNotEmpty() || isTurnOpen) 1 else 0) +
            (if (awaitingApproval && isTurnOpen && streamingResponse.isNotEmpty()) 1 else 0) +
            (if (failedSend != null) 1 else 0)
        if (totalItems > 0) {
            listState.animateScrollToItem(totalItems - 1)
        }
    }

    val topBarTitle = DrawerLogic.formatTopBarTitle(hearthEndpoint, stringResource(R.string.app_name))

    if (showConnectionDialog) {
        AlertDialog(
            onDismissRequest = { showConnectionDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.connection_dialog_title),
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                    text = connectionState.messageFor(),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConnectionDialog = false
                        viewModel?.retryConnectionNow() ?: assistantService?.retryConnectionNow()
                    }
                ) {
                    Text(stringResource(R.string.connection_retry_now))
                }
            },
            dismissButton = {
                Row {
                    if (connectionState.needsRepair && onRepair != null) {
                        TextButton(
                            onClick = {
                                showConnectionDialog = false
                                onRepair()
                            }
                        ) {
                            Text(stringResource(R.string.connection_repair))
                        }
                    }
                    TextButton(onClick = { showConnectionDialog = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        )
    }

    // Inset strategy (edge-to-edge window; adjustResize does NOT resize under enableEdgeToEdge):
    // the bottomBar itself carries the ime∪navigationBars union padding, so the composer rides
    // above the keyboard. Content adds no bottom inset of its own — Scaffold already reserves
    // the bottomBar's (now keyboard-aware) height.
    Scaffold(
        modifier = modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = topBarTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (showStatusDot) {
                            ConnectionStatusDot(
                                state = connectionState,
                                onClick = { showConnectionDialog = true }
                            )
                        }
                    }
                },
                navigationIcon = {
                    if (showMenuButton) {
                        IconButton(onClick = onOpenDrawer) {
                            Icon(
                                Icons.Default.Menu,
                                contentDescription = stringResource(R.string.open_drawer)
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onNewChat) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = stringResource(R.string.new_chat)
                        )
                    }
                    IconButton(onClick = onOpenApprovals) {
                        BadgedBox(
                            badge = {
                                BadgeLogic.badgeText(pendingApprovals)?.let { text ->
                                    Badge(
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError
                                    ) {
                                        Text(text)
                                    }
                                }
                            }
                        ) {
                            Icon(
                                Icons.Default.VerifiedUser,
                                contentDescription = stringResource(R.string.approvals_badge_description)
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer
                )
            )
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                NotificationContextChips(contextEntries) { pkg ->
                    runCatching {
                        settingsManager.screenContextExcludedPackages =
                            settingsManager.screenContextExcludedPackages + pkg
                        contextEntries.removeAll { it.summary.packageName == pkg }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    tonalElevation = 3.dp,
                    shadowElevation = 4.dp,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BasicTextField(
                            value = textInput,
                            onValueChange = { textInput = it },
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            maxLines = 4,
                            decorationBox = { innerTextField ->
                                if (textInput.isEmpty()) {
                                    Text(
                                        text = stringResource(
                                            if (isGenerating) R.string.chat_composer_generating
                                            else R.string.chat_composer_placeholder
                                        ),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                innerTextField()
                            }
                        )

                        if (isGenerating) {
                            FilledIconButton(
                                onClick = { viewModel?.stopResponse() ?: assistantService?.stopResponse() },
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError
                                ),
                                modifier = Modifier.size(40.dp)
                            ) {
                                Icon(
                                    Icons.Default.Stop,
                                    contentDescription = stringResource(R.string.chat_composer_stop),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        } else if (textInput.isNotBlank()) {
                            FilledIconButton(
                                onClick = {
                                    val query = textInput.trim()
                                    if (query.isNotEmpty()) {
                                        textInput = ""
                                        val checked = checkedContextSummaries(contextEntries)
                                        val fullQuery = if (checked.isEmpty()) query
                                            else ScreenContextPolicy.prependContext(checked, query)
                                        viewModel?.processTextQuery(fullQuery) ?: assistantService?.processTextQuery(fullQuery)
                                        contextEntries.clear()
                                    }
                                },
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                modifier = Modifier.size(40.dp)
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Send,
                                    contentDescription = stringResource(R.string.chat_composer_send),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        } else {
                            IconButton(
                                onClick = {
                                    if (state is AssistantState.Listening) {
                                        viewModel?.stopVoiceCapture() ?: assistantService?.stopVoiceCapture()
                                    } else {
                                        viewModel?.startVoiceCapture() ?: assistantService?.startVoiceCapture(VoiceCaptureOrigin.UI_TAP)
                                    }
                                },
                                modifier = Modifier.size(40.dp)
                            ) {
                                Icon(
                                    if (state is AssistantState.Listening) Icons.Default.Stop else Icons.Default.Mic,
                                    contentDescription = stringResource(R.string.chat_composer_voice),
                                    tint = if (state is AssistantState.Listening) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val copyContext = LocalContext.current
            val copiedLabel = stringResource(R.string.chat_message_copied)
            val haptic = LocalHapticFeedback.current
            val copyMessage: (String) -> Unit = { text ->
                val cm = copyContext.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Message", text))
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                android.widget.Toast.makeText(copyContext, copiedLabel, android.widget.Toast.LENGTH_SHORT).show()
            }
            if (messages.isEmpty() && streamingResponse.isEmpty() && !isTurnOpen && failedSend == null) {
                TastefulEmptyChatState(modifier = Modifier.fillMaxSize())
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    itemsIndexed(
                        items = messages,
                        key = { _, msg ->
                            if (msg.seq != null) "seq_${msg.seq}"
                            else "${msg.role}_${msg.timestamp}_${msg.content.hashCode()}"
                        }
                    ) { index, message ->
                        Column(
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (shouldShowTimestamp(messages, index)) {
                                Text(
                                    text = formatTimestampLabel(
                                        message.timestamp,
                                        System.currentTimeMillis(),
                                        stringResource(R.string.chat_time_yesterday),
                                        android.text.format.DateFormat.is24HourFormat(LocalContext.current)
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .align(Alignment.CenterHorizontally)
                                        .alpha(0.7f)
                                        .padding(bottom = 8.dp)
                                )
                            }
                            if (message.role == "user") {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(20.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                        modifier = Modifier
                                            .widthIn(max = 320.dp)
                                            .combinedClickable(
                                                onClick = {},
                                                onLongClick = { copyMessage(message.content) }
                                            )
                                    ) {
                                        Text(
                                            text = message.content,
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                                        )
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Start
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(20.dp),
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        modifier = Modifier
                                            .widthIn(max = 320.dp)
                                            .combinedClickable(
                                                onClick = {},
                                                onLongClick = { copyMessage(message.content) }
                                            )
                                    ) {
                                        // No SelectionContainer: its long-press would swallow the copy gesture.
                                        MarkdownText(
                                            markdown = message.content,
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (failedSend != null) {
                        item(key = "failed_send_row") {
                            FailedSendRow(
                                failedSend = failedSend,
                                isUnauthorized = connectionState.needsRepair,
                                onRowClick = {
                                    if (connectionState.needsRepair) {
                                        showConnectionDialog = true
                                    }
                                },
                                onRetry = {
                                    val err = (state as? AssistantState.Error)?.message
                                    val isStillAnswering = err == HearthChatClient.STILL_ANSWERING_HINT || err == HearthChatClient.STILL_ANSWERING_MARKER
                                    if (isStillAnswering) {
                                        viewModel?.clearFailedSend() ?: assistantService?.clearFailedSend()
                                    } else {
                                        // Checks the hearth's log first: a turn it already accepted
                                        // is shown (or awaited), never executed a second time.
                                        viewModel?.retryFailedSend() ?: assistantService?.retryFailedSend(failedSend)
                                    }
                                }
                            )
                        }
                    }

                    if (isTurnOpen && streamingResponse.isNotEmpty()) {
                        item(key = "streaming_response") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Start
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier.widthIn(max = 320.dp)
                                ) {
                                    SelectionContainer {
                                        MarkdownText(
                                            markdown = streamingResponse,
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                                        )
                                    }
                                }
                            }
                        }
                    } else if (isTurnOpen && !awaitingApproval) {
                        item(key = "typing_indicator") {
                            TypingIndicator()
                        }
                    }

                    if (isTurnOpen && awaitingApproval) {
                        item(key = "awaiting_approval") {
                            AwaitingApprovalRow(onReview = onOpenApprovals)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Shown while the hearth waits for the user to approve a tool call. A status row, not part
 * of the assistant's reply, so it disappears the moment the turn moves on.
 */
@Composable
fun AwaitingApprovalRow(
    onReview: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Default.VerifiedUser,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.chat_waiting_approval_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
                Text(
                    text = stringResource(R.string.chat_waiting_approval_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                )
            }
            TextButton(onClick = onReview) {
                Text(stringResource(R.string.chat_waiting_approval_review))
            }
        }
    }
}

/**
 * Tasteful empty state for fresh chats: flame glyph with warm hearth prompt.
 */
@Composable
fun TastefulEmptyChatState(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = Icons.Default.LocalFireDepartment,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                modifier = Modifier.size(36.dp)
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.empty_chat_hearth_warm),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * Subtle typing indicator with 3 pulsing dots.
 */
@Composable
fun TypingIndicator(modifier: Modifier = Modifier) {
    val infiniteTransition = rememberInfiniteTransition(label = "typing")
    val dot1Alpha by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 1000
                0.3f at 0
                1f at 250
                0.3f at 500
            },
            repeatMode = RepeatMode.Restart
        ),
        label = "dot1"
    )
    val dot2Alpha by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 1000
                0.3f at 200
                1f at 450
                0.3f at 700
            },
            repeatMode = RepeatMode.Restart
        ),
        label = "dot2"
    )
    val dot3Alpha by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 1000
                0.3f at 400
                1f at 650
                0.3f at 900
            },
            repeatMode = RepeatMode.Restart
        ),
        label = "dot3"
    )

    Row(
        modifier = modifier.padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .alpha(dot1Alpha)
                .background(MaterialTheme.colorScheme.onSurfaceVariant, CircleShape)
        )
        Box(
            modifier = Modifier
                .size(7.dp)
                .alpha(dot2Alpha)
                .background(MaterialTheme.colorScheme.onSurfaceVariant, CircleShape)
        )
        Box(
            modifier = Modifier
                .size(7.dp)
                .alpha(dot3Alpha)
                .background(MaterialTheme.colorScheme.onSurfaceVariant, CircleShape)
        )
    }
}

@Composable
fun ConnectionStatusDot(
    state: ConnectionState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val infiniteTransition = rememberInfiniteTransition(label = "conn_dot_pulse")
    val alpha by if (state is ConnectionState.Reconnecting) {
        infiniteTransition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(800, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulse_alpha"
        )
    } else {
        remember { mutableFloatStateOf(1f) }
    }

    val dotColor = Color(connectionDotColorArgb(state))

    val desc = when (state) {
        is ConnectionState.Live -> stringResource(R.string.connection_dot_desc_live)
        is ConnectionState.Reconnecting -> stringResource(R.string.connection_dot_desc_reconnecting)
        is ConnectionState.Offline -> stringResource(R.string.connection_dot_desc_offline)
        is ConnectionState.Unknown -> stringResource(R.string.connection_dot_desc_unknown)
    }

    Box(
        modifier = modifier
            .size(32.dp)
            .semantics { this.contentDescription = desc }
            .clickable(onClickLabel = desc, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .alpha(alpha)
                .background(dotColor)
        )
    }
}

@Composable
fun FailedSendRow(
    failedSend: FailedSend,
    isUnauthorized: Boolean,
    onRowClick: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = isUnauthorized, onClick = onRowClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.send_failed_retry_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(
                onClick = onRetry,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = stringResource(R.string.send_failed_retry_button),
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}
