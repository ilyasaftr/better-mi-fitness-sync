package com.bettermifitness.sync.platform

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType

/** Login field keyboard options (Android; iOS login is native SwiftUI). */
fun loginKeyboardOptions(
    keyboardType: KeyboardType,
    imeAction: ImeAction = ImeAction.Default,
): KeyboardOptions = KeyboardOptions(
    keyboardType = keyboardType,
    imeAction = imeAction,
)
