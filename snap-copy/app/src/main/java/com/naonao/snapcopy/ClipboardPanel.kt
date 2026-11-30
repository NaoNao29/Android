package com.naonao.snapcopy

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.naonao.snapcopy.ui.DarkGlassButton
import com.naonao.snapcopy.ui.DarkGlassCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * v2.0 剪贴板面板：按用户截图里的样式重做——深色磨砂底、顶部“剪贴板”标题、
 * 全部 / 收藏 / 图片 / 文本 tab（文件 / 链接目前只有图片和文字可存，
 * 灰掉显示，不造假数据）、两列瀑布流卡片、每张卡片带相对时间、
 * 收藏星和 ... 菜单。图片卡按原图比例显示，不再强制压成 0.6。
 *
 * 同一套 UI 两个宿主：
 * - ClipboardActivity（用户在 App 里主动打开）
 * - 无障碍服务里的 overlay（底部上滑 / 手柄菜单打开，不切任务）
 * 所以这里只依赖 Context，不依赖 Activity。
 */
private enum class ClipTab { ALL, FAV, IMAGE, TEXT }

@Composable
fun ClipboardPanelContent(onClose: () -> Unit) {
    val context = LocalContext.current
    var items by remember { mutableStateOf<List<ClipItem>>(emptyList()) }
    var tab by remember { mutableStateOf(ClipTab.ALL) }
    var query by remember { mutableStateOf("") }
    var searchVisible by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    var dragging by remember { mutableStateOf(false) }

    fun reload() {
        items = ClipboardHistory.listItems(context)
    }

    LaunchedEffect(Unit) { reload() }

    val filtered = items.filter { item ->
        val tabOk = when (tab) {
            ClipTab.ALL -> true
            ClipTab.FAV -> item.favorite
            ClipTab.IMAGE -> item.type == ClipType.IMAGE
            ClipTab.TEXT -> item.type == ClipType.TEXT
        }
        val queryOk = query.isBlank() ||
            (item.type == ClipType.TEXT && (item.text ?: "").contains(query, ignoreCase = true))
        tabOk && queryOk
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .padding(16.dp)
    ) {
        DarkGlassCard(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                // 顶栏：标题 + 搜索 + 关闭
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "剪贴板",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { searchVisible = !searchVisible }) {
                            Icon(
                                Icons.Filled.Search,
                                contentDescription = "搜索",
                                tint = Color.White
                            )
                        }
                        IconButton(onClick = onClose) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = "关闭",
                                tint = Color.White
                            )
                        }
                    }
                }
                if (searchVisible) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text("搜文字卡片…", color = Color.White.copy(alpha = 0.5f)) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF0A84FF),
                            unfocusedBorderColor = Color.White.copy(alpha = 0.25f),
                            cursorColor = Color(0xFF0A84FF)
                        )
                    )
                }
                // tab 行：v3.0 改成小药丸——11sp 字、24dp 高、横向 6dp 内边距、
                // 间距 6dp，一行瘦瘦地摆下，不再占一整条大按钮。
                // 文件 / 链接目前存不了，灰掉显示，不造假数据
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SmallTabChip("全部", tab == ClipTab.ALL, onClick = { tab = ClipTab.ALL })
                    SmallTabChip("收藏", tab == ClipTab.FAV, onClick = { tab = ClipTab.FAV })
                    SmallTabChip("图片", tab == ClipTab.IMAGE, onClick = { tab = ClipTab.IMAGE })
                    SmallTabChip("文本", tab == ClipTab.TEXT, onClick = { tab = ClipTab.TEXT })
                    SmallTabChip("文件", false, enabled = false, onClick = {})
                    SmallTabChip("链接", false, enabled = false, onClick = {})
                }
                Text(
                    if (dragging) "松手就粘贴到当前输入框"
                    else "点一下重新复制 · 按住拖出来松手粘贴到输入框",
                    fontSize = 12.sp,
                    color = Color.White.copy(alpha = 0.55f),
                    modifier = Modifier.padding(top = 10.dp)
                )
                if (filtered.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (items.isEmpty()) "还没有复制过的内容"
                            else "这个分类里没有内容",
                            color = Color.White.copy(alpha = 0.6f),
                            fontSize = 15.sp
                        )
                    }
                } else {
                    LazyVerticalStaggeredGrid(
                        columns = StaggeredGridCells.Fixed(2),
                        modifier = Modifier
                            .weight(1f)
                            .padding(top = 12.dp),
                        contentPadding = PaddingValues(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalItemSpacing = 10.dp
                    ) {
                        items(filtered, key = { it.id }) { item ->
                            ClipCard(
                                item = item,
                                menuExpanded = menuFor == item.id,
                                onMenuOpen = { menuFor = item.id },
                                onMenuDismiss = { menuFor = null },
                                onToggleFavorite = {
                                    ClipboardHistory.toggleFavorite(context, item.id)
                                    reload()
                                },
                                onDelete = {
                                    ClipboardHistory.deleteItem(context, item)
                                    menuFor = null
                                    reload()
                                },
                                onTap = {
                                    when (item.type) {
                                        ClipType.IMAGE -> item.filePath?.let {
                                            ScreenshotHelper.copyImageToClipboard(
                                                context, File(it), saveHistory = false
                                            )
                                        }
                                        ClipType.TEXT -> item.text?.let {
                                            ScreenshotHelper.copyTextToClipboard(context, it)
                                        }
                                    }
                                },
                                onDragStart = { dragging = true },
                                onDragEnd = {
                                    dragging = false
                                    when (item.type) {
                                        ClipType.IMAGE -> item.filePath?.let {
                                            ScreenshotHelper.copyImageToClipboard(
                                                context, File(it), saveHistory = false
                                            )
                                        }
                                        ClipType.TEXT -> item.text?.let {
                                            ScreenshotHelper.copyTextToClipboard(context, it)
                                        }
                                    }
                                    SnapAccessibilityService.requestPaste(context)
                                }
                            )
                        }
                    }
                }
                // 底栏：保存文字 / 清空
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${items.size} 条",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.55f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DarkGlassButton(
                            text = "保存文字",
                            onClick = {
                                val text = ScreenshotHelper.readSystemClipboardText(context)
                                if (text == null) {
                                    Toast.makeText(context, "剪贴板里没有文字", Toast.LENGTH_SHORT).show()
                                } else {
                                    val saved = ClipboardHistory.addText(context, text)
                                    if (saved == null) {
                                        Toast.makeText(context, "这条文字已经存过了", Toast.LENGTH_SHORT).show()
                                    } else {
                                        reload()
                                        Toast.makeText(context, "已保存文字", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        )
                        DarkGlassButton(
                            text = "清空全部",
                            onClick = {
                                ClipboardHistory.clear(context)
                                reload()
                                Toast.makeText(context, "已清空", Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ClipCard(
    item: ClipItem,
    menuExpanded: Boolean,
    onMenuOpen: () -> Unit,
    onMenuDismiss: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDelete: () -> Unit,
    onTap: () -> Unit,
    onDragStart: () -> Unit,
    onDragEnd: () -> Unit
) {
    val context = LocalContext.current
    var bitmap by remember(item.id) { mutableStateOf<Bitmap?>(null) }
    var aspect by remember(item.id) { mutableStateOf(1f) }

    LaunchedEffect(item) {
        if (item.type == ClipType.IMAGE && item.filePath != null) {
            val loaded = withContext(Dispatchers.IO) {
                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(item.filePath, bounds)
                    val ratio = if (bounds.outHeight > 0) {
                        (bounds.outWidth.toFloat() / bounds.outHeight)
                            .coerceIn(0.4f, 2.5f)
                    } else {
                        1f
                    }
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    ratio to BitmapFactory.decodeFile(item.filePath, opts)
                } catch (_: Exception) {
                    1f to null
                }
            }
            aspect = loaded.first
            bitmap = loaded.second
        }
    }

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(24.dp))
            .background(Color(0xFF2C2C2E))
            .pointerInput(item.id) {
                detectTapGestures(onTap = { onTap() })
            }
            .pointerInput(item.id) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { onDragStart() },
                    onDragEnd = { onDragEnd() },
                    onDragCancel = { onDragEnd() },
                    onDrag = { _, _ -> }
                )
            }
            .padding(12.dp)
    ) {
        Column {
            // 卡片头：相对时间 + 收藏星 + ... 菜单
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    formatRelativeTime(item.timeMs),
                    fontSize = 12.sp,
                    color = Color.White.copy(alpha = 0.6f)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onToggleFavorite,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            if (item.favorite) Icons.Filled.Star else Icons.Filled.FavoriteBorder,
                            contentDescription = "收藏",
                            tint = if (item.favorite) Color(0xFFFFC107) else Color.White.copy(alpha = 0.6f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        onClick = onMenuOpen,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Filled.MoreVert,
                            contentDescription = "更多",
                            tint = Color.White.copy(alpha = 0.7f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = onMenuDismiss
            ) {
                DropdownMenuItem(
                    text = { Text("复制") },
                    onClick = {
                        onMenuDismiss()
                        onTap()
                    }
                )
                DropdownMenuItem(
                    text = { Text("粘贴到输入框") },
                    onClick = {
                        onMenuDismiss()
                        onTap()
                        SnapAccessibilityService.requestPaste(context)
                    }
                )
                DropdownMenuItem(
                    text = { Text(if (item.favorite) "取消收藏" else "收藏") },
                    onClick = {
                        onMenuDismiss()
                        onToggleFavorite()
                    }
                )
                if (item.type == ClipType.IMAGE) {
                    DropdownMenuItem(
                        text = { Text("识别文字 / 扫码") },
                        onClick = {
                            onMenuDismiss()
                            item.filePath?.let {
                                ScreenshotHelper.requestOcr(context, File(it))
                            }
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("钉住到屏幕上") },
                        onClick = {
                            onMenuDismiss()
                            item.filePath?.let {
                                ScreenshotHelper.requestPin(context, File(it))
                            }
                        }
                    )
                }
                DropdownMenuItem(
                    text = { Text("删除") },
                    onClick = onDelete
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            when (item.type) {
                ClipType.IMAGE -> {
                    val bmp = bitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "已复制的图片",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(aspect)
                                .clip(RoundedCornerShape(16.dp))
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color.White.copy(alpha = 0.08f))
                        )
                    }
                }
                ClipType.TEXT -> {
                    Text(
                        item.text ?: "",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                        maxLines = 8,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * v3.0 瘦 tab 药丸：11sp 字、24dp 高、横向 6dp 内边距。
 * 不用 DarkChip（那是 Material3 Button，最小高度 40dp 压不下来）。
 */
@Composable
private fun SmallTabChip(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .height(24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                when {
                    !enabled -> Color.White.copy(alpha = 0.06f)
                    selected -> Color(0xFF0A84FF)
                    else -> Color.White.copy(alpha = 0.12f)
                }
            )
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 11.sp,
            color = if (!enabled) Color.White.copy(alpha = 0.35f) else Color.White,
            maxLines = 1
        )
    }
}
