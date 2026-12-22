package to.bitkit.ui.screens.shop.shopDiscover

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.WebView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.env.Env
import to.bitkit.ext.configureForBasicWebContent
import to.bitkit.models.BitrefillCategory
import to.bitkit.models.PubkyMarketCategory
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.SuggestionCard
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.PinnedTabsScaffold
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.screens.wallets.activity.components.CustomTabRowWithSpacing
import to.bitkit.ui.screens.wallets.activity.components.TabItem
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.theme.Shapes

private enum class ShopDiscoverTab(@StringRes private val titleRes: Int) : TabItem {
    Overview(R.string.other__shop__discover__tabs__overview),
    GiftCards(R.string.other__shop__discover__tabs__gift_cards),
    Market(R.string.other__shop__discover__tabs__market),
    Map(R.string.other__shop__discover__tabs__map);

    override val uiText @Composable get() = stringResource(titleRes)
}

/** Bitrefill page of the Services card; Bitrefill has no subscriptions page, streaming is the closest. */
private const val SERVICES_PAGE = "buy/streaming"

private const val PHONE_COLUMNS = 2
private const val WIDE_COLUMNS = 3
private val WIDE_LAYOUT_MIN_WIDTH = 600.dp
private val SHOP_CARD_MIN_SIZE = 160.dp
private const val MAX_CARD_ASPECT_RATIO = 2f
private val CARD_SPACING = 16.dp

@Composable
fun ShopDiscoverScreen(
    onBack: () -> Unit,
    navigateWebView: (String, String) -> Unit, // Page, Title
    navigateMarket: (String?) -> Unit, // Category id, null for all
    modifier: Modifier = Modifier,
) {
    val tabs = remember { ShopDiscoverTab.entries.toImmutableList() }
    val pagerState = rememberPagerState(pageCount = { tabs.size })
    val scope = rememberCoroutineScope()

    ScreenColumn(modifier = modifier) {
        PinnedTabsScaffold(
            header = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    AppTopBar(
                        titleText = stringResource(R.string.other__shop__discover__nav_title),
                        onBackClick = onBack,
                        actions = { DrawerNavIcon() },
                    )

                    CustomTabRowWithSpacing(
                        tabs = tabs,
                        currentTabIndex = pagerState.currentPage,
                        onTabChange = { scope.launch { pagerState.animateScrollToPage(tabs.indexOf(it)) } },
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                }
            }
        ) { topPadding ->
            val contentPadding = PaddingValues(top = topPadding, bottom = 42.dp)
            HorizontalPager(state = pagerState) { page ->
                when (tabs[page]) {
                    ShopDiscoverTab.Overview -> OverviewTabContent(
                        navigateWebView = navigateWebView,
                        navigateMarket = navigateMarket,
                        contentPadding = contentPadding,
                    )

                    ShopDiscoverTab.GiftCards -> GiftCardsTabContent(
                        navigateWebView = navigateWebView,
                        contentPadding = contentPadding,
                    )

                    ShopDiscoverTab.Market -> MarketTabContent(
                        navigateMarket = navigateMarket,
                        contentPadding = contentPadding,
                    )

                    ShopDiscoverTab.Map -> MapTabContent(topPadding = topPadding)
                }
            }
        }
    }
}

@Composable
private fun OverviewTabContent(
    navigateWebView: (String, String) -> Unit,
    navigateMarket: (String?) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    val cards = ShopOverviewCard.entries
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isWide = maxWidth >= WIDE_LAYOUT_MIN_WIDTH
        val columns = if (isWide) WIDE_COLUMNS else PHONE_COLUMNS
        // Wide screens stretch the cards to fill the width and, down to a minimum card size, the height.
        val cardAspectRatio = if (isWide) {
            val rows = (cards.size + columns - 1) / columns
            val cardWidth = (maxWidth - CARD_SPACING * (columns + 1)) / columns
            val cardHeight = (
                maxHeight - contentPadding.calculateTopPadding() -
                    contentPadding.calculateBottomPadding() - CARD_SPACING * (rows + 1)
                ) / rows
            (cardWidth / cardHeight.coerceAtLeast(SHOP_CARD_MIN_SIZE)).coerceIn(1f, MAX_CARD_ASPECT_RATIO)
        } else {
            1f
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            horizontalArrangement = Arrangement.spacedBy(CARD_SPACING),
            verticalArrangement = Arrangement.spacedBy(CARD_SPACING),
            contentPadding = contentPadding,
            modifier = Modifier.padding(horizontal = CARD_SPACING)
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) { VerticalSpacer(0.dp) }
            items(items = cards, key = { it.name }) { card ->
                val title = stringResource(card.titleRes)
                ShopCard(
                    gradientColor = card.gradientColor,
                    title = title,
                    description = stringResource(card.descriptionRes),
                    icon = card.icon,
                    onClick = {
                        val page = card.page
                        if (page == null) navigateMarket(null) else navigateWebView(page, title)
                    },
                    aspectRatio = cardAspectRatio,
                    modifier = Modifier.testTag(card.testTag)
                )
            }
            item(span = { GridItemSpan(maxLineSpan) }) { VerticalSpacer(0.dp) }
        }
    }
}

/** A card on the Shop overview: a Bitrefill page, or Pubky Market when [page] is null. */
private enum class ShopOverviewCard(
    @StringRes val titleRes: Int,
    @StringRes val descriptionRes: Int,
    @DrawableRes val icon: Int,
    val gradientColor: Color,
    val page: String?,
    val testTag: String,
) {
    GiftCards(
        R.string.other__shop__discover__gift_cards__title,
        R.string.other__shop__discover__gift_cards__description,
        R.drawable.gift,
        Colors.Green24,
        "gift-cards",
        "ShopCard-giftcards",
    ),
    Esims(
        R.string.other__shop__discover__esims__title,
        R.string.other__shop__discover__esims__description,
        R.drawable.globe,
        Colors.Yellow24,
        "esims",
        "ShopCard-esims",
    ),
    Refill(
        R.string.other__shop__discover__refill__title,
        R.string.other__shop__discover__refill__description,
        R.drawable.phone,
        Colors.Purple24,
        "refill",
        "ShopCard-refill",
    ),
    Travel(
        R.string.other__shop__discover__travel__title,
        R.string.other__shop__discover__travel__description,
        R.drawable.rocket_2,
        Colors.Red24,
        "buy/travel",
        "ShopCard-travel",
    ),
    Services(
        R.string.other__shop__discover__services__title,
        R.string.other__shop__discover__services__description,
        R.drawable.subscription_clock,
        Colors.Blue24,
        SERVICES_PAGE,
        "ShopCard-services",
    ),
    Market(
        R.string.other__shop__discover__market__title,
        R.string.other__shop__discover__market__description,
        R.drawable.shopping_bag,
        Colors.PubkyGreen24,
        null,
        "ShopMarketCard",
    ),
}

@Composable
private fun ShopCard(
    gradientColor: Color,
    title: String,
    description: String,
    @DrawableRes icon: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    aspectRatio: Float = 1f,
) {
    SuggestionCard(
        gradientColor = gradientColor,
        title = title,
        description = description,
        icon = icon,
        captionColor = Colors.Gray1,
        disableGlow = true,
        aspectRatio = aspectRatio,
        onClick = onClick,
        modifier = modifier
    )
}

@Composable
private fun GiftCardsTabContent(
    navigateWebView: (String, String) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    val categories = remember { BitrefillCategory.entries.toImmutableList() }
    LazyColumn(
        contentPadding = contentPadding,
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        item { VerticalSpacer(16.dp) }
        items(items = categories, key = { it.name }) { item ->
            val title = stringResource(item.titleRes)
            ShopListRow(
                title = title,
                icon = rememberVectorPainter(item.icon),
                onClick = { navigateWebView(item.route, title) },
            )
        }
    }
}

@Composable
private fun MarketTabContent(
    navigateMarket: (String?) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    val categories = remember { PubkyMarketCategory.entries.toImmutableList() }
    LazyColumn(
        contentPadding = contentPadding,
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        item { VerticalSpacer(16.dp) }
        items(items = categories, key = { it.name }) { item ->
            ShopListRow(
                title = stringResource(item.titleRes),
                icon = painterResource(item.iconRes),
                onClick = { navigateMarket(item.id) },
                modifier = Modifier.testTag("MarketCategory-${item.id ?: "all"}")
            )
        }
    }
}

@Composable
private fun ShopListRow(
    title: String,
    icon: Painter,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clickableAlpha(onClick = onClick)
                .padding(top = 8.5.dp, bottom = 10.5.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    painter = icon,
                    contentDescription = null,
                    tint = Colors.White,
                    modifier = Modifier.size(16.dp)
                )
            }
            BodyM(
                text = title,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp)
            )
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = Colors.White64,
                modifier = Modifier.size(24.dp)
            )
        }
        HorizontalDivider()
    }
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
private fun MapTabContent(
    modifier: Modifier = Modifier,
    topPadding: Dp = 0.dp,
) {
    var isLoading by remember { mutableStateOf(true) }

    val webViewClient = remember {
        MapWebViewClient(
            onLoadingStateChanged = { loading -> isLoading = loading }
        )
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .padding(start = 16.dp, end = 16.dp, top = topPadding + 16.dp)
            .clip(Shapes.medium)
    ) {
        AndroidView(
            factory = { context ->
                WebView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )

                    this.webViewClient = webViewClient
                    configureForBasicWebContent()
                    // Keep the parent HorizontalPager from intercepting horizontal pans while the user is
                    // interacting with the map. Outside the WebView bounds the pager still swipes normally.
                    setOnTouchListener { view, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN,
                            MotionEvent.ACTION_MOVE,
                            -> view.parent?.requestDisallowInterceptTouchEvent(true)

                            MotionEvent.ACTION_UP,
                            MotionEvent.ACTION_CANCEL,
                            -> view.parent?.requestDisallowInterceptTouchEvent(false)
                        }
                        false
                    }
                    loadUrl(Env.BTC_MAP_URL)
                }
            },
            modifier = Modifier.fillMaxWidth()
        )

        if (isLoading) {
            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
        }
    }
}

@Preview
@Composable
private fun Preview() {
    AppThemeSurface {
        ShopDiscoverScreen(onBack = {}, navigateWebView = { _, _ -> }, navigateMarket = {})
    }
}
