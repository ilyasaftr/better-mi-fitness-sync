package com.bettermifitness.sync.ui.dashboard

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import mi_fitness_app.composeapp.generated.resources.Res
import mi_fitness_app.composeapp.generated.resources.coach_bara_celebrate
import mi_fitness_app.composeapp.generated.resources.coach_bara_flex
import mi_fitness_app.composeapp.generated.resources.coach_bara_sleep
import org.jetbrains.compose.resources.painterResource

// iOS dashboard is native SwiftUI and renders Lottie there; this Compose
// fallback only covers the shared Compose surface on iOS.
@Composable
actual fun CoachBaraAnimation(emotion: BaraEmotion, modifier: Modifier) {
    val image = when (emotion) {
        BaraEmotion.Celebrate, BaraEmotion.Happy -> Res.drawable.coach_bara_celebrate
        BaraEmotion.Sleepy, BaraEmotion.Calm -> Res.drawable.coach_bara_sleep
        else -> Res.drawable.coach_bara_flex
    }
    Image(
        painterResource(image),
        contentDescription = "Coach Bara ${emotion.key}",
        modifier = modifier,
        contentScale = ContentScale.Fit,
    )
}
