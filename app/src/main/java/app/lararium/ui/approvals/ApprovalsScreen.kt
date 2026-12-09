package app.lararium.ui.approvals

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.lararium.auth.authGate
import app.lararium.hearth.Endpoint
import app.lararium.R
import app.lararium.hearth.LarariumClient
import app.lararium.hearth.badge.HearthBadgeState
import app.lararium.hearth.live.CustosLive
import app.lararium.hearth.watch.CardInfo
import app.lararium.hearth.watch.HearthNotifier
import app.lararium.hearth.watch.WatchLogic
import app.lararium.receiver.CardActionReceiver
import app.lararium.security.SecureKeyManager
import app.lararium.ui.FirstRunCopy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Compose screen displaying pending custody card approvals.
 * Each card is rendered in plain language by [ApprovalPresenter]; the verdicts sent to
 * the hearth are still "once", "always" and "deny".
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApprovalsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var cards by remember { mutableStateOf<List<CardInfo>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingId by remember { mutableStateOf<String?>(null) }
    var unpaired by remember { mutableStateOf(false) }

    val loadCards: suspend () -> Unit = {
        error = null
        val epTriple = SecureKeyManager(context).getHearthEndpoint()
        unpaired = epTriple == null
        if (epTriple == null) {
            error = "Not paired with a hearth yet."
        } else {
            val endpoint = Endpoint(epTriple.first, epTriple.second, epTriple.third)
            try {
                val raw = withContext(Dispatchers.IO) {
                    LarariumClient(endpoint).custosCards()
                }
                cards = sortCards(WatchLogic.parseCards(raw))
                error = null
            } catch (e: Exception) {
                error = if (e is java.io.IOException) {
                    "Can't reach your hearth. Check the network and try again."
                } else {
                    "Couldn't load approvals: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        // Issue #169: re-poll whenever the screen becomes visible again, so cards
        // answered elsewhere (another device, a notification action) drop out of
        // this tray without a manual refresh.
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            loadCards()
        }
    }

    LaunchedEffect(lifecycleOwner) {
        // Issue #165: apply live subscription changes as they happen, so an
        // armed card appears the instant it exists and vanishes the instant
        // it settles — no poll wait in between. The poll above remains the
        // backstop whenever the socket is down.
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            CustosLive.deltas.collect { delta ->
                when (delta) {
                    is CustosLive.Delta.ReplaceAll -> {
                        cards = sortCards(delta.cards)
                        error = null
                    }
                    is CustosLive.Delta.Upsert -> {
                        val current = cards ?: emptyList()
                        cards = sortCards(current.filterNot { it.id == delta.card.id } + delta.card)
                        error = null
                    }
                    is CustosLive.Delta.Gone -> {
                        cards = cards?.filterNot { it.id == delta.id }
                    }
                }
            }
        }
    }

    val resolveCard: (String, String) -> Unit = { cardId, verdict ->
        scope.launch {
            authGate(
                context = context,
                reasonTitle = "Resolve Custody Card",
                destructive = false
            ) {
                pendingId = cardId
                withContext(Dispatchers.IO) {
                    try {
                        val epTriple = SecureKeyManager(context).getHearthEndpoint()
                        if (epTriple == null) {
                            snackbarHostState.showSnackbar("Not paired with a hearth yet.")
                            return@withContext
                        }
                        val endpoint = Endpoint(epTriple.first, epTriple.second, epTriple.third)
                        val client = LarariumClient(endpoint)
                        val (status, body) = client.resolveCard(cardId, verdict)
                        when (val outcome = classifyResolve(status, body)) {
                            is ResolveOutcome.Retryable -> {
                                snackbarHostState.showSnackbar(outcome.message)
                            }
                            else -> {
                                // Settled or Gone: this card is finished from here on —
                                // drop the row, remember the answer, cancel its pending
                                // notification, and refresh the badge (issue #169).
                                CardActionReceiver.markCardResolved(cardId)
                                var leave = false
                                withContext(Dispatchers.Main) {
                                    cards = cards?.filterNot { it.id == cardId }
                                    HearthNotifier.cancelCard(context, cardId)
                                    // Update the badge now rather than after a network round trip,
                                    // so it is already right if this screen closes below.
                                    HearthBadgeState.onCardGone(cardId)
                                    if (outcome is ResolveOutcome.Gone) {
                                        snackbarHostState.showSnackbar(outcome.message)
                                    }
                                    // Answered the last pending card: go back to where the user was.
                                    leave = shouldLeaveAfterResolve(outcome, cards)
                                    if (leave) onBack()
                                }
                                if (!leave) HearthBadgeState.refresh(context)
                            }
                        }
                    } catch (e: Exception) {
                        val failureMessage = if (e is java.io.IOException) {
                            "Can't reach your hearth."
                        } else {
                            describeResolveFailure(0, e.message ?: "")
                        }
                        snackbarHostState.showSnackbar(failureMessage)
                    } finally {
                        withContext(Dispatchers.Main) {
                            if (pendingId == cardId) {
                                pendingId = null
                            }
                        }
                    }
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Approvals") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { scope.launch { loadCards() } }) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = "Refresh"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer
                )
            )
        },
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState)
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when {
                error != null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = error ?: "",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.error,
                                textAlign = TextAlign.Center
                            )
                            val explainer = FirstRunCopy.hearthExplainer(unpaired)
                            if (explainer != null) {
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = explainer,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = FirstRunCopy.SETUP_LINK_LABEL,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .clickable {
                                            context.startActivity(
                                                Intent(
                                                    Intent.ACTION_VIEW,
                                                    Uri.parse(FirstRunCopy.INSTALL_GUIDE_URL)
                                                )
                                            )
                                        }
                                )
                            }
                        }
                    }
                }
                cards == null -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }
                cards!!.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.approvals_all_caught_up),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(cards!!, key = { it.id }) { card ->
                            ApprovalCardItem(
                                card = card,
                                isPending = pendingId == card.id,
                                onResolve = { verdict ->
                                    resolveCard(card.id, verdict)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

// High on purpose: this is a security prompt, so hiding arguments behind a tap is a last resort.
private const val COLLAPSED_DETAIL_ROWS = 6

@Composable
private fun ApprovalCardItem(
    card: CardInfo,
    isPending: Boolean,
    onResolve: (String) -> Unit
) {
    val presentation = remember(card) { ApprovalPresenter.present(card) }
    var expanded by remember(card.id) { mutableStateOf(false) }
    val visibleRows = if (expanded) presentation.details else presentation.details.take(COLLAPSED_DETAIL_ROWS)
    val hiddenRows = presentation.details.size - visibleRows.size

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.VerifiedUser,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Approval needed",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = presentation.headline,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            presentation.source?.let { source ->
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = source,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (presentation.details.isNotEmpty() || presentation.rawDetails != null) {
                Spacer(modifier = Modifier.height(16.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Details",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        visibleRows.forEach { row ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = row.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = row.value,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                        if (hiddenRows > 0) {
                            Text(
                                text = "Show $hiddenRows more",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.clickable { expanded = true }
                            )
                        }
                        presentation.rawDetails?.let { raw ->
                            Text(
                                text = raw,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = if (expanded) Int.MAX_VALUE else 6,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clickable { expanded = !expanded }
                            )
                        }
                    }
                }
            }

            if (presentation.blind) {
                Spacer(modifier = Modifier.height(16.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Your hearth didn\u2019t send any details for this request. " +
                            "Check your hearth before allowing it.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = { onResolve("deny") },
                    enabled = !isPending,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Deny")
                }
                Button(
                    onClick = { onResolve("once") },
                    enabled = !isPending,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Allow once")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            TextButton(
                onClick = { onResolve("always") },
                enabled = !isPending,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(presentation.alwaysLabel)
            }
            Text(
                text = presentation.alwaysHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )

            if (isPending) {
                Spacer(modifier = Modifier.height(12.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
