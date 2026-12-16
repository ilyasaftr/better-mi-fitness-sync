package com.bettermifitness.sync.i18n

import androidx.compose.runtime.Composable
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.stringResource

/** Android Compose access to the shared [L10n] catalog. */
@Composable
fun L10n.string(res: StringResource): String = stringResource(res)

@Composable
fun L10n.stringFmt(res: StringResource, vararg args: Any): String = stringResource(res, *args)
