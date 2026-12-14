package app.tubehaus.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The dates of a channel page standing in for its RSS feed, in the app's languages (#512). */
class FeedAgeTest {
    private val day = 86400L

    @Test fun englishAndKorean() {
        assertEquals(3 * 3600L, feedAge("3 hours ago", "en"))
        assertEquals(21 * day, feedAge("3 wk ago", "en"))
        assertEquals(14 * day, feedAge("Streamed 2 weeks ago", "en"))
        assertEquals(3 * day, feedAge("3일 전", "ko"))
        assertEquals(18 * 3600L, feedAge("스트리밍 시간: 18시간 전", "ko"))
        assertEquals(3 * day, feedAge("최초 공개: 3일 전", "ko"))
    }

    @Test fun languagesReadFromTheirOwnPage() {
        assertEquals(3 * day, feedAge("vor 3 Tagen", "de"))
        assertEquals(3 * day, feedAge("vor\u00a03\u00a0Tagen", "de"))
        assertEquals(3 * day, feedAge("il y a 3 jours", "fr"))
        assertEquals(3 * day, feedAge("hace 3 días", "es"))
        assertEquals(3 * day, feedAge("há 3 dias", "pt"))
        assertEquals(3 * day, feedAge("3 日前", "ja"))
        assertEquals(60 * day, feedAge("2 か月前", "ja"))
        assertEquals(3 * day, feedAge("3天前", "zh-CN"))
        assertEquals(60 * day, feedAge("2个月前", "zh-CN"))
        assertEquals(3 * day, feedAge("3 天前", "zh-TW"))
        assertEquals(3 * day, feedAge("3 дня назад", "ru"))
        assertEquals(2 * 3600L, feedAge("2 години тому", "uk"))
        assertEquals(60 * day, feedAge("2 ay önce", "tr"))
    }

    /** "min" of "minggu" (week) is no minute */
    @Test fun indonesianWeeks() = assertEquals(21 * day, feedAge("3 minggu yang lalu", "id"))

    /** no date rather than a wrong one: the feed asks for these pages in English too */
    @Test fun languagesThatCannotBeRead() {
        assertNull(feedAge("قبل 3 أيام", "ar"))
        assertNull(feedAge("قبل يومين", "ar"))
        assertNull(feedAge("3 ngày trước", "vi"))
        assertNull(feedAge("3 dni temu", "pl"))
        assertNull(feedAge("3 दिन पहले", "hi"))
        assertNull(feedAge("3 দিন আগে", "bn"))
        assertNull(feedAge("3 giorni fa", "it"))
        // some of Italian's units look like another language's: all or none of them
        assertNull(feedAge("2 mesi fa", "it"))
    }

    @Test fun aPlannedPremiereHasNoAge() {
        assertNull(feedAge("Premieres 12/20/26, 6:00 PM", "en"))
        assertNull(feedAge("12月20日 15:00 に公開予定", "ja"))
        assertNull(feedAge("Première le 20/12/2026 15h00", "fr"))
    }
}
