package com.example.ui.screens

import android.annotation.SuppressLint
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.data.SniffedMedia
import com.example.data.SourceKind
import com.example.ui.components.MetaChip
import com.example.ui.theme.LocalBoltColors
import com.example.ui.theme.MonoMetricSmall
import com.example.util.Formatters

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserSnifferScreen(
    pendingTargetUrl: String?,
    sniffedMedia: List<SniffedMedia>,
    onConsumeTargetUrl: () -> Unit,
    onMediaDetected: (SniffedMedia) -> Unit,
    onClearSniffed: () -> Unit,
    onInspectMedia: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val bolt = LocalBoltColors.current
    var addressInput by remember { mutableStateOf("https://duckduckgo.com") }
    var currentPageTitle by remember { mutableStateOf("Media Sniffer") }
    var pageProgress by remember { mutableIntStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var showSniffedSheet by remember { mutableStateOf(false) }

    LaunchedEffect(pendingTargetUrl) {
        if (!pendingTargetUrl.isNullOrBlank()) {
            addressInput = pendingTargetUrl
            webViewRef?.loadUrl(pendingTargetUrl)
            onConsumeTargetUrl()
        }
    }

    fun navigateTo(input: String) {
        val trimmed = input.trim()
        val url = when {
            trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
            trimmed.contains('.') && !trimmed.contains(' ') -> "https://$trimmed"
            else -> "https://duckduckgo.com/?q=${android.net.Uri.encode(trimmed)}"
        }
        addressInput = url
        webViewRef?.loadUrl(url)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Address & Controls bar
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, bolt.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { webViewRef?.goBack() }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.cd_back), modifier = Modifier.size(20.dp))
                        }
                        IconButton(onClick = { webViewRef?.goForward() }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = "Forward", modifier = Modifier.size(20.dp))
                        }
                        OutlinedTextField(
                            value = addressInput,
                            onValueChange = { addressInput = it },
                            singleLine = true,
                            placeholder = { Text("Enter URL or search...") },
                            shape = RoundedCornerShape(12.dp),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = { navigateTo(addressInput) }),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("browser_url_input"),
                        )
                        IconButton(onClick = { webViewRef?.reload() }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.cd_refresh), modifier = Modifier.size(20.dp))
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            "YouTube" to "https://m.youtube.com",
                            "Instagram" to "https://www.instagram.com",
                            "Facebook" to "https://m.facebook.com",
                            "Reddit" to "https://www.reddit.com",
                            "Pexels Video" to "https://www.pexels.com/videos/",
                            "Archive.org" to "https://archive.org/details/movies",
                        ).forEach { (label, url) ->
                            AssistChip(
                                onClick = { navigateTo(url) },
                                label = { Text(label, style = MaterialTheme.typography.bodySmall) },
                            )
                        }
                    }
                }
            }

            if (pageProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { pageProgress / 100f },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = bolt.wifi,
                )
            }

            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = true
                        settings.loadWithOverviewMode = true
                        settings.useWideViewPort = true
                        runCatching {
                            android.webkit.CookieManager.getInstance().setAcceptCookie(true)
                            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                pageProgress = newProgress
                            }

                            override fun onReceivedTitle(view: WebView?, title: String?) {
                                if (!title.isNullOrBlank()) currentPageTitle = title
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                if (!url.isNullOrBlank()) addressInput = url
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                runCatching { android.webkit.CookieManager.getInstance().flush() }
                            }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): WebResourceResponse? {
                                val reqUrl = request?.url?.toString().orEmpty()
                                val candidateUrl = when {
                                    !reqUrl.startsWith("http") -> null
                                    Formatters.isMediaStreamUrl(reqUrl) -> reqUrl
                                    Formatters.isAnalyticsOrTrackerUrl(reqUrl) -> Formatters.extractEmbeddedMediaUrl(reqUrl)
                                    else -> null
                                }
                                if (candidateUrl != null) {
                                    val isHls = Formatters.isHlsUrl(candidateUrl)
                                    val mime = Formatters.guessMimeType(candidateUrl)
                                    onMediaDetected(
                                        SniffedMedia(
                                            url = candidateUrl,
                                            title = currentPageTitle.ifBlank { Formatters.extractHostLabel(candidateUrl) },
                                            mimeType = mime,
                                            sourceKind = if (isHls) SourceKind.HLS_STREAM else SourceKind.DIRECT,
                                            pageUrl = addressInput,
                                        )
                                    )
                                }
                                return super.shouldInterceptRequest(view, request)
                            }
                        }
                        loadUrl(pendingTargetUrl ?: addressInput)
                        webViewRef = this
                    }
                },
            )
        }

        // Sniffer Floating Button with Live Detected Count
        FloatingActionButton(
            onClick = { showSniffedSheet = true },
            containerColor = if (sniffedMedia.isNotEmpty()) bolt.cellular else MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = if (sniffedMedia.isNotEmpty()) MaterialTheme.colorScheme.onSecondary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 92.dp)
                .testTag("sniffed_streams_fab"),
        ) {
            BadgedBox(
                badge = {
                    if (sniffedMedia.isNotEmpty()) {
                        Badge(containerColor = bolt.wifi, contentColor = MaterialTheme.colorScheme.onPrimary) {
                            Text("${sniffedMedia.size}")
                        }
                    }
                },
            ) {
                Icon(Icons.Rounded.Radar, contentDescription = "Detected streams")
            }
        }
    }

    if (showSniffedSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSniffedSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text("Detected Media Streams", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            text = "Play a video on the page to capture hidden streams",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (sniffedMedia.isNotEmpty()) {
                        TextButton(onClick = onClearSniffed) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Clear")
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (sniffedMedia.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "No streams intercepted yet. Navigate to any video or social page and press play — BoltFetch will automatically list every .mp4, .m3u8, .webm, .mp3, and .m4a stream here.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.height(340.dp),
                    ) {
                        items(sniffedMedia, key = { it.url }) { media ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, bolt.border),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            MetaChip(
                                                if (media.sourceKind == SourceKind.HLS_STREAM) "HLS" else "MEDIA",
                                                accent = bolt.wifi,
                                                container = bolt.wifiContainer,
                                            )
                                            MetaChip(Formatters.extractHostLabel(media.url))
                                        }
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            text = media.title,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = media.url,
                                            style = MonoMetricSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Button(
                                        onClick = {
                                            showSniffedSheet = false
                                            onInspectMedia(media.url)
                                        },
                                        modifier = Modifier.height(48.dp),
                                        shape = RoundedCornerShape(12.dp),
                                    ) {
                                        Icon(Icons.Rounded.Download, contentDescription = "Download stream", modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
