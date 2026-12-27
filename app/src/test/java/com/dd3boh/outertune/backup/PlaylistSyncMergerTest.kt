package com.dd3boh.outertune.backup

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistSyncMergerTest {
    private val codec = PlaylistSyncMerger.mobileCodec()
    private val now = System.currentTimeMillis()
    private val t0 = now - 120_000L
    private val t1 = now - 60_000L

    private fun item(id: String, platform: String = "kw", title: String = "t$id"): JsonObject =
        buildJsonObject {
            put("platform", platform)
            put("id", id)
            put("title", title)
        }

    private fun sheet(id: String, title: String, vararg items: JsonObject): BackupSheet =
        BackupSheet(id = id, title = title, musicList = items.toList())

    private fun ids(sheet: BackupSheet): List<String> =
        sheet.musicList.map { (it["id"] as kotlinx.serialization.json.JsonPrimitive).content }

    @Test
    fun localSheetDeletePropagatesTombstoneWhenRemoteUnchanged() {
        val baseSheets = listOf(
            sheet("s1", "A", item("1"), item("2")),
            sheet("s2", "B", item("3")),
        )
        val base = PlaylistSyncMerger.buildSheetBases(baseSheets, codec)
        val result = PlaylistSyncMerger.mergeSheetSync(
            localSheets = listOf(sheet("s1", "A", item("1"), item("2"))),
            remoteSheets = baseSheets,
            base = base,
            remoteDeletions = BackupDeletions(),
            codec = codec,
            now = t1,
        )
        assertEquals(listOf("s1"), result.sheets.map { it.id })
        assertEquals(listOf("s2"), result.deletions.sheets.map { it.id })
        assertEquals(0, result.conflicts)
    }

    @Test
    fun remoteTombstoneDeletesLocalSheetWhenUnchanged() {
        val baseSheets = listOf(
            sheet("s1", "A", item("1"), item("2")),
            sheet("s2", "B", item("3")),
        )
        val base = PlaylistSyncMerger.buildSheetBases(baseSheets, codec)
        val result = PlaylistSyncMerger.mergeSheetSync(
            localSheets = baseSheets,
            remoteSheets = listOf(sheet("s1", "A", item("1"), item("2"))),
            base = base,
            remoteDeletions = BackupDeletions(
                sheets = listOf(BackupSheetDeletion("s2", "B", t1)),
            ),
            codec = codec,
            now = t1 + 1,
        )
        assertEquals(listOf("s1"), result.sheets.map { it.id })
        assertEquals(listOf("s2"), result.deletions.sheets.map { it.id })
        assertEquals(0, result.conflicts)
    }

    @Test
    fun sheetDeleteVersusRemoteEditKeepsEditedSheetAsConflict() {
        val baseSheets = listOf(
            sheet("s1", "A", item("1"), item("2")),
            sheet("s2", "B", item("3")),
        )
        val base = PlaylistSyncMerger.buildSheetBases(baseSheets, codec)
        val result = PlaylistSyncMerger.mergeSheetSync(
            localSheets = listOf(sheet("s1", "A", item("1"), item("2"))),
            remoteSheets = listOf(
                sheet("s1", "A", item("1"), item("2")),
                sheet("s2", "B", item("3"), item("4")),
            ),
            base = base,
            remoteDeletions = BackupDeletions(),
            codec = codec,
            now = t1,
        )
        assertEquals(listOf("s1", "s2"), result.sheets.map { it.id })
        assertEquals(2, result.sheets[1].musicList.size)
        assertTrue(result.deletions.sheets.isEmpty())
        assertEquals(1, result.conflicts)
    }

    @Test
    fun songDeleteWritesTombstoneAndConflictKeepsModifiedSong() {
        val baseSheets = listOf(
            sheet("s1", "A", item("1"), item("2")),
            sheet("s2", "B", item("3")),
        )
        val base = PlaylistSyncMerger.buildSheetBases(baseSheets, codec)
        val deleted = PlaylistSyncMerger.mergeSheetSync(
            localSheets = listOf(sheet("s1", "A", item("1")), sheet("s2", "B", item("3"))),
            remoteSheets = baseSheets,
            base = base,
            remoteDeletions = BackupDeletions(),
            codec = codec,
            now = t1,
        )
        assertEquals(listOf("1"), ids(deleted.sheets[0]))
        assertEquals(1, deleted.deletions.songs.size)
        assertEquals("s1", deleted.deletions.songs[0].sheetId)

        val conflicted = PlaylistSyncMerger.mergeSheetSync(
            localSheets = listOf(sheet("s1", "A", item("1")), sheet("s2", "B", item("3"))),
            remoteSheets = listOf(
                sheet("s1", "A", item("1"), item("2", title = "changed")),
                sheet("s2", "B", item("3")),
            ),
            base = base,
            remoteDeletions = BackupDeletions(),
            codec = codec,
            now = t1,
        )
        assertEquals(listOf("1", "2"), ids(conflicted.sheets[0]))
        assertTrue(conflicted.deletions.songs.isEmpty())
        assertEquals(1, conflicted.conflicts)
    }

    @Test
    fun reorderPropagatesWhenOnlyOneSideChanged() {
        val baseSheets = listOf(
            sheet("s1", "A", item("1"), item("2")),
            sheet("s2", "B", item("3")),
        )
        val base = PlaylistSyncMerger.buildSheetBases(baseSheets, codec)
        val result = PlaylistSyncMerger.mergeSheetSync(
            localSheets = baseSheets,
            remoteSheets = listOf(
                sheet("s1", "A", item("2"), item("1")),
                sheet("s2", "B", item("3")),
            ),
            base = base,
            remoteDeletions = BackupDeletions(),
            codec = codec,
            now = t1,
        )
        assertEquals(listOf("2", "1"), ids(result.sheets[0]))
        assertEquals(0, result.conflicts)
    }

    @Test
    fun bothSidesAddSongsMergesUnionWithLocalOrderFirst() {
        val baseSheets = listOf(
            sheet("s1", "A", item("1"), item("2")),
            sheet("s2", "B", item("3")),
        )
        val base = PlaylistSyncMerger.buildSheetBases(baseSheets, codec)
        val result = PlaylistSyncMerger.mergeSheetSync(
            localSheets = listOf(
                sheet("s1", "A", item("1"), item("2"), item("5")),
                sheet("s2", "B", item("3")),
            ),
            remoteSheets = listOf(
                sheet("s1", "A", item("1"), item("2"), item("6")),
                sheet("s2", "B", item("3")),
            ),
            base = base,
            remoteDeletions = BackupDeletions(),
            codec = codec,
            now = t1,
        )
        assertEquals(listOf("1", "2", "5", "6"), ids(result.sheets[0]))
        assertEquals(0, result.conflicts)
    }

    @Test
    fun backupJsonRoundTripsDeletions() {
        val data = BackupData(
            createdAt = t0,
            musicSheets = listOf(sheet("s1", "A", item("1"))),
            deletions = BackupDeletions(
                sheets = listOf(BackupSheetDeletion("s2", "B", t1)),
                songs = listOf(BackupSongDeletion("s1", item("2"), t1)),
            ),
        )
        val raw = PlaylistBackupMapper.encodeBackupJson(data)
        val parsed = PlaylistBackupMapper.parseBackupJson(raw)
        assertEquals(1, parsed.deletions.sheets.size)
        assertEquals("s2", parsed.deletions.sheets[0].id)
        assertEquals(1, parsed.deletions.songs.size)
        assertEquals("s1", parsed.deletions.songs[0].sheetId)
        assertTrue(PlaylistSyncMerger.deletionsEqual(data.deletions, parsed.deletions))
        assertFalse(PlaylistSyncMerger.deletionsEqual(data.deletions, BackupDeletions()))
    }
}
