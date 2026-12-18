package com.zero.universalir.feature.settings

import com.zero.universalir.data.codes.FlipperSignalSource
import com.zero.universalir.data.db.DeviceButtonEntity
import com.zero.universalir.data.db.DeviceWithButtons
import com.zero.universalir.data.db.RemoteDao
import com.zero.universalir.data.db.RemoteDeviceEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class BackupData(
    val version: Int = 1,
    val devices: List<BackupDevice> = emptyList(),
)

@Serializable
data class BackupDevice(
    val name: String,
    val room: String = "",
    val type: String,
    val brand: String = "",
    val model: String = "",
    val libraryFileId: String? = null,
    val boundSignalName: String? = null,
    val acPower: Boolean = false,
    val acMode: String? = null,
    val acFan: String? = null,
    val acTemp: Int? = null,
    val buttons: List<BackupButton> = emptyList(),
)

@Serializable
data class BackupButton(
    val label: String,
    val signalName: String? = null,
    val sortOrder: Int = 0,
)

/**
 * 设备与按键 JSON 备份编解码及事务导入导出协调。
 *
 * - 导出在 Room `@Transaction` 内一次性读取设备与按键，写出 `version = 2` 格式。
 * - 导入兼容旧版无 `buttons` 字段（及省略默认 `version = 1`）的 Flipper 备份，
 *   通过 [FlipperSignalSource] 回填按键后再整批原子写入 Room `@Transaction`。
 */
object RemoteBackup {

    const val CURRENT_VERSION = 2
    const val MAX_RESTORED_BUTTONS = 80

    private val json = Json { ignoreUnknownKeys = true }

    /** 原子读取全部设备与按键并编码为备份 JSON。 */
    suspend fun exportJson(dao: RemoteDao): String {
        val devices = dao.allDevicesWithButtons().map { record ->
            val d = record.device
            BackupDevice(
                name = d.name,
                room = d.room,
                type = d.type,
                brand = d.brand,
                model = d.model,
                libraryFileId = d.libraryFileId,
                boundSignalName = d.boundSignalName,
                acPower = d.acPower,
                acMode = d.acMode,
                acFan = d.acFan,
                acTemp = d.acTemp,
                buttons = record.buttons
                    .sortedBy { it.sortOrder }
                    .map { b ->
                        BackupButton(
                            label = b.label,
                            signalName = b.signalName,
                            sortOrder = b.sortOrder,
                        )
                    },
            )
        }
        return json.encodeToString(
            BackupData.serializer(),
            BackupData(version = CURRENT_VERSION, devices = devices),
        )
    }

    /** 解析备份 JSON、为旧版无按键 Flipper 条目补全按键，并在单个 Room `@Transaction` 内整批写入。 */
    suspend fun importJson(
        text: String,
        dao: RemoteDao,
        signalSource: FlipperSignalSource,
    ): Int {
        val backup = json.decodeFromString(BackupData.serializer(), text)
        val items = backup.devices.map { b ->
            val device = RemoteDeviceEntity(
                name = b.name,
                room = b.room,
                type = b.type,
                brand = b.brand,
                model = b.model,
                libraryFileId = b.libraryFileId,
                boundSignalName = b.boundSignalName,
                acPower = b.acPower,
                acMode = b.acMode,
                acFan = b.acFan,
                acTemp = b.acTemp,
            )
            val buttons = if (b.buttons.isNotEmpty()) {
                b.buttons.map { btn ->
                    DeviceButtonEntity(
                        deviceId = 0,
                        label = btn.label,
                        signalName = btn.signalName,
                        sortOrder = btn.sortOrder,
                    )
                }
            } else {
                fallbackButtons(b.libraryFileId, b.boundSignalName, signalSource)
            }
            DeviceWithButtons(device = device, buttons = buttons)
        }
        return dao.importDevicesWithButtons(items)
    }

    private suspend fun fallbackButtons(
        libraryFileId: String?,
        boundSignalName: String?,
        signalSource: FlipperSignalSource,
    ): List<DeviceButtonEntity> {
        if (libraryFileId.isNullOrBlank()) return emptyList()
        val signalNames = runCatching { signalSource.flipperSignalNames(libraryFileId) }
            .getOrDefault(emptyList())
        if (signalNames.isEmpty()) return emptyList()
        val bound = boundSignalName?.takeIf { it in signalNames }
        val ordered = listOfNotNull(bound) + signalNames.filter { it != bound }
        return ordered.take(MAX_RESTORED_BUTTONS).mapIndexed { index, name ->
            DeviceButtonEntity(
                deviceId = 0,
                label = name,
                signalName = name,
                sortOrder = index,
            )
        }
    }
}
