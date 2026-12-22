package com.hoozter.outio

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val lightColors = lightColorScheme(
    primary = Color(0xFF5340C8),
    onPrimary = Color.White,
    secondaryContainer = Color(0xFFE7E0FF),
    onSecondaryContainer = Color(0xFF342675),
    surface = Color.White,
    surfaceContainer = Color(0xFFF0EBFA),
    surfaceContainerHigh = Color(0xFFEFE9FA),
    surfaceVariant = Color(0xFFEAE3F5),
    onSurface = Color(0xFF211A33),
    onSurfaceVariant = Color(0xFF514761),
    outline = Color(0xFF766B87),
    outlineVariant = Color(0xFFCFC5DE)
)

private val darkColors = darkColorScheme(
    primary = Color(0xFFC4BAFF),
    onPrimary = Color(0xFF2D1D75),
    secondaryContainer = Color(0xFF3A3059),
    onSecondaryContainer = Color(0xFFE9E2FF),
    surface = Color(0xFF252036),
    surfaceContainer = Color(0xFF2B253D),
    surfaceContainerHigh = Color(0xFF332B47),
    surfaceVariant = Color(0xFF373047),
    onSurface = Color(0xFFF3EDF9),
    onSurfaceVariant = Color(0xFFCDC2DA),
    outline = Color(0xFFA398B2),
    outlineVariant = Color(0xFF4F455F)
)

@Composable
internal fun OutioTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) darkColors else lightColors
    val background = colorResource(R.color.outio_background)
    MaterialTheme(
        colorScheme = colors.copy(background = background, onBackground = colors.onSurface),
        content = content
    )
}

@Composable
internal fun OutioCard(verticalPadding: Dp = 7.dp, content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(20.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = verticalPadding)) {
            content()
        }
    }
}
