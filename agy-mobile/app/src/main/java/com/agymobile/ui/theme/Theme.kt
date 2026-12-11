package com.agymobile.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/**
 * ChatGPT-mobile-inspired monochrome-first Light color scheme:
 * Pure #FFFFFF canvas, #F4F4F4 user bubbles & pill composer, #F9F9F9 drawer,
 * #E5E5E5 hairline borders, #0D0D0D primary ink & send button, #6E6E6E secondary text.
 */
private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF0D0D0D),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF4F4F4),
    onPrimaryContainer = Color(0xFF0D0D0D),
    secondary = Color(0xFF5D5D5D),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFF4F4F4),
    onSecondaryContainer = Color(0xFF0D0D0D),
    tertiary = Color(0xFF424242),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFEEEEEE),
    onTertiaryContainer = Color(0xFF0D0D0D),
    error = Color(0xFFD92D20),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFEF3F2),
    onErrorContainer = Color(0xFF912018),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF0D0D0D),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0D0D0D),
    surfaceVariant = Color(0xFFF4F4F4),
    onSurfaceVariant = Color(0xFF6E6E6E),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF9F9F9),
    surfaceContainer = Color(0xFFF4F4F4),
    surfaceContainerHigh = Color(0xFFEBEBEB),
    surfaceContainerHighest = Color(0xFFE0E0E0),
    outline = Color(0xFFD1D1D1),
    outlineVariant = Color(0xFFE5E5E5)
)

/**
 * ChatGPT-mobile-inspired monochrome-first Dark color scheme:
 * #212121 canvas, #2F2F2F user bubbles & pill composer, #171717 drawer,
 * #383838 hairline borders, #ECECEC primary text, #9B9B9B secondary text.
 */
private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFFFFFFFF),
    onPrimary = Color(0xFF0D0D0D),
    primaryContainer = Color(0xFF2F2F2F),
    onPrimaryContainer = Color(0xFFECECEC),
    secondary = Color(0xFFB4B4B4),
    onSecondary = Color(0xFF0D0D0D),
    secondaryContainer = Color(0xFF2F2F2F),
    onSecondaryContainer = Color(0xFFECECEC),
    tertiary = Color(0xFFC5C5C5),
    onTertiary = Color(0xFF0D0D0D),
    tertiaryContainer = Color(0xFF2F2F2F),
    onTertiaryContainer = Color(0xFFECECEC),
    error = Color(0xFFF97066),
    onError = Color(0xFF3A0E0D),
    errorContainer = Color(0xFF361A1A),
    onErrorContainer = Color(0xFFFDA29B),
    background = Color(0xFF212121),
    onBackground = Color(0xFFECECEC),
    surface = Color(0xFF212121),
    onSurface = Color(0xFFECECEC),
    surfaceVariant = Color(0xFF2F2F2F),
    onSurfaceVariant = Color(0xFF9B9B9B),
    surfaceContainerLowest = Color(0xFF171717),
    surfaceContainerLow = Color(0xFF171717),
    surfaceContainer = Color(0xFF2F2F2F),
    surfaceContainerHigh = Color(0xFF383838),
    surfaceContainerHighest = Color(0xFF424242),
    outline = Color(0xFF4E4E4E),
    outlineVariant = Color(0xFF383838)
)

@Immutable
data class AgySemanticColors(
    val drawerBackground: Color,
    val userBubble: Color,
    val composerBackground: Color,
    val popoverBackground: Color,
    val popoverIconBadge: Color,
    val sendButtonBackground: Color,
    val sendButtonContent: Color,
    val link: Color,
    val online: Color,
    val offline: Color,
    val running: Color,
    val warning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val sandbox: Color,
    val sandboxContainer: Color,
    val diffAddBackground: Color,
    val diffAddGutter: Color,
    val diffAddText: Color,
    val diffDeleteBackground: Color,
    val diffDeleteGutter: Color,
    val diffDeleteText: Color,
    val diffHunkBackground: Color,
    val diffHunkText: Color,
    val codeBackground: Color,
    val codeHeaderBackground: Color,
    val codeBorder: Color,
    val markdownCodeBackground: Color,
    val markdownCodeHeaderBackground: Color,
    val markdownCodeHeaderText: Color,
    val markdownCodeText: Color,
    val markdownCodeBorder: Color,
    val syntaxKeyword: Color,
    val syntaxString: Color,
    val syntaxComment: Color,
    val syntaxNumber: Color,
    val syntaxType: Color,
    val syntaxAnnotation: Color,
    val darkSyntaxKeyword: Color,
    val darkSyntaxString: Color,
    val darkSyntaxComment: Color,
    val darkSyntaxNumber: Color,
    val darkSyntaxType: Color,
    val darkSyntaxAnnotation: Color
)

private val LightAgySemanticColors = AgySemanticColors(
    drawerBackground = Color(0xFFF9F9F9),
    userBubble = Color(0xFFF4F4F4),
    composerBackground = Color(0xFFF4F4F4),
    popoverBackground = Color(0xFFFFFFFF),
    popoverIconBadge = Color(0xFFF2F2F2),
    sendButtonBackground = Color(0xFF0D0D0D),
    sendButtonContent = Color(0xFFFFFFFF),
    link = Color(0xFF1D4ED8),
    online = Color(0xFF16A34A),
    offline = Color(0xFFA3A3A3),
    running = Color(0xFF2563EB),
    warning = Color(0xFFD97706),
    warningContainer = Color(0xFFFFFBEB),
    onWarningContainer = Color(0xFF92400E),
    sandbox = Color(0xFF4B5563),
    sandboxContainer = Color(0xFFF0F0F0),
    diffAddBackground = Color(0xFFECFDF3),
    diffAddGutter = Color(0xFFDCFCE7),
    diffAddText = Color(0xFF166534),
    diffDeleteBackground = Color(0xFFFEF3F2),
    diffDeleteGutter = Color(0xFFFEE4E2),
    diffDeleteText = Color(0xFFB42318),
    diffHunkBackground = Color(0xFFF4F4F4),
    diffHunkText = Color(0xFF6E6E6E),
    codeBackground = Color(0xFFF9F9F9),
    codeHeaderBackground = Color(0xFFF0F0F0),
    codeBorder = Color(0xFFE5E5E5),
    markdownCodeBackground = Color(0xFF0D0D0D),
    markdownCodeHeaderBackground = Color(0xFF2F2F2F),
    markdownCodeHeaderText = Color(0xFFB4B4B4),
    markdownCodeText = Color(0xFFECECEC),
    markdownCodeBorder = Color(0xFF2F2F2F),
    syntaxKeyword = Color(0xFFB42318),
    syntaxString = Color(0xFF0E7490),
    syntaxComment = Color(0xFF8E8E8E),
    syntaxNumber = Color(0xFF1D4ED8),
    syntaxType = Color(0xFF6D28D9),
    syntaxAnnotation = Color(0xFFB45309),
    darkSyntaxKeyword = Color(0xFFFF7B72),
    darkSyntaxString = Color(0xFFA5D6FF),
    darkSyntaxComment = Color(0xFF8B949E),
    darkSyntaxNumber = Color(0xFF79C0FF),
    darkSyntaxType = Color(0xFFD2A8FF),
    darkSyntaxAnnotation = Color(0xFFFFA657)
)

private val DarkAgySemanticColors = AgySemanticColors(
    drawerBackground = Color(0xFF171717),
    userBubble = Color(0xFF2F2F2F),
    composerBackground = Color(0xFF2F2F2F),
    popoverBackground = Color(0xFF2B2B2B),
    popoverIconBadge = Color(0xFF3B3B3B),
    sendButtonBackground = Color(0xFFFFFFFF),
    sendButtonContent = Color(0xFF0D0D0D),
    link = Color(0xFF7AA2F7),
    online = Color(0xFF4ADE80),
    offline = Color(0xFF6E6E6E),
    running = Color(0xFF60A5FA),
    warning = Color(0xFFFBBF24),
    warningContainer = Color(0xFF2D2412),
    onWarningContainer = Color(0xFFFDE68A),
    sandbox = Color(0xFFD4D4D4),
    sandboxContainer = Color(0xFF2F2F2F),
    diffAddBackground = Color(0xFF122B1E),
    diffAddGutter = Color(0xFF173827),
    diffAddText = Color(0xFF6EE7B7),
    diffDeleteBackground = Color(0xFF331719),
    diffDeleteGutter = Color(0xFF451E21),
    diffDeleteText = Color(0xFFFDA29B),
    diffHunkBackground = Color(0xFF2A2A2A),
    diffHunkText = Color(0xFF9B9B9B),
    codeBackground = Color(0xFF171717),
    codeHeaderBackground = Color(0xFF2A2A2A),
    codeBorder = Color(0xFF383838),
    markdownCodeBackground = Color(0xFF0D0D0D),
    markdownCodeHeaderBackground = Color(0xFF2F2F2F),
    markdownCodeHeaderText = Color(0xFFB4B4B4),
    markdownCodeText = Color(0xFFECECEC),
    markdownCodeBorder = Color(0xFF383838),
    syntaxKeyword = Color(0xFFFF7B72),
    syntaxString = Color(0xFFA5D6FF),
    syntaxComment = Color(0xFF8B949E),
    syntaxNumber = Color(0xFF79C0FF),
    syntaxType = Color(0xFFD2A8FF),
    syntaxAnnotation = Color(0xFFFFA657),
    darkSyntaxKeyword = Color(0xFFFF7B72),
    darkSyntaxString = Color(0xFFA5D6FF),
    darkSyntaxComment = Color(0xFF8B949E),
    darkSyntaxNumber = Color(0xFF79C0FF),
    darkSyntaxType = Color(0xFFD2A8FF),
    darkSyntaxAnnotation = Color(0xFFFFA657)
)

@Immutable
data class AgyCodeTypography(
    val codeBlock: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 12.5.sp,
        lineHeight = 19.sp
    ),
    val inlineCode: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp
    ),
    val diffLine: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 18.5.sp
    ),
    val lineNumber: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 18.5.sp
    ),
    val filePath: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    val badgeMono: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp
    )
)

val AgyTypography = Typography(
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.5.sp,
        lineHeight = 22.sp,
        letterSpacing = (-0.1).sp
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 15.5.sp,
        lineHeight = 24.sp
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 21.sp
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.5.sp,
        lineHeight = 17.sp
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 13.5.sp,
        lineHeight = 18.sp
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp
    )
)

val LocalAgyColors = staticCompositionLocalOf { LightAgySemanticColors }
val LocalAgyCodeTypography = staticCompositionLocalOf { AgyCodeTypography() }
val LocalAgyIsDark = staticCompositionLocalOf { false }

object AgyTheme {
    val colors: AgySemanticColors
        @Composable
        @ReadOnlyComposable
        get() = LocalAgyColors.current

    val codeTypography: AgyCodeTypography
        @Composable
        @ReadOnlyComposable
        get() = LocalAgyCodeTypography.current

    val isDark: Boolean
        @Composable
        @ReadOnlyComposable
        get() = LocalAgyIsDark.current
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Monochrome-first Material 3 theme inspired by ChatGPT mobile.
 * Supports explicit System / Light / Dark override with WindowInsetsControllerCompat bar icon sync,
 * plus optional Android 12+ dynamic color.
 */
@Composable
fun AgyMobileTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = view.context.findActivity()?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !darkTheme
            insetsController.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    val semanticColors = if (darkTheme) DarkAgySemanticColors else LightAgySemanticColors
    val codeTypography = AgyCodeTypography()

    CompositionLocalProvider(
        LocalAgyColors provides semanticColors,
        LocalAgyCodeTypography provides codeTypography,
        LocalAgyIsDark provides darkTheme
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AgyTypography,
            content = content
        )
    }
}
