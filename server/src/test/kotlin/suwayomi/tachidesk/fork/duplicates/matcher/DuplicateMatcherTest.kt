package suwayomi.tachidesk.fork.duplicates.matcher

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

class DuplicateMatcherTest {
    private var nextId = 1

    private fun p(
        source: Long,
        title: String,
        author: String? = null,
        artist: String? = null,
        description: String? = null,
        url: String? = null,
        last: Float? = null,
        cover: Long? = null,
        trackers: Set<String> = emptySet(),
    ) = MatchProfile(
        id = nextId++,
        sourceId = source,
        title = title,
        author = author,
        artist = artist,
        description = description,
        url = url,
        chapterCount = if (last == null) 0 else last.toInt(),
        firstChapter = if (last == null) null else 1f,
        lastChapter = last,
        coverHash = cover,
        trackerKeys = trackers,
    )

    private fun score(
        a: MatchProfile,
        b: MatchProfile,
    ) = DuplicateMatcher(listOf(a, b)).score(a.id, b.id)

    private val coverA = 0x5A3C_96E1_0F2B_7DC4L
    private val coverB = 0x1234_5678_9ABC_DEF0L

    @Test
    fun `same title author cover and chapter count is a strong match`() {
        val a = p(1, "Solo Leveling", "Chugong", cover = coverA, last = 200f)
        val b = p(2, "Solo Leveling", "Chu-Gong", cover = coverA xor 0b101, last = 200f)
        assertTrue(score(a, b).score >= 88)
    }

    @Test
    fun `bracket only title still matches its plain spelling`() {
        val a = p(1, "[Oshi no Ko]", "Aka Akasaka", last = 160f)
        val b = p(2, "Oshi no Ko", "Akasaka Aka", last = 160f)
        assertTrue(score(a, b).score >= 74)
    }

    @Test
    fun `spelling variants romanization and punctuation do not break a match`() {
        for ((x, y) in listOf(
            "Ousama Ranking" to "Osama Ranking",
            "Haikyu!!" to "Haikyuu!!",
            "Dr. Stone" to "Dr Stone",
            "Onepunch-Man" to "One Punch Man",
            "SPY×FAMILY" to "Spy x Family",
        )) {
            val s = score(p(1, x, "Author A", last = 100f), p(2, y, "Author A", last = 100f)).score
            assertTrue(s >= 88, "$x vs $y scored $s")
        }
    }

    @Test
    fun `a different season or part number never matches`() {
        val a = p(1, "Monster Hunter Academy", "Kai Roe", cover = coverA, last = 60f)
        val b = p(2, "Monster Hunter Academy 2", "Kai Roe", cover = coverA, last = 60f)
        // with "merge numbered entries" off a different number is always another season
        val ev = DuplicateMatcher(listOf(a, b), MatcherConfig(mergeSameSourceParts = false)).score(a.id, b.id)
        assertTrue(ev.cannotLink)
        assertTrue(ev.score < 74)
        // with it on, two sources need author / cover support to call a numbered entry a part of the same manga
        val bare1 = p(1, "Monster Hunter Academy")
        val bare2 = p(2, "Monster Hunter Academy 2")
        assertTrue(score(bare1, bare2).score < 74)
        // but roman and arabic spellings of the same number are the same season
        assertFalse(score(p(1, "Monster Hunter Academy III", "Kai Roe"), p(2, "Monster Hunter Academy 3", "Kai Roe")).cannotLink)
    }

    @Test
    fun `novel and comic adaptations are different works`() {
        val a = p(1, "Spice and Wolf", "Isuna Hasekura", last = 80f)
        val b = p(2, "Spice and Wolf (Light Novel)", "Isuna Hasekura", last = 80f)
        assertTrue(score(a, b).cannotLink)
        assertTrue(score(a, b).score < 74)
    }

    @Test
    fun `same title by a different author from the same source is not a duplicate`() {
        val a = p(1, "Eden", "Hiroki Endo", last = 100f)
        val b = p(1, "Eden", "Someone Else", last = 30f)
        assertTrue(score(a, b).score < 50)
    }

    @Test
    fun `identical tracker entry overrides title differences and different tracker entries never merge`() {
        val a = p(1, "Totally Different Name", trackers = setOf("2:555"))
        val b = p(2, "Another Name Entirely", trackers = setOf("2:555"))
        assertTrue(score(a, b).score >= 88)
        val c = p(1, "Solo Leveling", "Chugong", trackers = setOf("2:1"))
        val d = p(2, "Solo Leveling", "Chugong", trackers = setOf("2:2"))
        assertTrue(score(c, d).cannotLink)
        assertTrue(score(c, d).score < 50)
    }

    @Test
    fun `alias lines in the description carry a match`() {
        val a = p(1, "Attack on Titan", "Hajime Isayama", last = 139f)
        val b =
            p(2, "Shingeki no Kyojin", "Isayama Hajime", description = "Some text.\nAlternative Names: Attack on Titan; 進撃の巨人", last = 139f)
        val ev = score(a, b)
        assertTrue(ev.score >= 74)
        assertTrue(ev.matchedAliases.any { it.contains("Attack on Titan") })
    }

    @Test
    fun `kana that differ only by a voiced mark are different titles`() {
        assertTrue(score(p(1, "ハナ"), p(2, "バナ")).score < 50)
        assertTrue(score(p(1, "Fate", last = 50f), p(2, "Fake", last = 50f)).score < 50)
    }

    @Test
    fun `numeric url ids and generic url segments are not evidence`() {
        val a = p(1, "Alpha Quest", url = "/manga/4521")
        val b = p(2, "Beta Saga", url = "/manga/4521")
        assertTrue(score(a, b).reasons.none { it.signal == "url" })
    }

    @Test
    fun `boilerplate description shared by many entries is ignored`() {
        val boiler =
            "This is a long generic blurb that a scanlation group pastes on every single series they host for their readers. "
                .repeat(
                    2,
                )
        val ps = (1..12).map { p(it.toLong(), "Unrelated Title Number $it", "Author $it", description = boiler) }
        val m = DuplicateMatcher(ps)
        assertTrue(m.score(ps[0].id, ps[1].id).reasons.none { it.signal == "description" })
    }

    private val local = MatcherConfig(unconstrainedSourceIds = setOf(0L), mergeSameSourceParts = false)

    private fun groups(
        config: MatcherConfig,
        vararg ps: MatchProfile,
    ) = DuplicateMatcher(ps.toList(), config).cluster().map { it.members.toSet() }.toSet()

    @Test
    fun `entries of the local source with the same title form one series`() {
        val a = p(0, "Tower of God")
        val b = p(0, "Tower of God")
        val c = p(0, "Tower of God (Kami no Tou)")
        assertEquals(setOf(setOf(a.id, b.id, c.id)), groups(local, a, b, c))
        // with the same-source option off, an ordinary online source keeps the one-entry-per-source rule
        val d = p(5, "Tower of God")
        val e = p(5, "Tower of God")
        assertTrue(groups(MatcherConfig(mergeSameSourceParts = false), d, e).isEmpty())
        // by default the same title twice in one source is one series, as long as nothing contradicts it
        assertEquals(setOf(setOf(d.id, e.id)), groups(MatcherConfig(), d, e))
    }

    @Test
    fun `copy suffixes and bracketed alternate names are not seasons`() {
        for (copy in listOf("Tower of God-2", "Tower of God (2)", "Tower of God - Copy", "Tower of God_3")) {
            val a = p(0, "Tower of God")
            val b = p(0, copy)
            assertEquals(setOf(setOf(a.id, b.id)), groups(local, a, b), "copy: $copy")
        }
        val kami = p(0, "Kami no Tou")
        val tog = p(0, "Tower of God (Kami no Tou)")
        assertEquals(setOf(setOf(kami.id, tog.id)), groups(local, kami, tog))
        // a real season number is still a different entry, and so is a sequel in brackets
        val s1 = p(0, "Monster Hunter Academy")
        val s2 = p(0, "Monster Hunter Academy 2")
        assertTrue(groups(local, s1, s2).isEmpty())
        assertTrue(groups(local, p(0, "Naruto"), p(0, "Naruto (Shippuden)")).isEmpty())
        // years and edition tags in brackets are just noise
        val x = p(0, "Berserk (2019)")
        val y = p(0, "Berserk")
        assertEquals(setOf(setOf(x.id, y.id)), groups(local, x, y))
    }

    @Test
    fun `numbered release parts of one source are one series, other sources keep seasons apart`() {
        val parts = listOf(p(5, "Tower of God 1"), p(5, "Tower of God-2"), p(5, "Tower of God (Kami no Tou) 3"), p(5, "Tower of God"))
        assertEquals(setOf(parts.map { it.id }.toSet()), groups(MatcherConfig(), *parts.toTypedArray()))
        // with the option off the old rule applies: a numbered entry is another season and same-source copies are not merged
        assertTrue(
            groups(MatcherConfig(mergeSameSourceParts = false), p(5, "Monster Hunter Academy"), p(5, "Monster Hunter Academy 2")).isEmpty(),
        )
        // the number only means "part of the same manga" inside one source
        assertTrue(groups(MatcherConfig(), p(5, "Monster Hunter Academy"), p(6, "Monster Hunter Academy 2")).isEmpty())
        // different base titles are never merged just because both are numbered
        assertTrue(groups(MatcherConfig(), p(5, "Tower of God 2"), p(5, "Dragon Ball 2")).isEmpty())
        assertTrue(groups(MatcherConfig(), p(5, "Naruto"), p(5, "Naruto (Shippuden)"), p(5, "Boruto 2")).isEmpty())
    }

    @Test
    fun `entries by one author do not share an alias and half-markers only join the same work`() {
        val names =
            listOf(
                "Sakura Days",
                "Blue Harbor",
                "Midnight Ramen",
                "Paper Moons",
                "Iron Garden",
                "Quiet Orchard",
                "Glass Whale",
                "Neon Alley",
                "Summer Static",
                "Velvet Rain",
                "Copper Sky",
                "Last Tram",
            )
        val ps = names.map { p(0, "[Tanaka Ken] $it") }
        assertTrue(DuplicateMatcher(ps, MatcherConfig()).cluster().isEmpty())
        val lead = p(0, "[Tanaka Ken] Sakura Days")
        val bare = p(0, "Sakura Days")
        assertEquals(setOf(setOf(lead.id, bare.id)), groups(MatcherConfig(), lead, bare))
        val z = p(0, "Sakura Days Zenpen")
        val k = p(0, "Sakura Days (Kouhen)")
        val other = p(0, "Blue Harbor Kouhen")
        val otherZ = p(0, "Blue Harbor (Zenpen)")
        assertEquals(setOf(setOf(z.id, k.id), setOf(other.id, otherZ.id)), groups(MatcherConfig(), z, k, other, otherZ))
        // the half marker alone is not a title
        assertTrue(groups(MatcherConfig(), p(0, "Tanaka Ken - Zenpen"), p(0, "Sato Mio - Zenpen")).isEmpty())
    }

    @Test
    fun `author - title ch no entries group by title`() {
        val a = p(0, "Tanaka Ken - Sakura Days ch 3")
        val b = p(0, "Tanaka Ken - Sakura Days ch 4")
        val c = p(0, "Sakura Days no. 12")
        val d = p(0, "Tanaka Ken - Blue Harbor ch 3")
        assertEquals(setOf(setOf(a.id, b.id, c.id)), groups(MatcherConfig(), a, b, c, d))
        // across sources a bare numbered part needs support (same author here), otherwise it is not enough
        val s1 = p(1, "Sakura Days 1", "Tanaka Ken")
        val s2 = p(2, "Sakura Days 2", "Tanaka Ken")
        val s3 = p(3, "Sakura Days 2")
        assertEquals(setOf(setOf(s1.id, s2.id)), groups(MatcherConfig(), s1, s2, s3).map { it - s3.id }.toSet())
    }

    @Test
    fun `library folder names - author - title with numbers and ids`() {
        val cfg = MatcherConfig(unconstrainedSourceIds = setOf(0L))
        // numbers anywhere, a doubled title, a numeric id in brackets: one series per author and title
        val copper =
            listOf(
                "copper - Fern ah Marble Bay Dune 0  Firefly hawk Forest Dune 0 - [4186899]",
                "copper - Fern ah Marble Bay Dune 43  Firefly hawk Forest Dune 43 - [1735298]",
                "copper - Firefly hawk Forest Dune 22 - [6889733]",
            ).map { p(0, it) }
        val oak =
            listOf(
                "lantern oak - Cascade ah Lighthouse Hill - Bee 0my Gem - [4079318]",
                "lantern oak - Cascade ah Lighthouse Hill - Bee 6ah Gem - [7911563]",
            ).map {
                p(0, it)
            }
        val ranges =
            listOf(
                "journey - Copper Forest we Breeze Crane Marble-sky 6-4 - [2312414]",
                "journey - Copper Forest we Breeze Crane Marble-sky 8 - [6513233]",
            ).map {
                p(0, it)
            }
        // same author, different works, and a tag every unrelated entry carries
        val sand =
            listOf(
                "sand crystal - Glacier AT  Bee Grasslands Orchid Bear (springtime) - [5371057]",
                "sand crystal - Hillside Daisy on  Butterfly Pelican Hill Canyon (springtime) - [9009831]",
                "sand crystal - Snow Copper Blizzard (springtime) - [2649003]",
                "bloom reef - Frog Frog Frog (springtime) - [2518299]",
            ).map { p(0, it) }
        val other = listOf(p(0, "bloom reef - Lotus Grove - [1834386]"), p(0, "bloom reef - Moonlight Starfish - [1111111]"))
        val all = copper + oak + ranges + sand + other
        assertEquals(
            setOf(copper.map { it.id }.toSet(), oak.map { it.id }.toSet(), ranges.map { it.id }.toSet()),
            groups(cfg, *all.toTypedArray()),
        )
    }

    @Test
    fun `cut-off names, label words before a number and circle names in folder names`() {
        val cfg = MatcherConfig(unconstrainedSourceIds = setOf(0L))
        // a name cut short by the file system agrees with the full name except for its last word
        val cut1 = p(0, "springtime - Evergreen Rainbow Cascade! 0 ~Island frog Moonshadow-cup go Canyon we Thunder[8980310]")
        val cut2 = p(0, "springtime - Evergreen Rainbow Cascade! ~Island frog Moonshadow-cup go Canyon we Evergreen[1366750]")
        assertEquals(setOf(setOf(cut1.id, cut2.id)), groups(cfg, cut1, cut2))
        // "Title Palm 0": a label word before the number, for a long enough title
        val l1 = p(0, "harvest cloud - Marble we Ah Glacier Garden Crane Palm 0 - [5447998]")
        val l2 = p(0, "harvest cloud - Marble we Ah -Glacier garden Crane- - [8146227]")
        assertEquals(setOf(setOf(l1.id, l2.id)), groups(cfg, l1, l2))
        // but a short title plus a word and a number is a different work (Dragon Ball / Dragon Ball Super 2)
        assertTrue(groups(cfg, p(0, "toriyama - Dragon Ball - [1111111]"), p(0, "toriyama - Dragon Ball Super 2 - [2222222]")).isEmpty())
        // the same long title under two folder prefixes (circle and pen name) is still one series
        val c1 = p(0, "seashore ember - Ivory we Island Maple by Maple 5  N Snowflake bee Ivory Island Lion 5 - [2147437]")
        val c2 = p(0, "sunset falcon - Ivory we Island Maple by Maple 0  N Snowflake bee Ivory Island Lion 0 - [9127744]")
        assertEquals(setOf(setOf(c1.id, c2.id)), groups(cfg, c1, c2))
        // while the same short title under two different prefixes is not
        assertTrue(groups(cfg, p(0, "forest sunset - Daisy Tiger - [6689922]"), p(0, "journey garden - Daisy Tiger - [1234567]")).isEmpty())
    }

    @Test
    fun `volume subtitles after a tilde and reordered double titles`() {
        val cfg = MatcherConfig(unconstrainedSourceIds = setOf(0L))
        val s1 = p(0, "crane - Windharvest we on Forest 0 ~Cloud up by Snowflake go Bird~ - [2546047]")
        val s2 = p(0, "crane - Windharvest we on Forest 5 ~Voyager we Harbor~ - [4303421]")
        val other = p(0, "crane - Blue Harbor Lanterns ~Cloud up by Snowflake go Bird~ - [1111111]")
        assertEquals(setOf(setOf(s1.id, s2.id)), groups(cfg, s1, s2, other))
        // the same two halves written in the other order
        val r1 = p(0, "frost - Daisy-cup we Rock Rainbow 0  Sunset'p Forest go bay at WAVE 0 - [5579017]")
        val r2 = p(0, "frost - Sunset'p Forest go bay at WAVE 5 Daisy-cup We Rock Rainbow 5 - [6774837]")
        assertEquals(setOf(setOf(r1.id, r2.id)), groups(cfg, r1, r2))
        // a short title before the tilde is not enough to call two entries one series
        assertTrue(groups(cfg, p(0, "sato - Naruto ~Shippuden~ - [1111111]"), p(0, "sato - Naruto ~Gaiden~ - [2222222]")).isEmpty())
    }

    @Test
    fun `author - series ch no title entries group by series, not by chapter title`() {
        val cfg = MatcherConfig(unconstrainedSourceIds = setOf(0L))
        val a = p(0, "Tanaka Ken - Sakura Days ch 5 The Boy Who Ran")
        val b = p(0, "Tanaka Ken - Sakura Days Chapter 6 A Quiet Afternoon")
        val c = p(0, "Tanaka Ken - Sakura Days vol.7 First Snow")
        val d = p(0, "Tanaka Ken - Sakura Days #8 Spring Again")
        val e = p(0, "Tanaka Ken - Naruto no. 5 Foo Bar")
        val f = p(0, "Tanaka Ken - Naruto no. 6 Baz Qux")
        val other = p(0, "Tanaka Ken - Blue Harbor ch 5 The Boy Who Ran")
        assertEquals(
            setOf(setOf(a.id, b.id, c.id, d.id), setOf(e.id, f.id)),
            groups(cfg, a, b, c, d, e, f, other),
        )
        // a chapter title shared by two different series proves nothing
        assertTrue(
            groups(cfg, p(0, "Tanaka Ken - Sakura Days ch 5 The Boy"), p(0, "Tanaka Ken - Blue Harbor Days ch 6 The Girl")).isEmpty(),
        )
    }

    @Test
    fun `volume number between dashes and one differing word in a long folder title`() {
        val cfg = MatcherConfig(unconstrainedSourceIds = setOf(0L))
        val v3 = p(0, "hillside dune - X Garden Bay - 3 - X Bear Oak Forest'p Mountain Waterfall - [2370877]")
        val v4 = p(0, "hillside dune - X Garden Bay 4 - Starlight Woodlandrose Hillside Oh Ice Rain'p Bear - [2226020]")
        val v5 = p(0, "hillside dune - X Garden Bay 5 - Hawk ~Garden~ - [8312280]")
        val unrelated = p(0, "hillside dune - Blue Harbor Lanterns 5 - Hawk ~Garden~ - [1111111]")
        assertEquals(setOf(setOf(v3.id, v4.id, v5.id)), groups(cfg, v3, v4, v5, unrelated))
        val c1 = p(0, "cedar - Sunset'o Forest my oak ah SAGE 5 Tiger-jar At Pine Horizon 5")
        val c2 = p(0, "cedar - Tiger-jar at Pine Horizon 4  Sunset'o Forest my oak ah SAGE 4")
        val c3 = p(0, "cedar - Sunset'o Forest my oak ah SAGE Bee-jar at Pine Horizon")
        assertEquals(setOf(setOf(c1.id, c2.id, c3.id)), groups(cfg, c1, c2, c3))
        // another creator's folder with the same long title minus one word is not enough
        assertTrue(groups(cfg, c3, p(0, "sato - Sunset'o Forest my oak ah SAGE 5 Tiger-jar At Pine Horizon 5")).isEmpty())
        // two long titles that differ in two words are different works
        assertTrue(
            groups(
                cfg,
                p(0, "cedar - Sunset Forest Oak Sage Tiger Pine Horizon Garden"),
                p(0, "cedar - Sunset Forest Oak Sage Bee Pine Horizon River"),
            ).isEmpty(),
        )
    }

    private fun ordered(vararg titles: String): List<String> {
        val m =
            DuplicateMatcher(
                titles.mapIndexed {
                    i,
                    t,
                    ->
                    MatchProfile(id = i, sourceId = 0L, title = t)
                },
                MatcherConfig(unconstrainedSourceIds = setOf(0L)),
            )
        val cmp =
            Comparator<String> { l, r ->
                val x = m.partOrder(l)
                val y = m.partOrder(r)
                for (i in 0 until maxOf(x.size, y.size)) {
                    val c = x.getOrElse(i) { 0.0 }.compareTo(y.getOrElse(i) { 0.0 })
                    if (c != 0) return@Comparator c
                }
                0
            }
        return titles.sortedWith(cmp)
    }

    @Test
    fun `parts of a series are ordered numerically and an unnumbered title is the first part`() {
        assertEquals(
            listOf("Series", "Series 2", "Series 3", "Series 10", "Series 11", "Series 12", "Series 13"),
            ordered("Series 11", "Series 3", "Series", "Series 12", "Series 2", "Series 13", "Series 10"),
        )
        assertEquals(
            listOf("Tower of God", "Tower of God-2", "Tower of God (Kami no Tou)-3", "Tower of God 10"),
            ordered("Tower of God 10", "Tower of God (Kami no Tou)-3", "Tower of God", "Tower of God-2"),
        )
        // folder names: number between dashes, chapter markers, ranges, halves
        assertEquals(
            listOf("a - X Garden Bay - 3 - Foo", "a - X Garden Bay 4 - Bar", "a - X Garden Bay 5 - Baz", "a - X Garden Bay 12 - Qux"),
            ordered("a - X Garden Bay 12 - Qux", "a - X Garden Bay 5 - Baz", "a - X Garden Bay - 3 - Foo", "a - X Garden Bay 4 - Bar"),
        )
        assertEquals(listOf("Sakura ch 2 Rain", "Sakura Chapter 10 Sun"), ordered("Sakura Chapter 10 Sun", "Sakura ch 2 Rain"))
        assertEquals(listOf("Foo 6-4", "Foo 8", "Foo 10"), ordered("Foo 10", "Foo 8", "Foo 6-4"))
        assertEquals(listOf("Sakura Days Zenpen", "Sakura Days Kouhen"), ordered("Sakura Days Kouhen", "Sakura Days Zenpen"))
        // a year is not a part number
        assertEquals(listOf("Berserk (2019)", "Berserk 2"), ordered("Berserk 2", "Berserk (2019)"))
    }

    @Test
    fun `local entries that merely share a franchise word stay apart`() {
        val ps =
            listOf(
                p(0, "Tokyo Ghoul"),
                p(0, "Tokyo Ghoul:re"),
                p(0, "Dragon Ball"),
                p(0, "Dragon Ball Super"),
                p(0, "Naruto"),
                p(0, "Boruto"),
            )
        assertTrue(DuplicateMatcher(ps, local).cluster().isEmpty())
    }

    @Test
    fun `one wrong edge cannot chain two series together`() {
        val sao1 = p(1, "Sword Art Online", "Reki Kawahara", cover = coverA, last = 100f)
        val sao2 = p(2, "Sword Art Online", "Kawahara Reki", cover = coverA, last = 100f)
        val prog1 = p(3, "Sword Art Online: Progressive", "Reki Kawahara", cover = coverB, last = 40f)
        val prog2 = p(4, "Sword Art Online - Progressive", "Kawahara Reki", cover = coverB, last = 40f)
        val all = listOf(sao1, sao2, prog1, prog2)
        val groups = DuplicateMatcher(all).cluster().map { it.members.toSet() }.toSet()
        assertEquals(setOf(setOf(sao1.id, sao2.id), setOf(prog1.id, prog2.id)), groups)
    }

    @Test
    fun `two entries of the same source are not grouped unless the match is strong`() {
        val a = p(1, "Naruto", "Masashi Kishimoto", last = 700f)
        val b = p(1, "NARUTO", "Kishimoto Masashi", last = 700f)
        val c = p(2, "Naruto", "Masashi Kishimoto", last = 700f)
        val groups = DuplicateMatcher(listOf(a, b, c), MatcherConfig(mergeSameSourceParts = false)).cluster()
        assertTrue(groups.all { g -> g.members.count { it == a.id || it == b.id } <= 1 })
    }

    @Test
    fun `group title is the most common spelling`() {
        val a = p(1, "Frieren: Beyond Journey's End", "Kanehito Yamada", last = 130f, cover = coverA)
        val b =
            p(
                2,
                "Sousou no Frieren",
                "Kanehito Yamada",
                description = "Alternative Names: Frieren: Beyond Journey's End",
                last = 130f,
                cover = coverA,
            )
        val c = p(3, "Frieren: Beyond Journey's End", "Yamada Kanehito", last = 129f, cover = coverA)
        val m = DuplicateMatcher(listOf(a, b, c))
        assertEquals("Frieren: Beyond Journey's End", m.suggestedTitle(listOf(a.id, b.id, c.id)))
    }

    @Test
    fun `cover hash survives rescaling and recompression but not a different picture`() {
        fun picture(seed: Int): BufferedImage {
            val img = BufferedImage(300, 450, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            val rnd = java.util.Random(seed.toLong())
            g.paint =
                java.awt.GradientPaint(
                    0f,
                    0f,
                    Color(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256)),
                    300f,
                    450f,
                    Color(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256)),
                )
            g.fillRect(0, 0, 300, 450)
            repeat(25) {
                g.color = Color(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))
                g.fillOval(rnd.nextInt(280), rnd.nextInt(430), 20 + rnd.nextInt(140), 20 + rnd.nextInt(180))
            }
            g.dispose()
            return img
        }

        fun jpeg(
            img: BufferedImage,
            w: Int,
            h: Int,
        ): ByteArray {
            val scaled = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            val g = scaled.createGraphics()
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(img, 0, 0, w, h, null)
            g.dispose()
            return ByteArrayOutputStream().also { ImageIO.write(scaled, "jpg", it) }.toByteArray()
        }
        val base = picture(1)
        val big = CoverHash.dhash(jpeg(base, 300, 450))
        val small = CoverHash.dhash(jpeg(base, 150, 225))
        val other = CoverHash.dhash(jpeg(picture(2), 300, 450))
        assertNotNull(big)
        assertNotNull(small)
        assertNotNull(other)
        assertTrue(CoverHash.distance(big!!, small!!) <= 8)
        assertTrue(CoverHash.distance(big, other!!) > 12)
        assertNull(CoverHash.dhash(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `blocking keeps every pair that scores above the viability floor`() {
        val titles =
            listOf("Berserk", "Berserk of Gluttony", "Blue Lock", "Blue Period", "Blue Box", "Ao no Hako", "Tower of God", "Kami no Tou")
        val ps = titles.mapIndexed { i, t -> p((i % 3).toLong(), t, "Author ${i / 2}", last = 100f + i) }
        val m = DuplicateMatcher(ps)
        val cand = m.candidatePairs()
        for (i in ps.indices) {
            for (j in i + 1 until ps.size) {
                val key = (minOf(ps[i].id, ps[j].id).toLong() shl 32) or (maxOf(ps[i].id, ps[j].id).toLong() and 0xffffffffL)
                if (m.score(ps[i].id, ps[j].id).score >= 50) assertTrue(key in cand, "${ps[i].title} / ${ps[j].title}")
            }
        }
    }
}
