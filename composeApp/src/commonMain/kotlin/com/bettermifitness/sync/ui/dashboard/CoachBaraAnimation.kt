package com.bettermifitness.sync.ui.dashboard

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Animated Coach Bara (Lottie). PNG assets remain only as fallback. */
@Composable
expect fun CoachBaraAnimation(emotion: BaraEmotion, modifier: Modifier = Modifier)
