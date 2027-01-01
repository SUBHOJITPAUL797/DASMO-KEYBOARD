// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import helium314.keyboard.latin.R
import helium314.keyboard.latin.utils.Theme
import helium314.keyboard.latin.utils.UncachedInputMethodManagerUtils
import helium314.keyboard.latin.utils.previewDark
import helium314.keyboard.latin.voice.tinyasr.TinyAsrModelManager
import helium314.keyboard.latin.voice.tinyasr.TinyAsrNative
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun WelcomeWizard(
    close: () -> Unit,
    finish: () -> Unit
) {
    val ctx = LocalContext.current
    val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    fun determineStep(): Int = when {
        !UncachedInputMethodManagerUtils.isThisImeEnabled(ctx, imm) -> 0
        !UncachedInputMethodManagerUtils.isThisImeCurrent(ctx, imm) -> 2
        else -> 3
    }

    var step by rememberSaveable { mutableIntStateOf(determineStep()) }
    val appName = stringResource(ctx.applicationInfo.labelRes)

    // Auto-advance smoothly as soon as the user enables or selects DASMO Keyboard
    LaunchedEffect(step) {
        if (step == 1) {
            while (step == 1) {
                val enabled = withContext(Dispatchers.IO) {
                    UncachedInputMethodManagerUtils.isThisImeEnabled(ctx, imm)
                }
                if (enabled) {
                    step = if (UncachedInputMethodManagerUtils.isThisImeCurrent(ctx, imm)) 3 else 2
                    break
                }
                delay(200)
            }
        } else if (step == 2) {
            while (step == 2) {
                val current = withContext(Dispatchers.IO) {
                    UncachedInputMethodManagerUtils.isThisImeCurrent(ctx, imm)
                }
                if (current) {
                    step = 3
                    break
                }
                delay(120)
            }
        }
    }

    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        step = determineStep()
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                StepProgressIndicator(currentStep = step, totalSteps = 4)
                Spacer(Modifier.height(24.dp))

                AnimatedContent(
                    targetState = step,
                    transitionSpec = {
                        val forward = targetState >= initialState
                        (slideInHorizontally { if (forward) it / 3 else -it / 3 } + fadeIn()) togetherWith
                            (slideOutHorizontally { if (forward) -it / 3 else it / 3 } + fadeOut())
                    },
                    label = "onboarding_step"
                ) { activeStep ->
                    when (activeStep) {
                        0 -> WelcomeIntroStep(
                            appName = appName,
                            onGetStarted = {
                                step = if (UncachedInputMethodManagerUtils.isThisImeEnabled(ctx, imm)) {
                                    if (UncachedInputMethodManagerUtils.isThisImeCurrent(ctx, imm)) 3 else 2
                                } else 1
                            }
                        )
                        1 -> SetupActionStep(
                            badgeNumber = "1",
                            iconRes = R.drawable.ic_setup_key,
                            title = stringResource(R.string.setup_step1_title, appName),
                            description = stringResource(R.string.setup_step1_instruction, appName),
                            hint = "Toggle $appName ON, then come right back — we'll move to the next step automatically.",
                            primaryLabel = stringResource(R.string.setup_step1_action),
                            onPrimary = {
                                val intent = Intent(Settings.ACTION_INPUT_METHOD_SETTINGS).apply {
                                    addCategory(Intent.CATEGORY_DEFAULT)
                                }
                                settingsLauncher.launch(intent)
                            },
                            secondaryLabel = "Back",
                            onSecondary = { step = 0 }
                        )
                        2 -> SetupActionStep(
                            badgeNumber = "2",
                            iconRes = R.drawable.ic_setup_select,
                            title = stringResource(R.string.setup_step2_title, appName),
                            description = stringResource(R.string.setup_step2_instruction, appName),
                            hint = "Tap the button below and select $appName from the keyboard list.",
                            primaryLabel = stringResource(R.string.setup_step2_action),
                            onPrimary = { imm.showInputMethodPicker() },
                            secondaryLabel = "Skip for now",
                            onSecondary = { step = 3 }
                        )
                        else -> ReadyAndVoiceStep(
                            appName = appName,
                            onOpenSettings = close,
                            onFinish = finish
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StepProgressIndicator(currentStep: Int, totalSteps: Int) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(totalSteps) { index ->
            val isActive = index == currentStep
            val isDone = index < currentStep
            val width by animateDpAsState(
                targetValue = if (isActive) 28.dp else 8.dp,
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                label = "step_dot_width"
            )
            val color = when {
                isActive -> MaterialTheme.colorScheme.primary
                isDone -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                else -> MaterialTheme.colorScheme.outlineVariant
            }
            Box(
                modifier = Modifier
                    .height(8.dp)
                    .width(width)
                    .clip(CircleShape)
                    .background(color)
            )
        }
    }
}

@Composable
private fun WelcomeIntroStep(
    appName: String,
    onGetStarted: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(88.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Image(
                painter = painterResource(R.mipmap.ic_launcher_round),
                contentDescription = appName,
                modifier = Modifier.size(72.dp).clip(CircleShape)
            )
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = stringResource(R.string.setup_welcome_title, appName),
            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Fast, private keyboard built for Bangla ↔ Benglish typing and offline voice.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))

        FeatureHighlightCard(
            iconRes = R.drawable.sym_keyboard_language_switch,
            title = "Bangla ↔ Benglish on Space",
            subtitle = "Type in Bengali and press Space to convert directly into Banglish (or switch the other way in 1 tap)."
        )
        Spacer(Modifier.height(10.dp))
        FeatureHighlightCard(
            iconRes = R.drawable.sym_keyboard_voice_lxx,
            title = "Offline TinyASR Voice Typing",
            subtitle = "Powered by Telegram's on-device TinyASR for Bengali, English, and Hindi with auto language detection."
        )
        Spacer(Modifier.height(10.dp))
        FeatureHighlightCard(
            iconRes = R.drawable.ic_settings_about_update,
            title = "One-Tap In-App Updates",
            subtitle = "Stay up to date right from Settings → About → Check for Updates."
        )

        Spacer(Modifier.height(28.dp))
        Button(
            onClick = onGetStarted,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(
                text = "Get Started",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
            )
        }
    }
}

@Composable
private fun FeatureHighlightCard(
    iconRes: Int,
    title: String,
    subtitle: String
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SetupActionStep(
    badgeNumber: String,
    iconRes: Int,
    title: String,
    description: String,
    hint: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String,
    onSecondary: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = badgeNumber,
                style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
        Spacer(Modifier.height(18.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = description,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        Spacer(Modifier.height(28.dp))
        Button(
            onClick = onPrimary,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(
                text = primaryLabel,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
            )
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onSecondary) {
            Text(secondaryLabel)
        }
    }
}

@Composable
private fun ReadyAndVoiceStep(
    appName: String,
    onOpenSettings: () -> Unit,
    onFinish: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var refreshTick by remember { mutableIntStateOf(0) }
    var downloadingLang by remember { mutableStateOf<String?>(null) }
    var downloadPercent by remember { mutableFloatStateOf(0f) }
    var downloadLabel by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(68.dp)
                .clip(CircleShape)
                .background(Color(0xFF1E8E3E).copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_setup_check),
                contentDescription = null,
                tint = Color(0xFF1E8E3E),
                modifier = Modifier.size(38.dp)
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = "You're all set!",
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "$appName is active. Download offline TinyASR voice packs below (optional) so mic typing works privately with zero internet.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(18.dp))

        if (TinyAsrNative.isLibraryLoaded) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Offline Voice Packs (TinyASR)",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(10.dp))

                    val packs = listOf(
                        Triple(TinyAsrModelManager.CODE_BN, "Bengali (বাংলা)", "34 MB"),
                        Triple(TinyAsrModelManager.CODE_EN, "English", "32 MB"),
                        Triple(TinyAsrModelManager.CODE_HI, "Hindi (हिन्दी)", "30 MB")
                    )

                    packs.forEachIndexed { idx, (code, label, sizeLabel) ->
                        val installed = remember(refreshTick, code) {
                            TinyAsrModelManager.isLanguageReady(ctx, code)
                        }
                        val isBusy = downloadingLang == code
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surface)
                                .clickable(enabled = !installed && downloadingLang == null) {
                                    downloadingLang = code
                                    downloadPercent = 0f
                                    downloadLabel = "Preparing $label…"
                                    scope.launch {
                                        val res = TinyAsrModelManager.downloadLanguagePack(
                                            context = ctx,
                                            langCode = code,
                                            includeLid = true
                                        ) { prog ->
                                            downloadPercent = (prog.percent / 100f).coerceIn(0f, 1f)
                                            downloadLabel = "${prog.stageLabel} (${prog.percent}%)"
                                        }
                                        downloadingLang = null
                                        res.onSuccess {
                                            refreshTick++
                                            Toast.makeText(ctx, "$label ready offline!", Toast.LENGTH_SHORT).show()
                                        }.onFailure { err ->
                                            if (err !is CancellationException) {
                                                Toast.makeText(
                                                    ctx,
                                                    "Download failed: ${err.localizedMessage ?: "error"}",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                        }
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = when {
                                    installed -> "✓ Ready"
                                    isBusy -> "Downloading…"
                                    else -> "Get ($sizeLabel)"
                                },
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = if (installed) Color(0xFF1E8E3E) else MaterialTheme.colorScheme.primary
                            )
                        }
                        if (idx < packs.lastIndex) Spacer(Modifier.height(8.dp))
                    }

                    if (downloadingLang != null) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = downloadLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { downloadPercent },
                            modifier = Modifier.fillMaxWidth().clip(CircleShape)
                        )
                    }
                }
            }
            Spacer(Modifier.height(22.dp))
        }

        Button(
            onClick = onFinish,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(
                text = "Start Typing",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
            )
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onOpenSettings,
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(text = stringResource(R.string.setup_step3_action))
        }
    }
}

@Preview
@Composable
private fun Preview() {
    Theme(previewDark) {
        Surface {
            WelcomeWizard({}, {})
        }
    }
}

@Preview(device = "spec:orientation=landscape,width=400dp,height=780dp")
@Composable
private fun WidePreview() {
    Theme(previewDark) {
        Surface {
            WelcomeWizard({}, {})
        }
    }
}
