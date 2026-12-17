package com.bettermifitness.sync.ui.login

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.i18n.string
import com.bettermifitness.sync.platform.getPlainText
import com.bettermifitness.sync.platform.loginKeyboardOptions
import com.bettermifitness.sync.platform.setPlainText
import com.bettermifitness.sync.theme.BrandShapes
import com.bettermifitness.sync.ui.components.PrimaryButton
import com.bettermifitness.sync.ui.components.StickyCtaBar
import com.bettermifitness.sync.ui.icons.AppIcon
import com.bettermifitness.sync.ui.icons.AppIcons
import com.mifitness.miclient.auth.OtpChannel
import kotlinx.coroutines.launch
import androidx.lifecycle.viewmodel.compose.viewModel
import org.koin.mp.KoinPlatform

@Composable
fun LoginScreen(onLoginSuccess: () -> Unit) {
    // Retained in the activity ViewModelStore so rotation keeps the login
    // step and its OTP/captcha challenge instead of restarting at
    // credentials. (Process death still loses the challenge; see below.)
    val viewModel: LoginViewModel = viewModel {
        KoinPlatform.getKoin().get<LoginViewModel>()
    }
    val state by viewModel.uiState.collectAsState()

    // Email survives rotation/process death via saved state. The ViewModel is
    // factory-created, so without this a rotation wipes the field. Password
    // and the browser callback URL are deliberately never saved.
    var savedEmail by rememberSaveable { mutableStateOf(state.email) }
    LaunchedEffect(Unit) {
        if (savedEmail.isNotBlank() && state.email.isBlank()) {
            viewModel.onEmailChange(savedEmail)
        }
    }
    LaunchedEffect(state.email) {
        if (state.email.isNotBlank()) savedEmail = state.email
    }
    // Remember that a challenge was in progress. After process death the
    // challenge itself is gone, so surface that instead of a silent reset.
    var savedStep by rememberSaveable { mutableStateOf(LoginStep.Credentials.name) }
    LaunchedEffect(Unit) {
        if (savedStep != LoginStep.Credentials.name &&
            state.step == LoginStep.Credentials
        ) {
            viewModel.onChallengeLost()
        }
    }
    LaunchedEffect(state.step) {
        savedStep = state.step.name
    }

    // Leave login before clearing the flag so Back cannot land on OTP/browser again.
    LaunchedEffect(state.loginSucceeded) {
        if (state.loginSucceeded) {
            onLoginSuccess()
            viewModel.consumeLoginSuccess()
        }
    }

    when (state.step) {
        LoginStep.Credentials -> CredentialsStep(
            email = savedEmail.ifBlank { state.email },
            password = state.password,
            onEmailChange = { value ->
                savedEmail = value
                viewModel.onEmailChange(value)
            },
            onPasswordChange = viewModel::onPasswordChange,
            isLoading = state.isLoading,
            errorMessage = state.errorMessage,
            onSignIn = viewModel::signIn,
        )

        LoginStep.Otp -> OtpStep(
            maskedTarget = state.otpMaskedTarget,
            channels = state.otpChannels,
            channel = state.otpChannel,
            onSwitchChannel = viewModel::switchOtpChannel,
            isLoading = state.isLoading,
            errorMessage = state.errorMessage,
            onVerify = viewModel::verifyOtp,
            onResend = viewModel::resendOtp,
            onTrouble = viewModel::goToBrowserFallback,
            onBack = {
                if (!state.loginSucceeded) viewModel.goBackToCredentials()
            },
        )

        LoginStep.Captcha -> CaptchaStep(
            image = state.captchaImage,
            imageLoading = state.captchaLoading,
            isLoading = state.isLoading,
            errorMessage = state.errorMessage,
            onSubmit = viewModel::submitCaptcha,
            onRefresh = viewModel::refreshCaptcha,
            onBack = {
                if (!state.loginSucceeded) viewModel.goBackFromCaptcha()
            },
        )

        LoginStep.BrowserFallback -> BrowserFallbackStep(
            isLoading = state.isLoading,
            errorMessage = state.errorMessage,
            loginUrl = state.browserLoginUrl,
            onOpenLogin = viewModel::openBrowserLogin,
            onComplete = viewModel::completeBrowserLogin,
            onBack = {
                // OTP if left from OTP; credentials if OTP was skipped (rate limit).
                if (!state.loginSucceeded) viewModel.goBackFromBrowser()
            },
        )
    }
}

// ============================================================
// Step 1: Email + Password
// ============================================================

@Composable
private fun CredentialsStep(
    email: String,
    password: String,
    onEmailChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    isLoading: Boolean,
    errorMessage: String?,
    onSignIn: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
            modifier = Modifier.size(72.dp),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AppIcon(
                    AppIcons.Sync,
                    contentDescription = null,
                    modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            L10n.string(L10n.loginTitle),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            L10n.string(L10n.loginSubtitle),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(32.dp))

        OutlinedTextField(
            value = email,
            onValueChange = onEmailChange,
            enabled = !isLoading,
            label = { Text(L10n.string(L10n.loginEmailOrPhone)) },
            keyboardOptions = loginKeyboardOptions(KeyboardType.Email, ImeAction.Next),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        val passwordState = remember { TextFieldState(password) }
        val currentPassword by rememberUpdatedState(password)
        LaunchedEffect(passwordState) {
            snapshotFlow { passwordState.text.toString() }.collect { text ->
                if (text != currentPassword) onPasswordChange(text)
            }
        }
        // No reverse sync: the field owns its text after creation, so a
        // stale ViewModel echo can never overwrite a newer edit.
        OutlinedSecureTextField(
            state = passwordState,
            enabled = !isLoading,
            label = { Text(L10n.string(L10n.loginPassword)) },
            keyboardOptions = loginKeyboardOptions(KeyboardType.Password, ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(20.dp))

        Button(
            onClick = { onSignIn(passwordState.text.toString()) },
            enabled = !isLoading && email.isNotBlank() && passwordState.text.isNotBlank(),
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                Text(L10n.string(L10n.loginSignIn), style = MaterialTheme.typography.titleMedium)
            }
        }

        ErrorBanner(errorMessage)

        Spacer(Modifier.height(20.dp))
        Text(
            L10n.string(L10n.loginPrivacy),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

// ============================================================
// Step 2a: OTP Code Input
// ============================================================

private const val OTP_LENGTH = 6

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OtpStep(
    maskedTarget: String,
    channels: List<OtpChannel>,
    channel: OtpChannel,
    onSwitchChannel: () -> Unit,
    isLoading: Boolean,
    errorMessage: String?,
    onVerify: (String) -> Unit,
    onResend: () -> Unit,
    onTrouble: () -> Unit,
    onBack: () -> Unit,
) {
    val codeState = rememberSaveable(saver = TextFieldState.Saver) { TextFieldState() }
    val code = codeState.text.toString()
    val focusRequester = remember { FocusRequester() }

    val currentIsLoading by rememberUpdatedState(isLoading)
    // Survives rotation with the restored code, so a code that already
    // failed verification is not auto-submitted again after rotating.
    var submittedCode by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(codeState) {
        snapshotFlow { codeState.text.toString() }.collect { raw ->
            val digits = raw.filter { it.isDigit() }.take(OTP_LENGTH)
            if (digits != raw) {
                // Only the normalized emission may verify.
                codeState.setTextAndPlaceCursorAtEnd(digits)
                return@collect
            }
            if (digits.length < OTP_LENGTH) submittedCode = null
            if (digits.length == OTP_LENGTH && !currentIsLoading && submittedCode != digits) {
                submittedCode = digits
                onVerify(digits)
            }
        }
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(L10n.string(L10n.loginVerifyIdentity), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !isLoading) {
                        AppIcon(AppIcons.ArrowBack, contentDescription = L10n.string(L10n.back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(12.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                modifier = Modifier.size(64.dp),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    AppIcon(
                        AppIcons.Mail,
                        contentDescription = null,
                        modifier = Modifier.size(32.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                L10n.string(
                    if (channel == OtpChannel.Phone) L10n.loginCheckPhone else L10n.loginCheckEmail,
                ),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                if (channel == OtpChannel.Phone) {
                    L10n.string(L10n.loginCodeSentPhone)
                } else if (maskedTarget.isBlank()) {
                    L10n.string(L10n.loginCodeSent)
                } else {
                    L10n.textFmt(
                        L10n.loginCodeSentTo,
                        maskedTarget,
                    )
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(28.dp))

            // Six visual boxes + one real field (keyboard, paste, autofill) — iOS parity
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .clickable { focusRequester.requestFocus() },
            ) {
                BasicTextField(
                    state = codeState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    keyboardOptions = loginKeyboardOptions(KeyboardType.Number, ImeAction.Done),
                    onKeyboardAction = KeyboardActionHandler {
                        val digits = codeState.text.toString()
                            .filter { it.isDigit() }.take(OTP_LENGTH)
                        if (digits.length == OTP_LENGTH && !isLoading) onVerify(digits)
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(0.02f)
                        .focusRequester(focusRequester),
                )
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    repeat(OTP_LENGTH) { index ->
                        val digit = code.getOrNull(index)?.toString() ?: ""
                        val isActive = index == code.length.coerceAtMost(OTP_LENGTH - 1) &&
                            code.length < OTP_LENGTH
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxSize(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(
                                width = if (isActive) 2.dp else 1.dp,
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outline
                                },
                            ),
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                if (digit.isNotEmpty()) {
                                    Text(
                                        digit,
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                } else if (isActive) {
                                    Box(
                                        Modifier
                                            .width(2.dp)
                                            .height(22.dp)
                                            .background(
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                                                RoundedCornerShape(1.dp),
                                            ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(20.dp))

            Button(
                onClick = {
                    val digits = codeState.text.toString()
                        .filter { it.isDigit() }.take(OTP_LENGTH)
                    if (digits.length == OTP_LENGTH) onVerify(digits)
                },
                enabled = !isLoading &&
                    code.filter { it.isDigit() }.take(OTP_LENGTH).length == OTP_LENGTH,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = BrandShapes.Button,
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        Modifier.size(24.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Text(L10n.string(L10n.loginVerify), style = MaterialTheme.typography.titleMedium)
                }
            }

            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    L10n.string(L10n.loginDidntGet),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = onResend,
                    enabled = !isLoading,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(L10n.string(L10n.loginResend)) }
            }
            if (channels.size > 1) {
                OtpChannelSwitchButton(
                    other = channels.first { it != channel },
                    isLoading = isLoading,
                    onSwitchChannel = onSwitchChannel,
                )
            }
            TextButton(
                onClick = onTrouble,
                enabled = !isLoading,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(L10n.string(L10n.loginBrowserTrouble), textAlign = TextAlign.Center)
            }

            ErrorText(errorMessage)
            Spacer(Modifier.height(24.dp))
        }
    }
}

// ============================================================
// Step 2b: Picture captcha (user-solved)
// ============================================================

@Composable
private fun OtpChannelSwitchButton(
    other: OtpChannel,
    isLoading: Boolean,
    onSwitchChannel: () -> Unit,
) {
    TextButton(
        onClick = onSwitchChannel,
        enabled = !isLoading,
        modifier = Modifier.heightIn(min = 48.dp),
    ) {
        Text(
            L10n.string(
                if (other == OtpChannel.Phone) L10n.loginUsePhoneCode else L10n.loginUseEmailCode,
            ),
            textAlign = TextAlign.Center,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CaptchaStep(
    image: ByteArray?,
    imageLoading: Boolean,
    isLoading: Boolean,
    errorMessage: String?,
    onSubmit: (String) -> Unit,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
) {
    var code by rememberSaveable { mutableStateOf("") }
    val busy = isLoading || imageLoading

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(L10n.string(L10n.loginCaptchaTitle), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !isLoading) {
                        AppIcon(AppIcons.ArrowBack, contentDescription = L10n.string(L10n.back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(12.dp))
            Text(
                L10n.string(L10n.loginCaptchaDetail),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))

            CaptchaImageBox(image = image, loading = imageLoading, onRefresh = onRefresh)

            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.trim().take(12) },
                label = { Text(L10n.string(L10n.loginCaptchaCode)) },
                keyboardOptions = loginKeyboardOptions(KeyboardType.Text, ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = { if (code.isNotBlank() && !busy) onSubmit(code) },
                ),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))

            Button(
                onClick = { onSubmit(code) },
                enabled = !busy && code.isNotBlank() && image != null,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = BrandShapes.Button,
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        Modifier.size(24.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Text(L10n.string(L10n.loginCaptchaContinue), style = MaterialTheme.typography.titleMedium)
                }
            }

            // With no picture loaded, CaptchaImageBox already shows the
            // refresh button; do not duplicate it here.
            if (image != null) {
                Spacer(Modifier.height(8.dp))
                TextButton(
                    onClick = onRefresh,
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(L10n.string(L10n.loginCaptchaRefresh))
                }
            }

            ErrorText(errorMessage)
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun CaptchaImageBox(image: ByteArray?, loading: Boolean, onRefresh: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().height(120.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when {
                loading -> {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            L10n.string(L10n.loginCaptchaLoading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                image != null -> {
                    AsyncImage(
                        model = image,
                        contentDescription = L10n.string(L10n.loginCaptchaTitle),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().padding(8.dp),
                    )
                }
                else -> {
                    TextButton(onClick = onRefresh) {
                        Text(L10n.string(L10n.loginCaptchaRefresh))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowserFallbackStep(
    isLoading: Boolean,
    errorMessage: String?,
    loginUrl: String,
    onOpenLogin: ((String) -> Unit) -> Unit,
    onComplete: (String) -> Unit,
    onBack: () -> Unit,
) {
    var callbackUrl by remember { mutableStateOf("") }
    var urlCopied by remember { mutableStateOf(false) }
    var pasteHint by remember { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboard.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val trimmed = callbackUrl.trim()
    val hasValidUrl = isValidStsRedirectUrl(trimmed)
    // Resolved per-install URL (carries stable d=); blank until loaded.
    var resolvedUrl by remember { mutableStateOf(loginUrl) }
    if (loginUrl.isNotBlank()) resolvedUrl = loginUrl
    LaunchedEffect(Unit) {
        if (resolvedUrl.isBlank()) {
            onOpenLogin { resolvedUrl = it }
        }
    }

    fun openLogin() {
        val url = resolvedUrl.ifBlank { loginUrl }
        if (url.isBlank()) {
            onOpenLogin { resolvedUrl = it }
            return
        }
        runCatching { uriHandler.openUri(url) }
    }

    fun copyLogin() {
        val url = resolvedUrl.ifBlank { loginUrl }
        if (url.isBlank()) {
            onOpenLogin { resolvedUrl = it }
            return
        }
        scope.launch {
            clipboard.setPlainText(url)
            urlCopied = true
        }
    }

    fun pasteFromClipboard() {
        scope.launch {
            val text = clipboard.getPlainText()?.let { firstNonEmptyLine(it) }
            if (text.isNullOrBlank()) {
                callbackUrl = ""
                pasteHint = L10n.text(L10n.loginNothingToPaste)
                return@launch
            }
            if (!isValidStsRedirectUrl(text)) {
                callbackUrl = ""
                pasteHint = invalidRedirectMessage(text)
                return@launch
            }
            callbackUrl = text
            pasteHint = null
        }
    }

    fun submit() {
        if (!hasValidUrl || isLoading) return
        focusManager.clearFocus()
        onComplete(trimmed)
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(L10n.string(L10n.loginBrowserTitle), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !isLoading) {
                        AppIcon(AppIcons.ArrowBack, contentDescription = L10n.string(L10n.back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
        bottomBar = {
            StickyCtaBar(
                modifier = Modifier
                    .imePadding()
                    .navigationBarsPadding(),
            ) {
                PrimaryButton(
                    text = L10n.string(L10n.loginComplete),
                    onClick = { submit() },
                    enabled = hasValidUrl && !isLoading,
                    loading = isLoading,
                    icon = AppIcons.CheckCircle,
                )
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            PhaseCard(title = L10n.string(L10n.loginStepOne)) {
                Text(
                    L10n.string(L10n.loginStepOneDetail),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { openLogin() },
                    enabled = !isLoading,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = BrandShapes.Button,
                ) {
                    Text(L10n.string(L10n.loginOpenXiaomi))
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { copyLogin() },
                    enabled = !isLoading,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = BrandShapes.Button,
                ) {
                    AppIcon(AppIcons.ContentCopy, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (urlCopied) L10n.string(L10n.loginLinkCopied) else L10n.string(L10n.loginCopyLink))
                }
            }

            PhaseCard(title = L10n.string(L10n.loginStepTwo)) {
                Text(
                    L10n.string(L10n.loginStepTwoDetail),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                RedirectPasteControl(
                    hasValidUrl = hasValidUrl,
                    summary = redirectUrlSummary(trimmed),
                    pasteHint = pasteHint,
                    isLoading = isLoading,
                    onPaste = { pasteFromClipboard() },
                    onClear = {
                        callbackUrl = ""
                        pasteHint = null
                    },
                )
            }

            if (!errorMessage.isNullOrBlank()) {
                ErrorBanner(errorMessage)
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun PhaseCard(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            title.uppercase(),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.padding(16.dp)) {
                content()
            }
        }
    }
}

@Composable
private fun RedirectPasteControl(
    hasValidUrl: Boolean,
    summary: String,
    pasteHint: String?,
    isLoading: Boolean,
    onPaste: () -> Unit,
    onClear: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (hasValidUrl) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.25f),
                ),
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AppIcon(
                        AppIcons.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            L10n.string(L10n.loginLinkPasted),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    IconButton(onClick = onPaste, enabled = !isLoading) {
                        AppIcon(AppIcons.ContentPaste, contentDescription = L10n.string(L10n.loginPasteDifferent))
                    }
                    IconButton(onClick = onClear, enabled = !isLoading) {
                        AppIcon(
                            AppIcons.ErrorOutline,
                            contentDescription = L10n.string(L10n.loginRemoveLink),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            Surface(
                onClick = onPaste,
                enabled = !isLoading,
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(
                    1.dp,
                    if (pasteHint != null) {
                        MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
                    } else {
                        MaterialTheme.colorScheme.outline
                    },
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AppIcon(
                        AppIcons.ContentPaste,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            L10n.string(L10n.loginTapPaste),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            L10n.string(L10n.loginCopyFromBrowser),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    AppIcon(
                        AppIcons.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }

        Text(
            when {
                !pasteHint.isNullOrBlank() -> pasteHint
                hasValidUrl -> L10n.text(L10n.loginReady)
                else -> L10n.text(L10n.loginTip)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (!pasteHint.isNullOrBlank()) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

private fun firstNonEmptyLine(raw: String): String =
    raw.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        ?: raw.trim()

/** Xiaomi STS redirect: https://sts-hlth.io.mi.com/… */
private fun isValidStsRedirectUrl(raw: String): Boolean {
    val trimmed = firstNonEmptyLine(raw)
    if (trimmed.isEmpty()) return false
    val lower = trimmed.lowercase()
    if (lower.startsWith("https://sts-hlth.io.mi.com/") ||
        lower.startsWith("http://sts-hlth.io.mi.com/")
    ) {
        return true
    }
    // Host-style parse without android.net.Uri (KMP-safe)
    val withoutScheme = when {
        lower.startsWith("https://") -> trimmed.drop(8)
        lower.startsWith("http://") -> trimmed.drop(7)
        else -> return false
    }
    val host = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        .substringBefore(':')
        .lowercase()
    return host == "sts-hlth.io.mi.com" || host.endsWith(".sts-hlth.io.mi.com")
}

private fun invalidRedirectMessage(pasted: String): String {
    val lower = pasted.lowercase()
    return if (lower.startsWith("http://") || lower.startsWith("https://")) {
        L10n.text(L10n.loginInvalidLink)
    } else {
        L10n.text(L10n.loginNotWebLink)
    }
}

private fun redirectUrlSummary(raw: String): String {
    val trimmed = firstNonEmptyLine(raw)
    val withoutScheme = when {
        trimmed.startsWith("https://", ignoreCase = true) -> trimmed.drop(8)
        trimmed.startsWith("http://", ignoreCase = true) -> trimmed.drop(7)
        else -> return "sts-hlth.io.mi.com"
    }
    val host = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        .substringBefore(':')
    return host.ifBlank { "sts-hlth.io.mi.com" }
}

@Composable
private fun ErrorText(message: String?) {
    ErrorBanner(message)
}

@Composable
private fun ErrorBanner(message: String?) {
    if (message == null) return
    Spacer(Modifier.height(14.dp))
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
    ) {
        Row(
            Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            AppIcon(
                AppIcons.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = message,
                color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
