package app.lararium

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.LifecycleEventObserver
import app.lararium.auth.AppLock
import app.lararium.auth.ScaryVerb
import app.lararium.auth.authGate
import app.lararium.auth.ui.LockScreen
import app.lararium.receiver.CardNotificationIntentLogic
import app.lararium.hearth.live.CustosLive
import app.lararium.hearth.watch.HearthNotifier
import app.lararium.hearth.watch.HearthWatchScheduler
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import app.lararium.service.AssistantAccessibilityService
import app.lararium.service.AssistantService
import app.lararium.ui.SettingsManager
import app.lararium.ui.SettingsScreen
import app.lararium.ui.OrientationLogic
import app.lararium.ui.VoskLanguageManagerScreen
import app.lararium.ui.theme.AiintegratedintoandroidTheme
import app.lararium.audio.VoskTranscriber
import app.lararium.hearth.LarariumClient
import app.lararium.hearth.Endpoint
import app.lararium.hearth.PairingLink
import app.lararium.hearth.rails.service.DevicePairingController
import app.lararium.hearth.badge.BadgeLogic
import app.lararium.hearth.badge.HearthBadgeState
import app.lararium.util.AppForeground
import app.lararium.security.SecureKeyManager
import app.lararium.ui.approvals.ApprovalsScreen
import app.lararium.ui.connectors.ConnectorsScreen
import app.lararium.ui.ChatHomeScreen
import app.lararium.ui.ChatViewModel
import app.lararium.ui.DrawerLogic
import app.lararium.ui.LayoutLogic
import app.lararium.ui.LarariumNavigationRail
import app.lararium.ui.LarariumDrawerContent
import app.lararium.ui.SessionsScreen
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val BADGE_REFRESH_MS = 30_000L

class MainActivity : FragmentActivity() {

    /** Deep-link target route to navigate to once the compose navigation graph is ready. */
    private val openRoute = MutableStateFlow<String?>(null)

    /** Target session id from a reply notification tap. */
    private val openSessionId = MutableStateFlow<String?>(null)

    /** Pending lararium://pair deep link held until AppLock is unlocked (T6 A.1). */
    private val pendingPairingUri = MutableStateFlow<String?>(null)

    /** Transient status shown to the user after a pairing attempt. */
    private val pairingStatus = mutableStateOf<String?>(null)

    /** Scope for fire-and-forget work that must outlive individual compositions. */
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Hot deep link: activity already running when link is tapped. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        enqueuePairingIntent(intent)
        handleReviewCardIntent(intent)
        openRoute.value = intent.getStringExtra("lararium_open")
        intent.removeExtra("lararium_open")
        AssistIntentLogic.routeFor(intent?.action)?.let { if (openRoute.value == null) openRoute.value = it }
        openSessionId.value = intent.getStringExtra(HearthNotifier.EXTRA_SESSION_ID)?.takeIf { it.isNotBlank() }
        intent.removeExtra(HearthNotifier.EXTRA_SESSION_ID)
    }

    private fun handleReviewCardIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == CardNotificationIntentLogic.ACTION_REVIEW_CARD) {
            val cardId = intent.getStringExtra(CardNotificationIntentLogic.EXTRA_CARD_ID)
            if (!cardId.isNullOrBlank()) {
                openRoute.value = "approvals"
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        activityScope.cancel()
    }

    /** Enqueue a lararium://pair deep link so it is only processed after AppLock unlock (T6 A.1). */
    private fun enqueuePairingIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "lararium" || data.host != "pair") return
        val raw = intent.dataString ?: return
        pendingPairingUri.value = raw
        intent.data = null
    }

    /** Parse a lararium://pair deep link, confirm with user, and persist via authGate. */
    private fun showPairingConfirmDialog(raw: String) {
        val parsed = PairingLink.parse(raw)
        if (parsed == null) {
            pairingStatus.value = "Invalid pairing link"
            return
        }
        val (ep, _) = parsed

        // H9: a deep link never silently replaces an existing
        // pairing. The user confirms old -> new; the token is never
        // displayed.
        val current = (applicationContext as AssistantApplication)
            .secureKeyManager.getHearthEndpoint()
        val replacingExisting = current != null
        val prompt = if (current == null) {
            "Pair this device with \"${ep.name}\"?\n\n${ep.baseUrl}"
        } else {
            val (curBase, _, curName) = current
            "Replace your pairing \"$curName\"\n($curBase)\n" +
                "\nwith \"${ep.name}\" (${ep.baseUrl})?"
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Lararium pairing")
            .setMessage(prompt)
            .setNegativeButton("Cancel") { d, _ -> d.dismiss() }
            .setPositiveButton("Pair") { _, _ -> connectPairedEndpoint(ep, replacingExisting) }
            .show()
    }

    /** Verified-pair step of a confirmed deep link, gated by authGate (T6 A.2). */
    private fun connectPairedEndpoint(ep: app.lararium.hearth.Endpoint, replacingExisting: Boolean) {
        activityScope.launch {
            authGate(
                context = this@MainActivity,
                verb = ScaryVerb.HEARTH_PAIR_WRITE,
                replacingExistingSecret = replacingExisting
            ) {
                pairingStatus.value = "Connecting to ${ep.name}…"
                val app = applicationContext as AssistantApplication
                try {
                    val client = LarariumClient(ep)
                    val healthJson = client.health() // verify reachability; lararium#275 carries the hearth name
                    val hearthName = DrawerLogic.hearthNameFromHealth(healthJson) ?: ep.name
                    app.secureKeyManager.setHearthEndpoint(ep.baseUrl, ep.token, hearthName)
                    HearthWatchScheduler.ensurePeriodic(app)
                    HearthWatchScheduler.refreshNow(app)
                    pairingStatus.value = "Paired with $hearthName ✓"
                    try {
                        DevicePairingController.autoRegister(app)
                    } catch (e: Exception) {
                        android.util.Log.w("MainActivity", "Device rails auto-registration deferred: ${e.message}")
                    }
                } catch (e: Exception) {
                    pairingStatus.value = "Pairing failed: ${e.message}"
                }
            }
        }
    }

    private val chatViewModel: ChatViewModel by lazy {
        androidx.lifecycle.ViewModelProvider(this)[ChatViewModel::class.java]
    }

    /**
     * Prevents screen capture, screenshots, screen recording, and recents previews
     * for screens displaying secrets (L-10).
     *
     * Grep-documented list of covered screens in this single-Activity Compose host:
     * - Main chat (ChatHomeScreen): may display bearer tokens, approval cards, credentials, sensitive tool payloads
     * - Pairing / QR screen (PairingDialog / SettingsScreen): displays hearth pairing tokens, QR codes, endpoints
     * - Settings / keys screens (SettingsScreen): displays hearth pairing tokens and local secrets
     * - Sessions screen (SessionsScreen): lists past chat sessions and titles
     * - Custody approvals (ApprovalsScreen): displays approval requests with sensitive tool parameters and destinations
     */
    private fun applyFlagSecure() {
        val allowScreenshots = runCatching {
            SettingsManager(this).allowScreenshots
        }.getOrDefault(false)

        if (!allowScreenshots) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    override fun onResume() {
        super.onResume()
        applyFlagSecure()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        @Suppress("UNUSED_VARIABLE")
        val audioGranted = permissions[Manifest.permission.RECORD_AUDIO] ?: false
    }
    
    override fun onStart() {
        super.onStart()
        AppForeground.set(true)
        AppLock.onForeground(System.currentTimeMillis())
        if (AppLock.policy.canReachHearth()) {
            val app = applicationContext as AssistantApplication
            if (app.secureKeyManager.getHearthEndpoint() != null) {
                HearthWatchScheduler.refreshNow(this)
                CustosLive.start(applicationContext)
            }
            chatViewModel.assistantService.value?.retryConnectionNow()
        }
    }

    override fun onStop() {
        super.onStop()
        AppForeground.set(false)
        CustosLive.stop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyFlagSecure()

        val settingsManager = SettingsManager(this)
        setRequestedOrientation(OrientationLogic.orientationForSetting(settingsManager.lockOrientation))

        enableEdgeToEdge()

        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> AppLock.onForeground(System.currentTimeMillis())
                Lifecycle.Event.ON_STOP -> AppLock.onBackground(System.currentTimeMillis())
                else -> {}
            }
        })

        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.RECORD_AUDIO
            )
        )

        // Cold start — enqueue a pairing link that launched the activity (processed after unlock).
        enqueuePairingIntent(intent)
        handleReviewCardIntent(intent)
        openRoute.value = intent?.getStringExtra("lararium_open")
        intent?.removeExtra("lararium_open")
        AssistIntentLogic.routeFor(intent?.action)?.let { if (openRoute.value == null) openRoute.value = it }
        openSessionId.value = intent?.getStringExtra(HearthNotifier.EXTRA_SESSION_ID)?.takeIf { it.isNotBlank() }
        intent?.removeExtra(HearthNotifier.EXTRA_SESSION_ID)

        setContent {
            AiintegratedintoandroidTheme {
                val isUnlocked by AppLock.isUnlockedState.collectAsStateWithLifecycle()

                fun triggerUnlock() {
                    AppLock.authenticator.authenticate(
                        activity = this@MainActivity,
                        reasonTitle = "Unlock Lararium",
                        reasonText = "Confirm your identity to open Lararium"
                    ) { success ->
                        if (success) {
                            AppLock.unlock()
                        }
                    }
                }

                LaunchedEffect(isUnlocked) {
                    if (!isUnlocked) {
                        triggerUnlock()
                    }
                }

                if (!isUnlocked) {
                    LockScreen(
                        onUnlock = { triggerUnlock() }
                    )
                } else {
                    val context = LocalContext.current
                    val app = context.applicationContext as AssistantApplication
                val isPaired = app.secureKeyManager.getHearthEndpoint() != null

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val notificationPermissionLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.RequestPermission()
                    ) { /* permission result handled by system */ }

                    LaunchedEffect(isPaired) {
                        if (isPaired && ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                // Pending-approval badge: refresh on every ON_START, then every 30s while foregrounded.
                LaunchedEffect(Unit) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        while (true) {
                            HearthBadgeState.refresh(context)
                            delay(BADGE_REFRESH_MS)
                        }
                    }
                }

                // Live card events keep the badge exact between polls: a card that settles or
                // expires clears it at once (issue #161).
                LaunchedEffect(Unit) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        CustosLive.deltas.collect { delta ->
                            when (delta) {
                                is CustosLive.Delta.ReplaceAll -> HearthBadgeState.publish(delta.cards.map { it.id })
                                is CustosLive.Delta.Upsert -> HearthBadgeState.onCardPending(delta.card.id)
                                is CustosLive.Delta.Gone -> HearthBadgeState.onCardGone(delta.id)
                            }
                        }
                    }
                }

                val chatViewModel = this.chatViewModel
                val boundService by chatViewModel.assistantService.collectAsStateWithLifecycle()
                val navController = rememberNavController()
                val currentRoute = navController.currentBackStackEntryAsState().value?.destination?.route
                val snackbarHostState = remember { SnackbarHostState() }
                val status by pairingStatus
                val targetRoute by openRoute.collectAsStateWithLifecycle()
                val targetSessionId by openSessionId.collectAsStateWithLifecycle()
                val pendingPairing by pendingPairingUri.collectAsStateWithLifecycle()
                val pendingApprovals by HearthBadgeState.pending.collectAsStateWithLifecycle()

                LaunchedEffect(Unit) {
                    if (app.secureKeyManager.getHearthEndpoint() != null) {
                        HearthWatchScheduler.refreshNow(this@MainActivity)
                    }
                    chatViewModel.assistantService.value?.retryConnectionNow()
                }

                LaunchedEffect(pendingPairing) {
                    val raw = pendingPairing ?: return@LaunchedEffect
                    pendingPairingUri.value = null
                    showPairingConfirmDialog(raw)
                }

                val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
                val scope = rememberCoroutineScope()
                var hearthEndpoint by remember { mutableStateOf(app.secureKeyManager.getHearthEndpoint()) }

                val openHearthSession: (String) -> Unit = { sessionId ->
                    scope.launch(Dispatchers.IO) {
                        val epTriple = app.secureKeyManager.getHearthEndpoint()
                        val messages = if (epTriple != null) {
                            try {
                                val ep = Endpoint(epTriple.first, epTriple.second, epTriple.third)
                                val eventsJson = LarariumClient(ep).events(sessionId, afterSeq = 0)
                                DrawerLogic.parseSessionMessages(eventsJson.toString())
                            } catch (_: Exception) {
                                emptyList()
                            }
                        } else emptyList()

                        withContext(Dispatchers.Main) {
                            chatViewModel.loadHearthSession(sessionId, messages)
                            navController.navigate("main") {
                                popUpTo("main") { inclusive = true }
                            }
                        }
                    }
                }

                LaunchedEffect(currentRoute) {
                    hearthEndpoint = app.secureKeyManager.getHearthEndpoint()
                }

                LaunchedEffect(targetRoute) {
                    if (targetRoute == "approvals") {
                        navController.navigate("approvals")
                        openRoute.value = null
                    }
                }

                LaunchedEffect(targetSessionId) {
                    val sid = targetSessionId ?: return@LaunchedEffect
                    openHearthSession(sid)
                    openSessionId.value = null
                }

                // Show pairing status once as a snackbar, then clear.
                LaunchedEffect(status) {
                    val msg = status ?: return@LaunchedEffect
                    snackbarHostState.showSnackbar(msg)
                    pairingStatus.value = null
                    hearthEndpoint = app.secureKeyManager.getHearthEndpoint()
                }

                // Identify the hearth from the daemon itself, not the label pairing
                // happened to leave (issue #130 / lararium#275). Refetches when the
                // paired base URL changes; a health name equal to the stored name is
                // a no-op, so refreshes never loop. Older daemons without `name`
                // keep the stored header (hearthNameFromHealth returns null).
                LaunchedEffect(hearthEndpoint?.first) {
                    val paired = hearthEndpoint
                    if (paired == null || paired.first.isBlank()) return@LaunchedEffect
                    try {
                        val health = LarariumClient(
                            Endpoint(paired.first, paired.second, paired.third)
                        ).health()
                        val healthName = DrawerLogic.hearthNameFromHealth(health)
                        if (healthName != null && healthName != paired.third.trim()) {
                            app.secureKeyManager.setHearthEndpoint(paired.first, paired.second, healthName)
                            hearthEndpoint = app.secureKeyManager.getHearthEndpoint()
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("MainActivity", "Health name refresh deferred: ${e.message}")
                    }
                }

                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val chatLayout = LayoutLogic.chatLayoutForWidth(maxWidth.value)
                val isTablet = chatLayout.useNavigationRail
                LaunchedEffect(isTablet) {
                    if (isTablet) drawerState.close()
                }
                ModalNavigationDrawer(
                    drawerState = drawerState,
                    gesturesEnabled = currentRoute == "main" && !isTablet,
                    drawerContent = {
                        if (!isTablet) LarariumDrawerContent(
                            hearthEndpoint = hearthEndpoint,
                            pendingApprovals = pendingApprovals,
                            onNavigateToChats = {
                                scope.launch { drawerState.close() }
                                navController.navigate("sessions")
                            },
                            onNavigateToApprovals = {
                                scope.launch { drawerState.close() }
                                navController.navigate("approvals")
                            },
                            onNavigateToSettings = {
                                scope.launch { drawerState.close() }
                                navController.navigate("settings")
                            },
                            onNavigateToConnectors = {
                                scope.launch { drawerState.close() }
                                navController.navigate("connectors")
                            }
                        )
                    }
                ) {
                    Row(modifier = Modifier.fillMaxSize()) {
                    if (isTablet) {
                        LarariumNavigationRail(
                            pendingApprovals = pendingApprovals,
                            onNavigateToChats = { navController.navigate("sessions") },
                            onNavigateToApprovals = { navController.navigate("approvals") },
                            onNavigateToSettings = { navController.navigate("settings") },
                            onNavigateToConnectors = { navController.navigate("connectors") },
                            modifier = Modifier.width(chatLayout.railWidthDp.dp)
                        )
                    }
                    Scaffold(
                        modifier = Modifier.weight(1f),
                        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        snackbarHost = { SnackbarHost(snackbarHostState) }
                    ) { innerPadding ->
                        Box(modifier = Modifier.padding(innerPadding)) {
                            NavHost(navController = navController, startDestination = "main") {
                                composable("main") {
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.TopCenter
                                    ) {
                                    Box(
                                        modifier = if (chatLayout.capContentWidth)
                                            Modifier.widthIn(max = chatLayout.contentMaxWidthDp.dp).fillMaxSize()
                                        else Modifier.fillMaxSize()
                                    ) {
                                    ChatHomeScreen(
                                        assistantService = boundService,
                                        hearthEndpoint = hearthEndpoint,
                                        pendingApprovals = pendingApprovals,
                                        onOpenDrawer = { scope.launch { drawerState.open() } },
                                        onOpenApprovals = { navController.navigate("approvals") },
                                        onNewChat = { chatViewModel.clearSession() },
                                        viewModel = chatViewModel,
                                        onRepair = { navController.navigate("settings") },
                                        showMenuButton = !isTablet
                                    )
                                    }
                                    }
                                }
                                composable("sessions") {
                                    SessionsScreen(
                                        onBack = { navController.popBackStack() },
                                        onSessionSelected = openHearthSession
                                    )
                                }
                                composable("settings") {
                                    SettingsScreen(
                                        onNavigateBack = { navController.popBackStack() },
                                        assistantService = boundService,
                                        onNavigateToLanguages = { navController.navigate("voice_languages") },
                                        onOpenAccessibilitySettings = ::openAccessibilitySettings,
                                        onOpenAssistantSettings = ::openAssistantSettings,
                                        onOrientationLockChanged = { locked ->
                                            setRequestedOrientation(OrientationLogic.orientationForSetting(locked))
                                        }
                                    )
                                }
                                composable("voice_languages") {
                                    VoskLanguageManagerScreen(
                                        onNavigateBack = { navController.popBackStack() },
                                        assistantService = boundService
                                    )
                                }
                                composable("approvals") {
                                    ApprovalsScreen(onBack = { navController.popBackStack() })
                                }
                                composable("connectors") {
                                    ConnectorsScreen(
                                        onBack = { navController.popBackStack() },
                                        onNavigateToSettings = { navController.navigate("settings") }
                                    )
                                }
                            }
                        }
                    }
                    }
                }
                }
                }
            }
        }
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun openAssistantSettings() {
        try {
            startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun launchAssistant() {
        val intent = Intent(this, AssistantService::class.java).apply {
            action = AssistantService.ACTION_ACTIVATE
        }
        startForegroundService(intent)
    }
}
