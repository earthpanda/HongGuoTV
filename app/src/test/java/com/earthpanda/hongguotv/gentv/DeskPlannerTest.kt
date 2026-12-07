package com.earthpanda.hongguotv.gentv

import com.earthpanda.hongguotv.data.ContinueWatchingEntry
import com.earthpanda.hongguotv.model.PlaybackProgress
import com.earthpanda.hongguotv.model.SeriesSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeskPlannerTest {
    private fun series(id: Int, rank: Int? = null, episodes: Int = 80) =
        SeriesSummary("$id", "剧$id", "https://img/$id.jpg", episodes, rank, "${1000 - id}万热度")

    private fun board(from: Int, size: Int = 8) = (0 until size).map { series(from + it, rank = it + 1) }

    private fun watching(id: Int, episode: Int, fraction: Float) =
        ContinueWatchingEntry(series(id), episode, PlaybackProgress((fraction * 1000).toLong(), 1000))

    private val noHistory = DeskInputs(emptyList(), board(100), board(200), board(300), board(400))

    @Test fun resumeLeadsWhenTheViewerIsMidSeries() {
        val inputs = noHistory.copy(history = listOf(watching(7, episode = 12, fraction = 0.5f), watching(8, 3, 0f)))
        val layout = DeskPlanner.grid(inputs, hour = 20)!!
        val lead = layout.tiles.first()
        assertEquals("resume:7", lead.actionId)
        assertEquals("接着看 · 第 12 集 / 共 80 集", lead.subtitle)
        assertEquals(11.5f / 80f, lead.progress!!, 1e-4f)
        assertTrue(layout.personal)
        assertEquals("今晚追什么", layout.title)
        // GenTV's image queue drops overflow while a neighbouring tile decodes: six covers at most.
        assertTrue(layout.tiles.count { it.art != null } <= DeskPlanner.GRID_IMAGES)
        // Second history entry becomes the 接着看 list.
        assertEquals(listOf("接着看"), layout.tiles.filter { it.actionId == "resume:8" }.map { it.group })
    }

    @Test fun hotNumberOneLeadsWithoutHistoryAndNothingRepeats() {
        val layout = DeskPlanner.grid(noHistory, hour = 9)!!
        assertEquals("series:100", layout.tiles[0].actionId)
        assertEquals("热播榜 NO.1 · 900万热度", layout.tiles[0].subtitle)
        assertEquals("shuffle", layout.tiles[1].actionId)
        assertTrue(layout.tiles[2].art is DeskArt.Feature)
        assertEquals(9, layout.tiles.size)
        assertEquals(listOf("真人剧热播", "真人剧热播", "真人剧热播", "热播榜", "热播榜", "热播榜"), layout.tiles.drop(3).map { it.group })
        assertEquals(DeskPlanner.GRID_IMAGES, layout.tiles.count { it.art != null })
        // The feature card is another board's own NO.1.
        assertEquals("漫剧热播 NO.1", (layout.tiles[2].art as DeskArt.Feature).label)
        assertEquals(layout.tiles.size, layout.tiles.map { it.id }.toSet().size)
        // Only the chart may repeat the lead (hot NO.1); cards and covered lists never repeat.
        val nonChart = layout.tiles.filter { it.group != "热播榜" }
        assertEquals(nonChart.size, nonChart.map { it.actionId }.toSet().size)
        // The shuffle fan never repeats a cover shown elsewhere on the desk.
        val fan = (layout.tiles[1].art as DeskArt.Shuffle).covers
        val elsewhere = layout.tiles.map { it.actionId.substringAfter(':') }.map { "https://img/$it.jpg" }
        assertTrue(fan.none { it in elsewhere })
        assertEquals(false, layout.personal)
    }

    @Test fun everyListStartsAtNumberOne() {
        val layout = DeskPlanner.grid(noHistory, hour = 9)!!
        val chart = layout.tiles.filter { it.group == "热播榜" }
        assertTrue(chart.all { it.art == null })
        assertEquals(listOf("NO.1 · 900万热度", "NO.2 · 899万热度", "NO.3 · 898万热度"), chart.map { it.subtitle })
        val genreRanks = layout.tiles.filter { it.id.startsWith("genre-") }.map { (it.art as DeskArt.Ranked).rank }
        assertEquals(listOf(1, 2, 3), genreRanks)
    }

    @Test fun nothingToShowWithoutHistoryOrNetwork() {
        assertNull(DeskPlanner.grid(DeskInputs(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()), 12))
        assertNull(DeskPlanner.row(DeskInputs(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()), 12))
    }

    @Test fun rowFallbackStaysWithinSix() {
        val layout = DeskPlanner.row(noHistory.copy(history = listOf(watching(7, 1, 0.2f))), 15)!!
        assertEquals("media_row", layout.template)
        assertEquals(DeskPlanner.ROW_LIMIT, layout.tiles.size)
        assertEquals("resume:7", layout.tiles[0].actionId)
        assertEquals(listOf(1, 2, 3, 4), layout.tiles.mapNotNull { (it.art as? DeskArt.Poster)?.rank })
    }

    @Test fun actionIdsRoundTrip() {
        assertEquals(DeskAction.Resume("42"), DeskAction.parse(DeskAction.resume("42")))
        assertEquals(DeskAction.Series("42"), DeskAction.parse(DeskAction.series("42")))
        assertEquals(DeskAction.Shuffle, DeskAction.parse("recommend"))
        assertEquals(DeskAction.ShortDrama, DeskAction.parse("short-drama"))
        assertNull(DeskAction.parse("resume:../../x"))
        assertNull(DeskAction.parse("series:"))
        assertNull(DeskAction.parse(null))
    }

    @Test fun titlesLoseControlAndBidiCharacters() {
        assertEquals("红果 第二季", DeskPlanner.clean("‮红果\n 第二季‏"))
        assertEquals(40, DeskPlanner.clean("长".repeat(60)).length)
    }

    @Test fun greetingFollowsTheClock() {
        assertEquals("早安，先追一集", DeskPlanner.greeting(7))
        assertEquals("夜深了，再看一集", DeskPlanner.greeting(1))
    }

    @Test fun genreListAvoidsBoardsThatRepeatTheHotChart() {
        // The real board's top three are also the hot chart's, so another board takes the list.
        val hot = board(100)
        val real = hot.take(3) + board(200).drop(3)
        val layout = DeskPlanner.grid(noHistory.copy(hot = hot, real = real), 20)!!
        val genre = layout.tiles.filter { it.id.startsWith("genre-") }
        assertEquals(setOf("漫剧热播"), genre.map { it.group }.toSet())
        assertEquals(listOf(1, 2, 3), genre.map { (it.art as DeskArt.Ranked).rank })
        // Real's NO.1 is on the chart already, so the feature card is AI's NO.1.
        assertEquals("AI剧热播 NO.1", (layout.tiles[2].art as DeskArt.Feature).label)
    }

    @Test fun listTitlesKeepTheNameAndSeason() {
        assertEquals("废土黑作坊 第三季", DeskPlanner.shortTitle("废土黑作坊：从造一级弹开始第三季"))
        assertEquals("灵葫仙缘", DeskPlanner.shortTitle("灵葫仙缘：凡夫问道"))
        assertEquals("贴地武夫 第一季", DeskPlanner.shortTitle("贴地武夫，谁教他练剑起飞的！第一季"))
        assertEquals("烛九阴第十季", DeskPlanner.shortTitle("烛九阴第十季"))
        assertEquals("初见玫瑰", DeskPlanner.shortTitle("初见玫瑰"))
    }
}
