package tv.seance.core

import kotlin.test.Test
import kotlin.test.assertEquals

class PictureTest {
    private fun see(name: String, category: String? = null) = pictureOf(Version("1/1", 1, name, "s", null, category))

    @Test fun `reconnaît un film capté en salle sans confondre avec un titre`() {
        for (name in listOf("Dune (2024) HDCAM", "Dune 2024 FR CAM", "FR | Dune [CAM]", "Dune (2024) (TS)", "Dune HD-TS 1080p", "CAM | Dune (2024)", "Dune CAM", "Dune CAM (2024)", "Dune.2024.TELESYNC", "Dune CAMRip", "DUNE 2024 1080p TS", "FR - Dune : Troisième partie - 2026 [HDCAM] [VOSTFR]", "EN - Dune: Part Three - 2026 [HDTS]"))
            assertEquals(Picture.CAM, see(name), name)
        for (name in listOf("Cam (2018)", "FR | Cam (2018)", "CAM (2018)", "FR - CAM (2018)", "CAMERA CAFÉ", "Webcam", "Dune.2024.1080p.ts", "Its a Cam Life (2020)"))
            assertEquals(null, see(name), name)
        assertEquals(listOf(Picture.CAM, null), listOf(see("Dune (2024)", "FILMS CAM"), see("Dune (2024)", "FILMS CAMEROUN")))
    }

    @Test fun `reconnaît une image sous la HD`() {
        for (name in listOf("SD | Dune (2024)", "Dune 480p", "Dune DVDRip")) assertEquals(Picture.LOW, see(name), name)
        for (name in listOf("Dune 720p", "Dune HD", "Dune (2024)", "Dune 4K", "Dune HD/SD")) assertEquals(null, see(name), name)
        assertEquals(listOf(true, true, false, false, false), listOf(isLow(720, 576), isLow(1024, 436), isLow(1280, 536), isLow(960, 720), isLow(0, 0)))
    }

    @Test fun `ne prend un film capté en salle qu'à défaut d'une autre version dans la langue`() {
        val versions = listOf("Dune (2024) FR CAM", "Dune (2024) FR 480p", "Dune (2024) EN", "Dune (2024) MULTI 720p").mapIndexed { i, name -> Version("1/$i", i.toLong(), name, "s") }
        for (uhd in listOf(false, true)) assertEquals(listOf(3, 1, 0, 2), rankVersions(versions, wishFor(AudioChoice.FR, "en"), "1/0", uhd).map { it.ref.toInt() })
    }

    @Test fun `se méfie d'une version sans mention quand le film n'est sorti qu'au cinéma`() {
        val now = java.time.Instant.parse("2026-12-23T00:00:00Z").toEpochMilli()
        fun film(vararg dates: Pair<Int, String>) = onlyInTheaters(kotlinx.serialization.json.Json.parseToJsonElement(
            dates.joinToString(",", """{"release_dates":{"results":[""", "]}}") { (type, day) -> """{"release_dates":[{"type":$type,"release_date":"${day}T00:00:00.000Z"}]}""" }
        ) as kotlinx.serialization.json.JsonObject, now)
        assertEquals(listOf(true, true, false, false, false, false), listOf(film(3 to "2026-12-16"), film(3 to "2026-12-16", 4 to "2027-03-01"), film(3 to "2026-12-16", 4 to "2026-12-20"), film(4 to "2026-12-16"), film(3 to "2026-05-01"), film()))
        fun at(name: String, inTheaters: Boolean = true) = judge(Version("1/1", 1, name, "s"), false, inTheaters)
        assertEquals(listOf(Picture.DOUBT, Picture.DOUBT, Picture.CAM, null, null), listOf(at("FR - Dune - 2026"), at("FR - Dune - 2026 1080p"), at("FR - Dune - 2026 [HDTS]"), at("Dune 2026 WEB-DL"), at("FR - Dune - 2026", false)))
    }
}
