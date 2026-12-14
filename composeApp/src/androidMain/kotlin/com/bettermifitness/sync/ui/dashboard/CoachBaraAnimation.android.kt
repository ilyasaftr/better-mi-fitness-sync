package com.bettermifitness.sync.ui.dashboard

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.airbnb.lottie.compose.LottieAnimation
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.LottieConstants
import com.airbnb.lottie.compose.animateLottieCompositionAsState
import com.airbnb.lottie.compose.rememberLottieComposition
import mi_fitness_app.composeapp.generated.resources.Res

@Composable
actual fun CoachBaraAnimation(emotion: BaraEmotion, modifier: Modifier) {
    val json by produceState<String?>(null, emotion) {
        value = runCatching {
            Res.readBytes("files/coach_bara_${emotion.key}.json").decodeToString()
        }.getOrNull()
    }
    val spec = LottieCompositionSpec.JsonString(json ?: "{}")
    val composition by rememberLottieComposition(spec)
    val progress by animateLottieCompositionAsState(
        composition,
        iterations = LottieConstants.IterateForever,
    )
    LottieAnimation(
        composition = composition,
        progress = { progress },
        modifier = modifier.semantics { contentDescription = "Coach Bara ${emotion.key}" },
    )
}
