package com.naonao.snapcopy.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState

/**
 * v2.0 深色磨砂（Snapper 3 / 截图里的剪贴板面板那个调子）：
 * 底 #121212 渐变 + 卡片 #1E1E1E 85% + 白 12% 描边 + 24dp 圆角，
 * 选中态是蓝色玻璃（和截图里“全部”那个蓝色药丸一样）。
 * Haze 挂上时卡片会糊住底下的内容，挂不上时底色和描边还在。
 */

@Composable
fun SnapDarkBackground(
    hazeState: HazeState,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFF141A17),
                        Color(0xFF101623),
                        Color(0xFF1A1226)
                    )
                )
            )
            .hazeSource(hazeState)
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .fillMaxWidth(0.7f)
                .height(220.dp)
                .background(
                    Brush.radialGradient(
                        listOf(Color(0xFF1E5C3A).copy(alpha = 0.55f), Color.Transparent)
                    )
                )
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth(0.8f)
                .height(260.dp)
                .background(
                    Brush.radialGradient(
                        listOf(Color(0xFF1D3A6E).copy(alpha = 0.5f), Color.Transparent)
                    )
                )
        )
        content()
    }
}

@Composable
fun DarkGlassCard(
    modifier: Modifier = Modifier,
    hazeState: HazeState? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val shape = RoundedCornerShape(24.dp)
    var cardModifier = modifier
        .clip(shape)
        .background(Color(0xFF1E1E1E).copy(alpha = 0.85f))
        .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
    if (hazeState != null) {
        cardModifier = cardModifier.hazeEffect(hazeState)
    }
    Box(modifier = cardModifier) {
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth(0.85f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            Color.White.copy(alpha = 0.35f),
                            Color.Transparent
                        )
                    )
                )
        )
        Box(modifier = Modifier.padding(16.dp)) { content() }
    }
}

@Composable
fun DarkGlassButton(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
        label = "dark_glass_press"
    )
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = modifier.graphicsLayer {
            scaleX = scale
            scaleY = scale
        },
        shape = RoundedCornerShape(20.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) Color(0xFF0A84FF)
            else Color.White.copy(alpha = 0.12f),
            contentColor = Color.White,
            disabledContainerColor = Color.White.copy(alpha = 0.06f),
            disabledContentColor = Color.White.copy(alpha = 0.35f)
        )
    ) {
        Text(text)
    }
}

/** 蓝色药丸 / 灰色药丸切换片（剪贴板顶部那排 tab 用的就是这个）。 */
@Composable
fun DarkChip(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    DarkGlassButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        selected = selected,
        enabled = enabled
    )
}


fun <T> snapSpring() = spring<T>(dampingRatio = 0.7f, stiffness = 300f)

/** 淡绿 → 淡蓝 → 淡紫渐变底，和牛马日记一个调子；hazeState 挂在这里当模糊源。 */
@Composable
fun SnapGradientBackground(
    hazeState: HazeState,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFFE7F9EF),
                        Color(0xFFE2EFFE),
                        Color(0xFFF1E8FF)
                    )
                )
            )
            .hazeSource(hazeState)
    ) {
        // 两团模糊色块，玻璃才有东西可折射
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .fillMaxWidth(0.7f)
                .height(220.dp)
                .background(
                    Brush.radialGradient(
                        listOf(Color(0xFF9BE8C0).copy(alpha = 0.55f), Color.Transparent)
                    )
                )
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth(0.8f)
                .height(260.dp)
                .background(
                    Brush.radialGradient(
                        listOf(Color(0xFF9CC8FF).copy(alpha = 0.5f), Color.Transparent)
                    )
                )
        )
        content()
    }
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    hazeState: HazeState? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val shape = RoundedCornerShape(28.dp)
    var cardModifier = modifier
        .clip(shape)
        .background(Color.White.copy(alpha = 0.18f))
        .border(1.dp, Color.White.copy(alpha = 0.35f), shape)
    if (hazeState != null) {
        // 默认样式：HazeDefaults 的 20dp 模糊 + 淡色，够用了，不另外引 materials 库
        cardModifier = cardModifier.hazeEffect(hazeState)
    }
    Box(modifier = cardModifier) {
        // 顶部一圈淡淡的高光描边
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth(0.85f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            Color.White.copy(alpha = 0.65f),
                            Color.Transparent
                        )
                    )
                )
        )
        Box(modifier = Modifier.padding(16.dp)) { content() }
    }
}

@Composable
fun GlassButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
        label = "glass_press"
    )
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = modifier.graphicsLayer {
            scaleX = scale
            scaleY = scale
        },
        shape = RoundedCornerShape(20.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.White.copy(alpha = 0.35f),
            contentColor = Color(0xFF1B3A2E),
            disabledContainerColor = Color.White.copy(alpha = 0.15f)
        )
    ) {
        Text(text)
    }
}
