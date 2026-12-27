package com.dd3boh.outertune.backup

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * 歌单 3-way 同步：按歌单粒度基线 + 删除墓碑（与桌面端 sheetSync.ts 保持一致）。
 *
 * 备份文件仍为 version 1，新增可选 deletions 字段：
 * - deletions.sheets: { id, title?, deletedAt }
 * - deletions.songs: { sheetId, item, deletedAt }
 */
internal object PlaylistSyncMerger {
    const val TOMBSTONE_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
    const val MAX_SHEET_TOMBSTONES = 200
    const val MAX_SONG_TOMBSTONES = 2000
    private val EXCLUDED_SYNC_SHEET_IDS = setOf("__liked__", "__downloaded__")

    data class SheetSyncCodec(
        val supportsSheet: (BackupSheet) -> Boolean,
        val supportsItem: (String, JsonObject) -> Boolean,
        val itemKey: (String, JsonObject) -> String,
        val itemFingerprint: (String, JsonObject, String) -> String,
        val itemTitle: (String, JsonObject) -> String,
        val tombstoneItem: (String, String, String) -> JsonObject?,
    )

    private data class Snapshot(
        val id: String,
        val title: String,
        val order: List<String>,
        val items: Map<String, JsonObject>,
        val fingerprints: Map<String, String>,
        val titles: Map<String, String>,
    )

    private data class SongTombstone(val item: JsonObject, val deletedAt: Long)

    data class MergeResult(
        val sheets: List<BackupSheet>,
        val deletions: BackupDeletions,
        val baselines: Map<String, SheetBase>,
        val conflicts: Int,
    )

    fun mobileCodec(): SheetSyncCodec = SheetSyncCodec(
        supportsSheet = { sheet ->
            sheet.id !in EXCLUDED_SYNC_SHEET_IDS &&
                sheet.id != PlaylistBackupMapper.RADIO_FAVORITE_SHEET_ID &&
                (sheet.musicList.isEmpty() ||
                    sheet.musicList.any { PlaylistBackupMapper.isAndroidSupportedItem(sheet.id, it) })
        },
        supportsItem = { sheetId, item ->
            sheetId != PlaylistBackupMapper.RADIO_FAVORITE_SHEET_ID &&
                PlaylistBackupMapper.isAndroidSupportedItem(sheetId, item)
        },
        itemKey = { sheetId, item ->
            val normalized = if (itemTitleText(item).isBlank()) {
                JsonObject(item + ("title" to JsonPrimitive("未知")))
            } else {
                item
            }
            PlaylistBackupMapper.canonicalItemKey(sheetId, normalized)
        },
        itemFingerprint = { _, item, key ->
            PlaylistBackupMapper.hashText("$key\u0000${itemTitleText(item)}")
        },
        itemTitle = { _, item -> itemTitleText(item) },
        tombstoneItem = { _, key, title ->
            val separator = key.indexOf('\u0000')
            if (separator <= 0 || separator >= key.length - 1) {
                null
            } else {
                buildJsonObject {
                    put("platform", key.substring(0, separator))
                    put("id", key.substring(separator + 1))
                    put("title", title.ifBlank { "未知" })
                }
            }
        },
    )

    private fun itemTitleText(item: JsonObject): String =
        (item["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank {
            (item["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        }

    fun parseDeletions(raw: JsonObject?): BackupDeletions {
        if (raw == null) return BackupDeletions()
        val sheets = mutableListOf<BackupSheetDeletion>()
        val songs = mutableListOf<BackupSongDeletion>()
        val rawSheets = raw["sheets"] as? kotlinx.serialization.json.JsonArray
        rawSheets?.forEach { element ->
            val obj = element as? JsonObject ?: return@forEach
            val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val deletedAt = (obj["deletedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
            if (id.isNotEmpty() && deletedAt > 0) {
                val title = (obj["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                sheets.add(BackupSheetDeletion(id = id, title = title, deletedAt = deletedAt))
            }
        }
        val rawSongs = raw["songs"] as? kotlinx.serialization.json.JsonArray
        rawSongs?.forEach { element ->
            val obj = element as? JsonObject ?: return@forEach
            val sheetId = (obj["sheetId"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val item = obj["item"] as? JsonObject
            val deletedAt = (obj["deletedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
            if (sheetId.isNotEmpty() && item != null && deletedAt > 0) {
                songs.add(BackupSongDeletion(sheetId = sheetId, item = item, deletedAt = deletedAt))
            }
        }
        return pruneDeletions(BackupDeletions(sheets, songs), System.currentTimeMillis())
    }

    fun pruneDeletions(deletions: BackupDeletions, now: Long): BackupDeletions {
        val sheetMap = LinkedHashMap<String, BackupSheetDeletion>()
        for (entry in deletions.sheets) {
            if (entry.id.isBlank() || entry.deletedAt <= 0) continue
            if (now - entry.deletedAt > TOMBSTONE_MAX_AGE_MS) continue
            val previous = sheetMap[entry.id]
            if (previous == null || entry.deletedAt >= previous.deletedAt) sheetMap[entry.id] = entry
        }
        val sheets = sheetMap.values.sortedByDescending { it.deletedAt }.take(MAX_SHEET_TOMBSTONES)

        val songMap = LinkedHashMap<String, BackupSongDeletion>()
        for (entry in deletions.songs) {
            if (entry.sheetId.isBlank() || entry.deletedAt <= 0) continue
            if (now - entry.deletedAt > TOMBSTONE_MAX_AGE_MS) continue
            val key = "${entry.sheetId}\u0001${itemPlatform(entry.item)}\u0000${itemId(entry.item)}"
            val previous = songMap[key]
            if (previous == null || entry.deletedAt >= previous.deletedAt) songMap[key] = entry
        }
        val songs = songMap.values.sortedByDescending { it.deletedAt }.take(MAX_SONG_TOMBSTONES)
        return BackupDeletions(sheets, songs)
    }

    fun serializeDeletions(deletions: BackupDeletions): String {
        val sheets = deletions.sheets
            .sortedBy { it.id }
            .joinToString(",") { "${it.id}\u0000${it.title.orEmpty()}\u0000${it.deletedAt}" }
        val songs = deletions.songs
            .map { "${it.sheetId}\u0001${itemPlatform(it.item)}\u0000${itemId(it.item)}\u0000${it.deletedAt}" }
            .sorted()
            .joinToString(",")
        return "$sheets|$songs"
    }

    fun deletionsEqual(first: BackupDeletions, second: BackupDeletions): Boolean =
        serializeDeletions(first) == serializeDeletions(second)

    private fun itemPlatform(item: JsonObject): String =
        (item["platform"] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun itemId(item: JsonObject): String =
        (item["id"] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun snapshotSheet(sheet: BackupSheet, codec: SheetSyncCodec): Snapshot? {
        if (!codec.supportsSheet(sheet)) return null
        val order = mutableListOf<String>()
        val items = LinkedHashMap<String, JsonObject>()
        val fingerprints = LinkedHashMap<String, String>()
        val titles = LinkedHashMap<String, String>()
        for (item in sheet.musicList) {
            if (!codec.supportsItem(sheet.id, item)) continue
            val key = codec.itemKey(sheet.id, item)
            if (key.isEmpty() || items.containsKey(key)) continue
            order.add(key)
            items[key] = item
            fingerprints[key] = codec.itemFingerprint(sheet.id, item, key)
            titles[key] = codec.itemTitle(sheet.id, item)
        }
        return Snapshot(sheet.id, sheet.title, order, items, fingerprints, titles)
    }

    private fun snapshotSheets(sheets: List<BackupSheet>, codec: SheetSyncCodec): List<Snapshot> =
        sheets.mapNotNull { snapshotSheet(it, codec) }

    fun buildSheetBases(sheets: List<BackupSheet>, codec: SheetSyncCodec): Map<String, SheetBase> {
        val result = LinkedHashMap<String, SheetBase>()
        for (snapshot in snapshotSheets(sheets, codec)) {
            result[snapshot.id] = SheetBase(
                title = snapshot.title,
                order = snapshot.order.toList(),
                fingerprints = snapshot.fingerprints.toMap(),
                titles = snapshot.titles.toMap(),
            )
        }
        return result
    }

    fun diffLocalDeletions(
        bases: Map<String, SheetBase>?,
        localSheets: List<BackupSheet>,
        codec: SheetSyncCodec,
        now: Long,
    ): BackupDeletions {
        val localById = snapshotSheets(localSheets, codec).associateBy { it.id }
        val sheets = mutableListOf<BackupSheetDeletion>()
        val songs = mutableListOf<BackupSongDeletion>()
        for ((id, base) in bases.orEmpty()) {
            val local = localById[id]
            if (local == null) {
                sheets.add(BackupSheetDeletion(id = id, title = base.title, deletedAt = now))
                continue
            }
            val localKeys = local.order.toSet()
            for (key in base.order) {
                if (key in localKeys) continue
                val item = codec.tombstoneItem(id, key, base.titles[key].orEmpty())
                if (item != null) songs.add(BackupSongDeletion(sheetId = id, item = item, deletedAt = now))
            }
        }
        return BackupDeletions(sheets, songs)
    }

    private fun sheetUnchanged(snapshot: Snapshot, base: SheetBase): Boolean {
        if (snapshot.title != base.title) return false
        if (snapshot.order.size != base.order.size) return false
        for (index in base.order.indices) {
            val key = base.order[index]
            if (snapshot.order[index] != key) return false
            if (snapshot.fingerprints[key] != base.fingerprints[key]) return false
        }
        return true
    }

    private fun songsUnchanged(snapshot: Snapshot, base: SheetBase): Boolean {
        if (snapshot.order.size != base.order.size) return false
        for (index in base.order.indices) {
            val key = base.order[index]
            if (snapshot.order[index] != key) return false
            if (snapshot.fingerprints[key] != base.fingerprints[key]) return false
        }
        return true
    }

    private fun relativeOrderChanged(order: List<String>, baseOrder: List<String>): Boolean {
        if (baseOrder.isEmpty()) return false
        val orderSet = order.toSet()
        val baseSet = baseOrder.toSet()
        val orderCommon = order.filter { it in baseSet }
        val baseCommon = baseOrder.filter { it in orderSet }
        if (orderCommon.size != baseCommon.size) return false
        return orderCommon != baseCommon
    }

    private fun mergeTitle(local: Snapshot, remote: Snapshot, base: SheetBase?): String {
        if (base == null) return local.title
        val localChanged = local.title != base.title
        val remoteChanged = remote.title != base.title
        if (!localChanged && remoteChanged) return remote.title
        return local.title
    }

    private fun snapshotOfResult(
        id: String,
        title: String,
        musicList: List<JsonObject>,
        codec: SheetSyncCodec,
    ): Snapshot = snapshotSheet(BackupSheet(id, title, musicList), codec)
        ?: Snapshot(id, title, emptyList(), emptyMap(), emptyMap(), emptyMap())

    private data class SongMergeOutcome(
        val musicList: List<JsonObject>,
        val tombstones: Map<String, SongTombstone>,
        val conflicts: Int,
    )

    private fun mergeSheetSongs(
        local: Snapshot,
        remote: Snapshot,
        base: SheetBase?,
        tombs: Map<String, SongTombstone>,
        codec: SheetSyncCodec,
        now: Long,
    ): SongMergeOutcome {
        var conflicts = 0
        val baseOrder = base?.order.orEmpty()
        val keys = LinkedHashSet<String>()
        keys.addAll(local.order)
        keys.addAll(remote.order)
        keys.addAll(baseOrder)
        keys.addAll(tombs.keys)
        val chosen = LinkedHashMap<String, JsonObject>()
        val removedTombstones = mutableSetOf<String>()
        val nextTombs = LinkedHashMap(tombs)

        for (key in keys) {
            val hasLocal = local.items.containsKey(key)
            val hasRemote = remote.items.containsKey(key)
            val hasBase = baseOrder.contains(key)
            val baseFingerprint = base?.fingerprints?.get(key)
            val tomb = nextTombs[key]

            if (tomb != null) {
                if (hasLocal && hasRemote) {
                    chosen[key] = local.items.getValue(key)
                    removedTombstones.add(key)
                    continue
                }
                if (hasLocal) {
                    val unchanged = hasBase && local.fingerprints[key] == baseFingerprint
                    if (unchanged) continue
                    chosen[key] = local.items.getValue(key)
                    removedTombstones.add(key)
                    conflicts += 1
                    continue
                }
                if (hasRemote) {
                    val unchanged = hasBase && remote.fingerprints[key] == baseFingerprint
                    if (unchanged) continue
                    chosen[key] = remote.items.getValue(key)
                    removedTombstones.add(key)
                    conflicts += 1
                    continue
                }
                continue
            }

            if (hasLocal && hasRemote) {
                val localUnchanged = hasBase && local.fingerprints[key] == baseFingerprint
                val remoteUnchanged = hasBase && remote.fingerprints[key] == baseFingerprint
                chosen[key] = if (localUnchanged && !remoteUnchanged) {
                    remote.items.getValue(key)
                } else {
                    local.items.getValue(key)
                }
                continue
            }
            if (hasLocal) {
                if (hasBase) {
                    nextTombs[key] = SongTombstone(
                        item = codec.tombstoneItem(local.id, key, local.titles[key].orEmpty()) ?: buildJsonObject {
                            put("platform", itemPlatform(local.items.getValue(key)))
                            put("id", itemId(local.items.getValue(key)))
                            put("title", local.titles[key].orEmpty())
                        },
                        deletedAt = now,
                    )
                    continue
                }
                chosen[key] = local.items.getValue(key)
                continue
            }
            if (hasRemote) {
                if (hasBase) {
                    nextTombs[key] = SongTombstone(
                        item = codec.tombstoneItem(remote.id, key, remote.titles[key].orEmpty()) ?: buildJsonObject {
                            put("platform", itemPlatform(remote.items.getValue(key)))
                            put("id", itemId(remote.items.getValue(key)))
                            put("title", remote.titles[key].orEmpty())
                        },
                        deletedAt = now,
                    )
                    continue
                }
                chosen[key] = remote.items.getValue(key)
            }
        }
        for (key in removedTombstones) nextTombs.remove(key)

        val localUnchanged = base != null && songsUnchanged(local, base)
        val remoteUnchanged = base != null && songsUnchanged(remote, base)
        var primary = local.order
        var secondary = remote.order
        if (base != null) {
            if (localUnchanged && !remoteUnchanged) {
                primary = remote.order
                secondary = local.order
            } else if (!localUnchanged &&
                relativeOrderChanged(remote.order, baseOrder) &&
                !relativeOrderChanged(local.order, baseOrder)
            ) {
                primary = remote.order
                secondary = local.order
            }
        }
        val order = mutableListOf<String>()
        val emitted = mutableSetOf<String>()
        fun emitFrom(keysInOrder: List<String>) {
            for (key in keysInOrder) {
                if (!chosen.containsKey(key) || !emitted.add(key)) continue
                order.add(key)
            }
        }
        emitFrom(primary)
        emitFrom(secondary)
        for (key in chosen.keys.sorted()) {
            if (emitted.add(key)) order.add(key)
        }
        return SongMergeOutcome(
            musicList = order.map { chosen.getValue(it) },
            tombstones = nextTombs,
            conflicts = conflicts,
        )
    }

    /**
     * 合并本机与远端歌单。
     * 规则：双方同一歌单按基线逐曲 3-way 合并；删除墓碑在对方未修改该实体时生效，对方修改过则保留并计为冲突。
     */
    fun mergeSheetSync(
        localSheets: List<BackupSheet>,
        remoteSheets: List<BackupSheet>,
        base: Map<String, SheetBase>?,
        remoteDeletions: BackupDeletions,
        codec: SheetSyncCodec,
        now: Long,
    ): MergeResult {
        val localSnaps = snapshotSheets(localSheets, codec)
        val remoteSnaps = snapshotSheets(remoteSheets, codec)
        val baseMap = base.orEmpty()
        val localDeletions = diffLocalDeletions(base, localSheets, codec, now)

        val sheetTombs = LinkedHashMap<String, BackupSheetDeletion>()
        for (entry in remoteDeletions.sheets + localDeletions.sheets) {
            val previous = sheetTombs[entry.id]
            if (previous == null || entry.deletedAt >= previous.deletedAt) sheetTombs[entry.id] = entry
        }
        val songTombsBySheet = LinkedHashMap<String, LinkedHashMap<String, SongTombstone>>()
        fun addSongTomb(sheetId: String, key: String, item: JsonObject, deletedAt: Long) {
            val perSheet = songTombsBySheet.getOrPut(sheetId) { LinkedHashMap() }
            val previous = perSheet[key]
            if (previous == null || deletedAt >= previous.deletedAt) {
                perSheet[key] = SongTombstone(item, deletedAt)
            }
        }
        for (entry in remoteDeletions.songs + localDeletions.songs) {
            val key = codec.itemKey(entry.sheetId, entry.item)
            if (key.isEmpty()) continue
            addSongTomb(entry.sheetId, key, entry.item, entry.deletedAt)
        }

        val remoteById = remoteSnaps.associateBy { it.id }
        val usedRemoteIds = mutableSetOf<String>()
        val localMatchedRemote = LinkedHashMap<String, Snapshot>()
        for (local in localSnaps) {
            val byId = remoteById[local.id]
            if (byId != null) {
                localMatchedRemote[local.id] = byId
                usedRemoteIds.add(byId.id)
                continue
            }
            if (local.id == PlaylistBackupMapper.DEFAULT_FAVORITE_SHEET_ID || sheetTombs.containsKey(local.id)) {
                continue
            }
            val sameTitle = remoteSnaps.firstOrNull {
                it.id !in usedRemoteIds &&
                    it.id != PlaylistBackupMapper.DEFAULT_FAVORITE_SHEET_ID &&
                    it.title == local.title &&
                    !sheetTombs.containsKey(it.id)
            }
            if (sameTitle != null) {
                localMatchedRemote[local.id] = sameTitle
                usedRemoteIds.add(sameTitle.id)
            }
        }

        val mergedLists = mutableListOf<BackupSheet>()
        var conflicts = 0
        val consumedRemoteIds = mutableSetOf<String>()
        val resultSongTombs = LinkedHashMap<String, SongTombstone>()
        fun recordSheetTombs(canonicalSheetId: String, tombs: Map<String, SongTombstone>) {
            for ((songKey, tomb) in tombs) {
                val fullKey = "$canonicalSheetId\u0001$songKey"
                val previous = resultSongTombs[fullKey]
                if (previous == null || tomb.deletedAt >= previous.deletedAt) {
                    resultSongTombs[fullKey] = tomb
                }
            }
        }
        fun collectSongTombs(sheetIds: List<String>): Map<String, SongTombstone> {
            val result = LinkedHashMap<String, SongTombstone>()
            for (sheetId in sheetIds) {
                val entries = songTombsBySheet.remove(sheetId) ?: continue
                for ((key, tomb) in entries) {
                    val previous = result[key]
                    if (previous == null || tomb.deletedAt >= previous.deletedAt) result[key] = tomb
                }
            }
            return result
        }

        for (local in localSnaps) {
            val remote = localMatchedRemote[local.id]
            if (remote != null) consumedRemoteIds.add(remote.id)
            val baseEntry = baseMap[local.id] ?: (remote?.let { baseMap[it.id] })
            val tomb = sheetTombs[local.id] ?: (remote?.let { sheetTombs[it.id] })
            val relevantSheetIds = if (remote != null && remote.id != local.id) {
                listOf(local.id, remote.id)
            } else {
                listOf(local.id)
            }
            val tombs = collectSongTombs(relevantSheetIds)

            if (remote != null && tomb != null) {
                sheetTombs.remove(tomb.id)
                conflicts += 1
                val merged = mergeSheetSongs(local, remote, baseEntry, tombs, codec, now)
                conflicts += merged.conflicts
                mergedLists.add(BackupSheet(local.id, mergeTitle(local, remote, baseEntry), merged.musicList))
                recordSheetTombs(local.id, merged.tombstones)
                continue
            }
            if (remote != null) {
                val merged = mergeSheetSongs(local, remote, baseEntry, tombs, codec, now)
                conflicts += merged.conflicts
                mergedLists.add(BackupSheet(local.id, mergeTitle(local, remote, baseEntry), merged.musicList))
                recordSheetTombs(local.id, merged.tombstones)
                continue
            }
            if (tomb != null) {
                if (baseEntry != null && sheetUnchanged(local, baseEntry)) {
                    sheetTombs[tomb.id] = tomb
                    continue
                }
                sheetTombs.remove(tomb.id)
                conflicts += 1
                mergedLists.add(
                    BackupSheet(local.id, local.title, local.order.map { local.items.getValue(it) }),
                )
                recordSheetTombs(local.id, tombs)
                continue
            }
            if (baseEntry != null) {
                sheetTombs[local.id] = BackupSheetDeletion(
                    id = local.id,
                    title = baseEntry.title,
                    deletedAt = now,
                )
                continue
            }
            mergedLists.add(
                BackupSheet(local.id, local.title, local.order.map { local.items.getValue(it) }),
            )
            recordSheetTombs(local.id, tombs)
        }

        for (remote in remoteSnaps) {
            if (remote.id in consumedRemoteIds) continue
            val baseEntry = baseMap[remote.id]
            val tomb = sheetTombs[remote.id]
            val tombs = collectSongTombs(listOf(remote.id))
            if (tomb != null) {
                if (baseEntry != null && sheetUnchanged(remote, baseEntry)) {
                    sheetTombs[tomb.id] = tomb
                    continue
                }
                sheetTombs.remove(tomb.id)
                conflicts += 1
                mergedLists.add(
                    BackupSheet(remote.id, remote.title, remote.order.map { remote.items.getValue(it) }),
                )
                recordSheetTombs(remote.id, tombs)
                continue
            }
            if (baseEntry != null) {
                sheetTombs[remote.id] = BackupSheetDeletion(
                    id = remote.id,
                    title = baseEntry.title,
                    deletedAt = now,
                )
                continue
            }
            mergedLists.add(
                BackupSheet(remote.id, remote.title, remote.order.map { remote.items.getValue(it) }),
            )
            recordSheetTombs(remote.id, tombs)
        }

        val sheets = mutableListOf<BackupSheet>()
        val baselines = LinkedHashMap<String, SheetBase>()
        for (merged in mergedLists) {
            val snapshot = snapshotOfResult(merged.id, merged.title, merged.musicList, codec)
            sheets.add(BackupSheet(snapshot.id, snapshot.title, merged.musicList))
            baselines[snapshot.id] = SheetBase(
                title = snapshot.title,
                order = snapshot.order.toList(),
                fingerprints = snapshot.fingerprints.toMap(),
                titles = snapshot.titles.toMap(),
            )
        }

        val keptSheetIds = sheets.mapTo(HashSet()) { it.id }
        val outSheets = sheetTombs.values.filter { it.id !in keptSheetIds }
        val outSongs = mutableListOf<BackupSongDeletion>()
        for ((fullKey, tomb) in resultSongTombs) {
            val separator = fullKey.indexOf('\u0001')
            if (separator < 0) continue
            val sheetId = fullKey.substring(0, separator)
            if (sheetId !in keptSheetIds) continue
            outSongs.add(BackupSongDeletion(sheetId = sheetId, item = tomb.item, deletedAt = tomb.deletedAt))
        }

        return MergeResult(
            sheets = sheets,
            deletions = pruneDeletions(BackupDeletions(outSheets, outSongs), now),
            baselines = baselines,
            conflicts = conflicts,
        )
    }
}
