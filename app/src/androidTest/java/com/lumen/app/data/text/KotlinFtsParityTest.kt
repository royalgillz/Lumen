package com.lumen.app.data.text

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lumen.app.data.db.FtsQuerySanitizer
import com.lumen.app.data.repository.SearchRanking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.text.Normalizer

/** The cases of SearchTextParityTest against the SQLite and the regex engine of the
 *  device. Run it once on API 26, whose unicode61 is the oldest. */
@RunWith(AndroidJUnit4::class)
class KotlinFtsParityTest {

    private val db = SQLiteDatabase.create(null).apply {
        execSQL("CREATE VIRTUAL TABLE t USING FTS4(x TEXT NOT NULL, tokenize=unicode61)")
    }

    @After
    fun close() = db.close()

    private fun ftsHits(text: String, query: String): Int {
        db.execSQL("DELETE FROM t")
        db.execSQL("INSERT INTO t VALUES (?)", arrayOf(TextNormalizer.indexText(text)))
        return db.rawQuery("SELECT matchinfo(t, 'pcnalx') FROM t WHERE t MATCH ?", arrayOf(FtsQuerySanitizer.sanitize(query)))
            .use { if (it.moveToFirst()) SearchRanking.parse(it.getBlob(0))!!.totalHits else 0 }
    }

    /** Text to the queries that must find it. */
    private val hits = listOf(
        "本合同由甲方签订" to listOf("合同"),
        "民法典" to listOf("法"),
        "การประชุมคณะกรรมการ" to listOf("ประชุม"),
        "用A4纸打印" to listOf("A4纸", "a4"),
        "भारत का कानून" to listOf("भारत", "कानून"),
        "اللُّغَةُ العَرَبِيَّةُ" to listOf("العربية"),
        "می\u200Cخواهم" to listOf("خواهم", "میخواهم"),
        "freedom—justice for all" to listOf("justice", "\"justice for all\""),
        "the 2019–2024 plan" to listOf("2024", "2019-2024"),
        "non-GAAP income" to listOf("GAAP", "nongaap", "\"non-gaap income\""),
        "Smith,John" to listOf("john", "Smith,John", "smith john"),
        "l’école" to listOf("ecole", "l'école"),
        "no. 12-3456" to listOf("123456", "12-3456", "3456"),
        "file AB/123" to listOf("AB/123", "AB 123"),
        "infor\u2010\nmation" to listOf("information"),
        "infor\u00ADmation" to listOf("information"),
        "infor\u00AD\nmation" to listOf("information"),
        "Việt Nam, Đường" to listOf("viet", "Việt", "duong"),
        "alpha\u0000beta gamma" to listOf("gamma"),
        "ο ΛΟΓΟΣ του" to listOf("λόγος"),
        "a C++ guide to R&D" to listOf("C++", "C++ guide", "\"C++ guide\"", "R&D"),
        "price list" to listOf("price “$”—“$”", "price \"$ $\""),
        "한국어 계약서" to listOf("계약서", "한국어"),
        "ガイドブック" to listOf("ガイド", "ブック"),
        "ဦးစီး" to listOf("ဦး"),
        "தொழிலாளர்" to listOf("தொழிலாளர்"),
        "কোম্পানি" to listOf("কোম্পানি"),
        "കൊച്ചി" to listOf("കൊച്ചി"),
        "කොළඹ" to listOf("කොළඹ"),
    )

    private val noHits = listOf(
        "がき" to "かき",
        "か\u3099き" to "かき",
        "रतन भ" to "भारत",
        "ह न द" to "हिन्दी",
        "二二四" to "二〇二四",
        "non-GAAP income" to "\"gaap income\"",
        "well-\nknown" to "known",
        "cat and dog" to "C++",
        "rat dug" to "R&D",
    )

    /** [text] with every character in one piece, and with its accents and signs apart. */
    private fun spellings(text: String) =
        listOf(Normalizer.Form.NFC, Normalizer.Form.NFD).map { Normalizer.normalize(text, it) }

    // @spec SEARCH-MATCH-006, SEARCH-NORM-001, SEARCH-NORM-004, SEARCH-NORM-005, SEARCH-NORM-006, SEARCH-NORM-007
    @Test
    fun indexAndMatcher_findTheSameWords() {
        for ((written, queries) in hits) for (typed in queries) for (text in spellings(written)) for (query in spellings(typed)) {
            val spans = NormalizedMatcher.findMatches(text, query)
            assertTrue("index: $query in $text", ftsHits(text, query) > 0)
            assertTrue("matcher: $query in $text", NormalizedMatcher.matchesAllPhrases(text, query))
            assertEquals("count: $query in $text", ftsHits(text, query), spans.size)
        }
        for ((text, query) in noHits) {
            assertEquals("index: $query in $text", 0, ftsHits(text, query))
            assertTrue("matcher: $query in $text", !NormalizedMatcher.matchesAllPhrases(text, query))
        }
    }
}
