package to.bitkit.models

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import to.bitkit.R

/**
 * Top-level Pubky Market categories listed in the Shop's Market tab.
 *
 * @property titleRes The string resource of the category display name.
 * @property id The Market taxonomy id, or `null` for all categories.
 * @property iconRes The category icon.
 */
enum class PubkyMarketCategory(
    @StringRes val titleRes: Int,
    val id: String?,
    @DrawableRes val iconRes: Int,
) {
    ALL(R.string.other__shop__market__all, null, R.drawable.ic_stack),
    FASHION(R.string.other__shop__market__fashion, "fashion", R.drawable.ic_pedestrian),
    ELECTRONICS(R.string.other__shop__market__electronics, "electronics", R.drawable.ic_monitor),
    HOME(R.string.other__shop__market__home, "home", R.drawable.ic_house),
    ART(R.string.other__shop__market__art, "art", R.drawable.ic_image_square),
    COLLECTIBLES(R.string.other__shop__market__collectibles, "collectibles", R.drawable.ic_medal),
    BOOKS_MEDIA(R.string.other__shop__market__books_media, "books-media", R.drawable.ic_book_open),
    MUSIC(R.string.other__shop__market__music, "music", R.drawable.ic_music_notes_simple),
    SPORTS(R.string.other__shop__market__sports, "sports", R.drawable.ic_barbell),
    BEAUTY(R.string.other__shop__market__beauty, "beauty", R.drawable.ic_eye_closed),
    TOYS_GAMES(R.string.other__shop__market__toys_games, "toys-games", R.drawable.ic_game_controller),
    JEWELRY_WATCHES(R.string.other__shop__market__jewelry_watches, "jewelry-watches", R.drawable.ic_diamond),
    OTHER(R.string.other__shop__market__other, "other", R.drawable.ic_package),
}
