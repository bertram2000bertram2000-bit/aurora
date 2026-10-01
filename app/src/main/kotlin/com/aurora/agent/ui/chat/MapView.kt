package com.aurora.agent.ui.chat

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.agent.model.Geo
import com.aurora.agent.model.GeoMap
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import java.net.URLEncoder

/** Opens Google Maps (the app if installed, else the website) at [url]. */
fun openGoogleMaps(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/**
 * A location tool's result as a map: you (with accuracy), places, and the route. Tapping it opens the
 * real Google Maps with the same view or directions. The picture is drawn natively from
 * OpenStreetMap/CARTO tiles (see [MapRenderer]).
 */
@Composable
fun MapCard(json: String, title: String, modifier: Modifier = Modifier) {
    val map = remember(json) { GeoMap.fromJson(json) } ?: return
    val context = LocalContext.current
    val url = remember(json) { map.googleMapsUrl() }
    val noRipple = remember { MutableInteractionSource() }

    Column(
        modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(20.dp), tint = 0.55f, glow = Aurora.Cyan),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(230.dp)
                .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)),
        ) {
            MapPicture(map, json)
            // The map is a picture in the chat: one tap opens Google Maps, and scrolling the chat never pans it.
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(interactionSource = noRipple, indication = null) { openGoogleMaps(context, url) },
            )
            Row(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(50))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Google Maps ↗", style = MaterialTheme.typography.labelSmall, color = Color.White)
            }
        }

        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val dest = map.destination
            when {
                dest != null -> {
                    Text(dest.name, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val parts = listOfNotNull(
                        modeIcon(map.mode),
                        map.distanceM?.let { Geo.formatDistance(it.toDouble()) },
                        map.durationS?.let { Geo.formatDuration(it) },
                    )
                    Text(parts.joinToString("  ·  "), style = MaterialTheme.typography.bodyMedium, color = Aurora.Cyan)
                }
                map.places.isNotEmpty() -> {
                    Text(title, style = MaterialTheme.typography.labelMedium, color = Aurora.InkDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    map.places.take(5).forEachIndexed { i, p ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    openGoogleMaps(
                                        context,
                                        "https://www.google.com/maps/search/?api=1&query=" + p.point.pair() +
                                            (p.placeId?.let { "&query_place_id=" + URLEncoder.encode(it, "UTF-8") } ?: ""),
                                    )
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(22.dp).clip(CircleShape).background(Aurora.Magenta), contentAlignment = Alignment.Center) {
                                Text("${i + 1}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(p.name, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                p.detail?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                            map.me?.let { me ->
                                Spacer(Modifier.width(8.dp))
                                Text(Geo.formatDistance(Geo.distanceM(me, p.point)), style = MaterialTheme.typography.labelMedium, color = Aurora.Cyan)
                            }
                        }
                    }
                    if (map.places.size > 5) {
                        Text("+${map.places.size - 5} more on the map", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
                    }
                }
                else -> {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    map.accuracyM?.let { Text("Accurate to about $it m", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint) }
                }
            }
        }
    }
}

private fun modeIcon(mode: String?): String = when (mode) {
    "driving" -> "🚗 Drive"
    "cycling" -> "🚲 Cycle"
    "transit" -> "🚆 Transit"
    else -> "🚶 Walk"
}

/**
 * The map as a picture drawn natively (tiles, route, pins), sized to the card. No WebView, so it
 * can't come out blank; while it loads, a spinner shows on the card's dark background.
 */
@Composable
private fun MapPicture(map: GeoMap, json: String) {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFF0B0718)), contentAlignment = Alignment.Center) {
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val picture by produceState<ImageBitmap?>(null, json, w, h) {
            value = if (w <= 0 || h <= 0) null else runCatching {
                MapRenderer.render(map, w, h, density, context.cacheDir).asImageBitmap()
            }.getOrNull()
        }
        val p = picture
        if (p != null) {
            Image(p, contentDescription = "Map", contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxSize())
        } else {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Aurora.Cyan)
        }
    }
}
