package com.bettermifitness.sync.ui.icons

import androidx.annotation.DrawableRes
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import com.bettermifitness.sync.shared.R

/**
 * Official Material Symbols as Android vector drawables (res/drawable).
 * Tint with [AppIcon]. Android only; iOS icons are native SF Symbols.
 */
object AppIcons {
    @DrawableRes
    fun forMetric(key: String): Int = when (key) {
        "heart_rate", "hrv" -> MonitorHeart
        "resting_heart_rate", "temperature" -> Favorite
        "sleep" -> Bedtime
        "steps" -> DirectionsWalk
        "distance" -> Straighten
        "active_calories" -> LocalFireDepartment
        "spo2", "blood_pressure" -> Bloodtype
        "weight" -> MonitorWeight
        "workouts", "vo2_max" -> FitnessCenter
        else -> Sync
    }

    @get:DrawableRes val Mail: Int get() = R.drawable.ic_mail_24
    @get:DrawableRes val Sync: Int get() = R.drawable.ic_sync_24
    @get:DrawableRes val ArrowBack: Int get() = R.drawable.ic_arrow_back_24
    @get:DrawableRes val Close: Int get() = R.drawable.ic_close_24
    @get:DrawableRes val Logout: Int get() = R.drawable.ic_logout_24
    @get:DrawableRes val ContentPaste: Int get() = R.drawable.ic_content_paste_24
    @get:DrawableRes val ContentCopy: Int get() = R.drawable.ic_content_copy_24
    @get:DrawableRes val CheckCircle: Int get() = R.drawable.ic_check_circle_24
    @get:DrawableRes val ErrorOutline: Int get() = R.drawable.ic_error_outline_24
    @get:DrawableRes val MonitorHeart: Int get() = R.drawable.ic_monitor_heart_24
    @get:DrawableRes val Favorite: Int get() = R.drawable.ic_favorite_24
    @get:DrawableRes val Bedtime: Int get() = R.drawable.ic_bedtime_24
    @get:DrawableRes val DirectionsWalk: Int get() = R.drawable.ic_directions_walk_24
    @get:DrawableRes val Straighten: Int get() = R.drawable.ic_straighten_24
    @get:DrawableRes val LocalFireDepartment: Int get() = R.drawable.ic_local_fire_department_24
    @get:DrawableRes val Bloodtype: Int get() = R.drawable.ic_bloodtype_24
    @get:DrawableRes val MonitorWeight: Int get() = R.drawable.ic_monitor_weight_24
    @get:DrawableRes val FitnessCenter: Int get() = R.drawable.ic_fitness_center_24
    @get:DrawableRes val Settings: Int get() = R.drawable.ic_settings_24
    @get:DrawableRes val Tune: Int get() = R.drawable.ic_tune_24
    @get:DrawableRes val ChevronRight: Int get() = R.drawable.ic_chevron_right_24
}

@Composable
fun AppIcon(
    @DrawableRes icon: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    Icon(
        painter = painterResource(icon),
        contentDescription = contentDescription,
        modifier = modifier,
        tint = tint,
    )
}
