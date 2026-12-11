package com.lumen.app.domain.model

/**
 * Switch for keeping PDFs that other apps hand to Lumen: search and "Recently opened" cover
 * them for 7 days after their last opening, or for good once the user saves them. Of the access
 * offers only keeping the single file is presented; adding its folder is built but not shown.
 */
// @spec LIB-EXT-021
object ExternalAccessFeature {
    const val OFFERS_ENABLED = true
}
