package com.tidebox.vm.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// TideBox 品牌色：深海蓝 + 潮汐青
private val TideBlue = Color(0xFF0B6BCB)
private val TideTeal = Color(0xFF00A0A8)

private val LightColors = lightColorScheme(
    primary = TideBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E8FF),
    secondary = TideTeal,
    secondaryContainer = Color(0xFFB8F0F2),
    tertiary = Color(0xFF7B5EA7),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8FC2FF),
    onPrimary = Color(0xFF003258),
    primaryContainer = Color(0xFF004B8D),
    secondary = Color(0xFF4FD8DE),
    secondaryContainer = Color(0xFF006A70),
    tertiary = Color(0xFFCFA8FF),
)

@Composable
fun TideBoxTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        darkTheme -> DarkColors
        else -> LightColors
    }
    MaterialTheme(colorScheme = colors, content = content)
}
