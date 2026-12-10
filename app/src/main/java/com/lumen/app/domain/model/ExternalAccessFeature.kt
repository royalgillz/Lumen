package com.lumen.app.domain.model

/**
 * Switch for keeping PDFs that other apps hand to Lumen: search and "Recently opened" cover
 * them for 7 days after their last opening. Of the access offers only keeping the single file
 * is presented; adding its folder and the Lumen-pdfs flow are built but not shown.
 */
// @spec LIB-EXT-021
object ExternalAccessFeature {
    const val OFFERS_ENABLED = true
}
