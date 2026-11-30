package app.xt20

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import java.net.Inet4Address
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { App() } }
    }
}

/** Android may route traffic over mobile data; force it onto the camera's Wi-Fi. */
suspend fun bindWifi(ctx: Context): String? {
    val cm = ctx.getSystemService(ConnectivityManager::class.java)
    val d = CompletableDeferred<Network>()
    val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
    cm.requestNetwork(req, object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { d.complete(network) }
    })
    val n = withTimeout(8000) { d.await() }
    cm.bindProcessToNetwork(n)
    return cm.getLinkProperties(n)?.routes
        ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
}

fun save(ctx: Context, name: String, data: ByteArray) {
    val v = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, name)
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/X-T20")
    }
    val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)!!
    ctx.contentResolver.openOutputStream(uri)!!.use { it.write(data) }
}

@Composable
fun App() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences("imported", Context.MODE_PRIVATE) }
    var cam by remember { mutableStateOf<PtpIp?>(null) }
    var photos by remember { mutableStateOf(emptyList<Photo>()) }
    var sel by remember { mutableStateOf(emptySet<Int>()) }
    var done by remember { mutableStateOf(prefs.getStringSet("done", emptySet())!!.toSet()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember {
        mutableStateOf("1) On the camera enable Wi-Fi.  2) Join its network in Android settings.  3) Tap Connect.")
    }
    fun newOnes() = photos.filter { it.key !in done }.map { it.handle }.toSet()

    fun connect() { scope.launch {
        busy = true; status = "Connecting…"
        var host = "192.168.0.1"
        try {
            val list = withContext(Dispatchers.IO) {
                cam?.close(); host = bindWifi(ctx) ?: host
                status = "Connecting to $host…"
                val c = PtpIp(); c.connect(host); cam = c
                c.list().sortedByDescending { it.date }
            }
            photos = list; sel = newOnes()
            status = "${photos.size} photos on card, ${sel.size} not imported yet"
        } catch (e: Throwable) { Log.e("XT20", "connect", e); status = "Failed ($host): ${e.message ?: e}" }
        busy = false
    } }

    fun download() { scope.launch {
        busy = true
        try {
            val todo = photos.filter { it.handle in sel }
            withContext(Dispatchers.IO) {
                todo.forEachIndexed { i, p ->
                    status = "Saving ${i + 1}/${todo.size}: ${p.name}"
                    save(ctx, p.name, cam!!.full(p.handle))
                    done = done + p.key
                    prefs.edit().putStringSet("done", done).apply()
                }
            }
            sel = emptySet(); status = "Saved ${todo.size} photos to Pictures/X-T20"
        } catch (e: Throwable) { Log.e("XT20", "download", e); status = "Failed: ${e.message ?: e}" }
        busy = false
    } }

    Column(Modifier.fillMaxSize().statusBarsPadding().padding(8.dp)) {
        Text(status, Modifier.padding(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ connect() }, enabled = !busy) { Text("Connect") }
            OutlinedButton({ sel = newOnes() }, enabled = !busy && photos.isNotEmpty()) { Text("Select new") }
            Button({ download() }, enabled = !busy && sel.isNotEmpty()) { Text("Save ${sel.size}") }
        }
        cam?.let { c ->
            LazyVerticalGrid(GridCells.Fixed(3), Modifier.weight(1f)) {
                items(photos, key = { it.handle }) { p ->
                    Thumb(p, c, p.handle in sel, p.key in done) {
                        sel = if (p.handle in sel) sel - p.handle else sel + p.handle
                    }
                }
            }
        }
    }
}

@Composable
fun Thumb(p: Photo, cam: PtpIp, picked: Boolean, imported: Boolean, onTap: () -> Unit) {
    var bmp by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(p.handle) {
        bmp = withContext(Dispatchers.IO) {
            runCatching { cam.thumb(p.handle).let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.asImageBitmap() }.getOrNull()
        }
    }
    Box(Modifier.padding(2.dp).aspectRatio(1f).background(Color.LightGray).clickable(onClick = onTap)) {
        bmp?.let { Image(it, p.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (picked) Box(Modifier.fillMaxSize().background(Color(0x663366FF)))
        if (imported) Text("✓ saved", Modifier.align(Alignment.BottomStart).background(Color(0xAA000000)).padding(2.dp), color = Color.White)
    }
}
