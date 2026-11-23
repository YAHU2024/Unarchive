package com.unarchive.android.editor.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unarchive.android.card.CardAsset
import com.unarchive.android.card.KnowledgeCard
import com.unarchive.android.ui.components.AppIcon
import com.unarchive.android.ui.components.AppIcons
import com.unarchive.android.ui.components.UnarchiveIconButton
import com.unarchive.android.ui.theme.LocalMotionPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One nested transition in the existing dock; the IME handoff still only sees Insert. */
@Composable
internal fun NoteImageDockTransition(gallery: Boolean, content: @Composable (gallery: Boolean, active: Boolean) -> Unit) {
    val motion = LocalMotionPolicy.current
    if (!motion.animateLayout) {
        content(gallery, true)
        return
    }
    val side = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val duration = motion.shortDurationMillis.coerceIn(180, 240)
    AnimatedContent(gallery, modifier = Modifier.fillMaxWidth().clipToBounds(), transitionSpec = {
        val direction = if (targetState) side else -side
        (slideInHorizontally(tween(duration, easing = FastOutSlowInEasing)) { direction * it / 9 } + fadeIn(tween(duration)))
            .togetherWith(slideOutHorizontally(tween(duration, easing = FastOutSlowInEasing)) { -direction * it / 9 } +
                fadeOut(tween(duration * 2 / 3)))
            .using(null)
    }, label = "note-dock-image-page") { page ->
        content(page, page == gallery)
    }
}

@Composable
internal fun NoteExistingImageDock(maxHeight: Dp, assets: List<CardAsset>, readAsset: (CardAsset) -> ByteArray?,
    enabled: Boolean, pendingAssetId: String?, onBack: () -> Unit, onSelect: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < .5f
    val paper = noteCommandTrayColor()
    val tile = if (dark) Color(0xFF303238) else Color(0xFFEBEFF2)
    val backFocus = remember { FocusRequester() }
    LaunchedEffect(enabled) { if (enabled) backFocus.requestFocus() }
    BoxWithConstraints(Modifier.fillMaxWidth().height(maxHeight).background(paper)
        .then(if (enabled) Modifier.testTag("markdown-note-existing-image-gallery")
        else Modifier.clearAndSetSemantics { hideFromAccessibility() })) {
        val columns = if (maxWidth >= 264.dp) 2 else 1
        Column(Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                UnarchiveIconButton(onBack, Modifier.focusRequester(backFocus).testTag("markdown-note-existing-image-back"), enabled = enabled) {
                    AppIcon(AppIcons.Back, "返回插入菜单", tint = colors.onSurface)
                }
                Text("已有图片", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            }
            LazyVerticalGrid(columns = GridCells.Fixed(columns),
                contentPadding = PaddingValues(start = 3.dp, end = 3.dp, bottom = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f), userScrollEnabled = enabled) {
                itemsIndexed(assets, key = { _, item -> item.assetId }) { index, asset ->
                    val thumb by produceState<NoteThumbnail>(NoteThumbnail.Loading, asset, readAsset) {
                        value = withContext(NoteThumbnailDispatcher) { decodeThumbnail(asset, readAsset) }
                    }
                    val label = "图片 ${index + 1}"
                    val shape = RoundedCornerShape(12.dp)
                    val ready = thumb as? NoteThumbnail.Ready
                    val interaction = remember { MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    val pending = pendingAssetId == asset.assetId
                    val highlight = pressed || pending
                    val fill = if (highlight) colors.primary.copy(alpha = if (dark) .17f else .10f) else tile
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(shape).background(fill)
                        .border(if (highlight) 2.dp else 1.dp, if (highlight) colors.primary else colors.outlineVariant, shape)
                        .testTag("markdown-note-existing-image-$index").semantics {
                            if (ready != null) contentDescription = "插入$label"
                            if (pending) stateDescription = "正在插入"
                        }
                        .clickable(interactionSource = interaction, indication = null, role = Role.Button,
                            enabled = enabled && ready != null && pendingAssetId == null) { onSelect(asset.assetId) }
                        .padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Box(Modifier.fillMaxWidth().aspectRatio(1.95f), contentAlignment = Alignment.Center) {
                                when (val result = thumb) {
                                    is NoteThumbnail.Ready -> Image(result.image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                                    NoteThumbnail.Loading -> AppIcon(AppIcons.NotePhoto, "缩略图加载中", tint = colors.onSurfaceVariant)
                                    NoteThumbnail.Unavailable -> Text("图片不可用", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                                }
                            }
                            Text(label, fontSize = 12.sp, color = colors.onSurface)
                        }
                    }
                }
            }
        }
    }
}

private val NoteThumbnailDispatcher = Dispatchers.IO.limitedParallelism(2)
private sealed interface NoteThumbnail {
    data object Loading : NoteThumbnail
    data object Unavailable : NoteThumbnail
    data class Ready(val image: ImageBitmap) : NoteThumbnail
}

private fun decodeThumbnail(asset: CardAsset, read: (CardAsset) -> ByteArray?): NoteThumbnail {
    val bytes = runCatching { read(asset) }.getOrNull() ?: return NoteThumbnail.Unavailable
    if (bytes.isEmpty() || bytes.size.toLong() != asset.byteCount || KnowledgeCard.sha256(bytes) != asset.sha256)
        return NoteThumbnail.Unavailable
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth.toLong() * bounds.outHeight > 24_000_000)
        return NoteThumbnail.Unavailable
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 512) sample *= 2
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    return bitmap?.let { NoteThumbnail.Ready(it.asImageBitmap()) } ?: NoteThumbnail.Unavailable
}
