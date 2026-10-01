package com.aurora.agent.ui.chat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.aurora.agent.data.AppGraph
import com.aurora.agent.model.Geo
import com.aurora.agent.model.GeoMap
import com.aurora.agent.session.GOOGLE_MAPS_KEY_ID
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import java.net.URLEncoder

/** Leaflet, bundled in the app so maps draw without fetching a library first. Read once. */
private object MapAssets {
    @Volatile private var js: String? = null
    @Volatile private var css: String? = null

    fun load(context: Context): Pair<String, String> {
        val j = js ?: context.assets.open("leaflet/leaflet.js").bufferedReader().use { it.readText() }.also { js = it }
        val c = css ?: context.assets.open("leaflet/leaflet.css").bufferedReader().use { it.readText() }.also { css = it }
        return j to c
    }
}

/** Opens Google Maps (the app if installed, else the website) at [url]. */
fun openGoogleMaps(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/**
 * A location tool's result as a map: you (with accuracy), places, and the route. Tapping it opens the
 * real Google Maps with the same view or directions. With a Google Maps key, the map itself is
 * Google's embedded map; otherwise it's drawn from OpenStreetMap.
 */
@Composable
fun MapCard(json: String, title: String, modifier: Modifier = Modifier) {
    val map = remember(json) { GeoMap.fromJson(json) } ?: return
    val context = LocalContext.current
    val key = remember { runCatching { AppGraph.store(context).apiKey(GOOGLE_MAPS_KEY_ID) }.getOrNull()?.takeIf { it.isNotBlank() } }
    // Built off the main thread: the first map reads the bundled Leaflet library (~160 KB).
    val html by produceState<String?>(null, json, key) {
        value = withContext(Dispatchers.Default) {
            val embed = key?.let { googleEmbedUrl(map, it) }
            if (embed != null) iframeHtml(embed) else leafletHtml(map, MapAssets.load(context))
        }
    }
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
            html?.let { MapWebView(it, Modifier.fillMaxSize()) }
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

@Composable
private fun MapWebView(html: String, modifier: Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                setBackgroundColor(0xFF0B0718.toInt())
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                // Links inside the map (attribution) never navigate the little view.
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean = request.isForMainFrame
                }
            }
        },
        update = { wv ->
            val k = html.hashCode()
            if (wv.tag != k) {
                wv.tag = k
                wv.loadDataWithBaseURL("https://map.aurora/", html, "text/html", "utf-8", null)
            }
        },
        onRelease = { wv ->
            wv.stopLoading()
            wv.destroy()
        },
    )
}

private fun modeIcon(mode: String?): String = when (mode) {
    "driving" -> "🚗 Drive"
    "cycling" -> "🚲 Cycle"
    "transit" -> "🚆 Transit"
    else -> "🚶 Walk"
}

private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

/** Google's Maps Embed API view for this card (needs the Embed API enabled for the key). */
private fun googleEmbedUrl(map: GeoMap, key: String): String? {
    val base = "https://www.google.com/maps/embed/v1/"
    val dest = map.destination
    val me = map.me
    return when {
        dest != null && me != null -> base + "directions?key=" + enc(key) + "&origin=" + me.pair() +
            "&destination=" + (dest.placeId?.let { "place_id:" + enc(it) } ?: dest.point.pair()) + "&mode=" + GeoMap.googleMode(map.mode)
        map.places.isNotEmpty() && !map.query.isNullOrBlank() && me != null ->
            base + "search?key=" + enc(key) + "&q=" + enc(map.query) + "&center=" + me.pair() + "&zoom=15"
        me != null -> base + "place?key=" + enc(key) + "&q=" + me.pair() + "&zoom=16"
        else -> null
    }
}

private fun iframeHtml(src: String): String = """
<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<style>html,body{margin:0;height:100%;background:#0b0718}iframe{border:0;width:100%;height:100%}</style></head>
<body><iframe src="$src" referrerpolicy="no-referrer-when-downgrade" loading="eager"></iframe></body></html>
""".trimIndent()

/** A dark OpenStreetMap map with you, the places and the route, fitted to show all of them. */
private fun leafletHtml(map: GeoMap, assets: Pair<String, String>): String {
    val data = map.toJson().replace("</", "<\\/")
    return """
<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<style>${assets.second}
html,body,#m{margin:0;height:100%;background:#0b0718}
.leaflet-container{background:#0b0718;font:11px sans-serif}
.leaflet-control-attribution{background:rgba(7,4,15,.6)!important;color:#8a7fa8!important;font-size:9px}
.leaflet-control-attribution a{color:#b9add6!important}
.osm .leaflet-tile-pane{filter:invert(1) hue-rotate(180deg) brightness(.85) contrast(.9)}
.me{width:22px;height:22px;position:relative}
.me span{position:absolute;inset:4px;border-radius:50%;background:#22d3ee;border:2.5px solid #fff;box-shadow:0 0 10px #22d3ee}
.me:before{content:'';position:absolute;inset:-6px;border-radius:50%;background:rgba(34,211,238,.35);animation:p 1.8s ease-out infinite}
@keyframes p{from{transform:scale(.4);opacity:1}to{transform:scale(1.4);opacity:0}}
.pin{width:24px;height:24px;border-radius:50%;background:linear-gradient(135deg,#ff3d9a,#8b5cff);color:#fff;font:bold 12px sans-serif;
display:flex;align-items:center;justify-content:center;border:2px solid #fff;box-shadow:0 2px 8px rgba(0,0,0,.6)}
.dest{width:30px;height:30px;border-radius:50% 50% 50% 0;transform:rotate(-45deg);background:linear-gradient(135deg,#ffa36b,#ff3d9a);
border:2.5px solid #fff;box-shadow:0 3px 10px rgba(0,0,0,.6)}
.dest i{display:block;width:10px;height:10px;margin:7.5px;border-radius:50%;background:#fff}
</style></head><body><div id="m"></div>
<script>${assets.first}</script>
<script>
(function(){
var d=$data, m=null, pts=[];
// The WebView gets its page before Compose gives it a size. Leaflet set up on a 0x0 box fits the
// view to nothing and never recovers, so wait for a real size, and refit whenever it changes.
function fit(){
 if(!m)return;
 m.invalidateSize(false);
 if(pts.length>1)m.fitBounds(pts,{padding:[34,34],maxZoom:17,animate:false});
 else if(pts.length)m.setView(pts[0],16,{animate:false});
 else m.setView([20,0],2,{animate:false});
}
function build(){
 m=L.map('m',{zoomControl:false,dragging:false,touchZoom:false,scrollWheelZoom:false,doubleClickZoom:false,boxZoom:false,keyboard:false,tap:false,fadeAnimation:false});
 var fails=0, osm=false;
 var carto=L.tileLayer('https://{s}.basemaps.cartocdn.com/dark_all/{z}/{x}/{y}{r}.png',{subdomains:'abcd',maxZoom:20,
  attribution:'&copy; OpenStreetMap &copy; CARTO'});
 // If the dark tiles can't load (blocked or down), fall back to OpenStreetMap's own tiles, darkened.
 carto.on('tileerror',function(){
  if(osm||++fails<3)return;
  osm=true;m.removeLayer(carto);
  document.getElementById('m').classList.add('osm');
  L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:19,attribution:'&copy; OpenStreetMap'}).addTo(m);
 });
 carto.addTo(m);
 if(d.route&&d.route.length>3){var ll=[];for(var i=0;i+1<d.route.length;i+=2)ll.push([d.route[i],d.route[i+1]]);
  L.polyline(ll,{color:'#000',weight:9,opacity:.4}).addTo(m);
  L.polyline(ll,{color:'#ff3d9a',weight:5,opacity:.95,lineCap:'round',lineJoin:'round'}).addTo(m);
  L.polyline(ll,{color:'#ffd1e6',weight:1.5,opacity:.8,dashArray:'2 10'}).addTo(m);
  pts=pts.concat(ll);}
 (d.places||[]).forEach(function(p,i){
  L.marker([p.lat,p.lng],{icon:L.divIcon({className:'',html:'<div class="pin">'+(i+1)+'</div>',iconSize:[24,24],iconAnchor:[12,12]})}).addTo(m);
  pts.push([p.lat,p.lng]);});
 if(d.dest){L.marker([d.dest.lat,d.dest.lng],{icon:L.divIcon({className:'',html:'<div class="dest"><i></i></div>',iconSize:[30,30],iconAnchor:[15,32]})}).addTo(m);
  pts.push([d.dest.lat,d.dest.lng]);}
 if(d.me){var me=[d.me.lat,d.me.lng];
  if(d.acc&&d.acc>15)L.circle(me,{radius:d.acc,color:'#22d3ee',weight:1,opacity:.6,fillColor:'#22d3ee',fillOpacity:.1}).addTo(m);
  L.marker(me,{icon:L.divIcon({className:'',html:'<div class="me"><span></span></div>',iconSize:[22,22],iconAnchor:[11,11]}),zIndexOffset:1000}).addTo(m);
  pts.push(me);}
 fit();
}
var el=document.getElementById('m'), last='';
function check(){
 var w=el.clientWidth,h=el.clientHeight;
 if(w<20||h<20){setTimeout(check,60);return;}
 var k=w+'x'+h;
 if(!m)build();else if(k!==last)fit();
 last=k;
}
window.addEventListener('resize',function(){setTimeout(check,30);});
check();
})();
</script></body></html>
"""
}
