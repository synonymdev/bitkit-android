package to.bitkit.ui.screens.shop.pubkyMarket

import android.annotation.SuppressLint
import android.content.Intent
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.viewinterop.AndroidView
import to.bitkit.R
import to.bitkit.ext.configureForBasicWebContent
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.utils.Logger

private const val TAG = "PubkyMarketScreen"

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun PubkyMarketScreen(
    categoryId: String?,
    onBack: () -> Unit,
    onClose: () -> Unit,
    onAppLink: (String) -> Unit,
) {
    val context = LocalContext.current
    var isLoading by remember { mutableStateOf(true) }
    var webView: WebView? by remember { mutableStateOf(null) }

    val webViewClient = remember {
        PubkyMarketWebViewClient(
            onLoadingStateChanged = { isLoading = it },
            onError = onClose,
            onOpenExternal = { uri ->
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                    .onFailure { Logger.warn("Failed to open '$uri' outside the Market", it, context = TAG) }
            },
            onAppLink = onAppLink,
        )
    }

    ScreenColumn {
        AppTopBar(
            titleText = stringResource(R.string.other__shop__market__nav_title),
            onBackClick = onBack,
            actions = { DrawerNavIcon() },
        )

        Box(modifier = Modifier.weight(1f)) {
            AndroidView(
                factory = {
                    WebView(it).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        webView = this
                        this.webViewClient = webViewClient
                        configureForBasicWebContent()
                        loadUrl(pubkyMarketUrl(categoryId))
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("PubkyMarketWebView")
            )

            if (isLoading) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }
        }

        BackHandler {
            val view = webView
            if (view?.canGoBack() == true) view.goBack() else onBack()
        }
    }
}

@Preview
@Composable
private fun Preview() {
    AppThemeSurface {
        PubkyMarketScreen(
            categoryId = null,
            onBack = {},
            onClose = {},
            onAppLink = {},
        )
    }
}
