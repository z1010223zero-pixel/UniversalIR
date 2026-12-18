package com.zero.universalir

import com.zero.universalir.core.codec.FlipperIrParser
import com.zero.universalir.data.codes.CodeLibrary
import com.zero.universalir.data.codes.FlipperSignalSource
import com.zero.universalir.data.db.DeviceButtonEntity
import com.zero.universalir.data.db.DeviceWithButtons
import com.zero.universalir.data.db.RemoteDao
import com.zero.universalir.data.db.RemoteDeviceEntity
import com.zero.universalir.feature.settings.BackupData
import com.zero.universalir.feature.settings.RemoteBackup
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备与按键 JSON 备份往返、Room 事务原子性、旧版无按键 Flipper 备份兼容测试。
 */
class RemoteBackupTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `modern round-trip preserves flipper buttons and ac state atomically`() = runTest {
        val sourceDao = FakeRemoteDao()
        val tvId = sourceDao.insertDevice(
            RemoteDeviceEntity(
                name = "客厅电视",
                room = "客厅",
                type = "TV",
                brand = "Haier",
                model = "Haier_L42C1180",
                libraryFileId = "flipper_TVs_Haier_Haier_L42C1180",
                boundSignalName = "Power",
            )
        )
        // 按乱序插入，验证导出/恢复严格按 sortOrder 还原且保留 null signalName 与自定义 label
        sourceDao.insertButtons(
            listOf(
                DeviceButtonEntity(deviceId = tvId, label = "Vol+", signalName = "Vol_up", sortOrder = 2),
                DeviceButtonEntity(deviceId = tvId, label = "电源", signalName = "Power", sortOrder = 0),
                DeviceButtonEntity(deviceId = tvId, label = "自定义键", signalName = null, sortOrder = 1),
                DeviceButtonEntity(deviceId = tvId, label = "Mute", signalName = "Mute", sortOrder = 3),
            )
        )
        sourceDao.insertDevice(
            RemoteDeviceEntity(
                name = "卧室空调",
                room = "卧室",
                type = "AC",
                brand = "GREE",
                model = "1180",
                libraryFileId = "smartir_climate_1180",
                boundSignalName = null,
                acPower = true,
                acMode = "cool",
                acFan = "low",
                acTemp = 26,
            )
        )

        val exported = RemoteBackup.exportJson(sourceDao)
        assertEquals(1, sourceDao.exportTransactions)
        assertTrue(exported.contains("\"version\":2"))
        assertTrue(exported.contains("\"buttons\""))

        // 预先写入一台设备使导入设备分配新 id，验证 button.deviceId 正确重绑定而不是沿用旧 id
        val targetDao = FakeRemoteDao()
        val preExistingId = targetDao.insertDevice(
            RemoteDeviceEntity(name = "既有设备", type = "FAN")
        )

        val importedCount = RemoteBackup.importJson(exported, targetDao) { emptyList() }
        assertEquals(2, importedCount)
        assertEquals(1, targetDao.importTransactions)

        val all = targetDao.allDevices()
        assertEquals(3, all.size)

        val restoredTv = all.first { it.name == "客厅电视" }
        assertTrue(restoredTv.id != preExistingId)
        assertEquals("客厅", restoredTv.room)
        assertEquals("TV", restoredTv.type)
        assertEquals("Haier", restoredTv.brand)
        assertEquals("Haier_L42C1180", restoredTv.model)
        assertEquals("flipper_TVs_Haier_Haier_L42C1180", restoredTv.libraryFileId)
        assertEquals("Power", restoredTv.boundSignalName)

        val restoredButtons = targetDao.buttonsFlow(restoredTv.id).first()
        assertEquals(4, restoredButtons.size)
        assertTrue(restoredButtons.all { it.deviceId == restoredTv.id && it.id > 0 })
        assertEquals(listOf("电源", "自定义键", "Vol+", "Mute"), restoredButtons.map { it.label })
        assertEquals(listOf("Power", null, "Vol_up", "Mute"), restoredButtons.map { it.signalName })
        assertEquals(listOf(0, 1, 2, 3), restoredButtons.map { it.sortOrder })

        val restoredAc = all.first { it.name == "卧室空调" }
        assertTrue(restoredAc.acPower)
        assertEquals("cool", restoredAc.acMode)
        assertEquals("low", restoredAc.acFan)
        assertEquals(26, restoredAc.acTemp)
        assertNull(restoredAc.boundSignalName)
        assertTrue(targetDao.buttonsFlow(restoredAc.id).first().isEmpty())

        // 清空并导入到干净库后再导出，BackupData 结构完全等价
        val cleanDao = FakeRemoteDao()
        RemoteBackup.importJson(exported, cleanDao) { emptyList() }
        val reExported = RemoteBackup.exportJson(cleanDao)
        assertEquals(
            json.decodeFromString(BackupData.serializer(), exported),
            json.decodeFromString(BackupData.serializer(), reExported),
        )
    }

    @Test
    fun `mid-batch import failure rolls back entire transaction`() = runTest {
        val dao = FakeRemoteDao()
        val existingId = dao.insertDevice(RemoteDeviceEntity(name = "既有台灯", type = "LIGHT"))
        dao.insertButtons(listOf(DeviceButtonEntity(deviceId = existingId, label = "Power", signalName = "Power", sortOrder = 0)))
        dao.failOnDeviceInsertCall = 2 // 既有台灯(1) 之后，导入第 1 台成功，导入第 2 台失败

        val backupJson = """
            {
              "version": 2,
              "devices": [
                {
                  "name": "设备一",
                  "type": "TV",
                  "buttons": [{"label": "Power", "signalName": "Power", "sortOrder": 0}]
                },
                {
                  "name": "设备二",
                  "type": "BOX",
                  "buttons": [{"label": "Menu", "signalName": "Menu", "sortOrder": 0}]
                }
              ]
            }
        """.trimIndent()

        var failed = false
        try {
            RemoteBackup.importJson(backupJson, dao) { emptyList() }
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(1, dao.allDevices().size)
        assertEquals("既有台灯", dao.allDevices().single().name)
        assertEquals(1, dao.allButtons().size)
        assertEquals(existingId, dao.allButtons().single().deviceId)
    }

    @Test
    fun `legacy v1 backup without version or buttons restores flipper buttons`() = runTest {
        // 旧版 buildBackup() 在 version=1 等于默认值时会省略 version 且无 buttons 字段
        val legacyJson = """
            {
              "devices": [
                {
                  "name": "客厅电视",
                  "room": "客厅",
                  "type": "TV",
                  "brand": "Sony",
                  "model": "Bravia",
                  "libraryFileId": "flipper_TVs_Sony_Sony_Bravia",
                  "boundSignalName": "Power_on"
                }
              ]
            }
        """.trimIndent()

        val dao = FakeRemoteDao()
        val count = RemoteBackup.importJson(legacyJson, dao) { id ->
            if (id == "flipper_TVs_Sony_Sony_Bravia") {
                listOf("Power", "Power_on", "Vol+", "Vol-", "Mute")
            } else {
                emptyList()
            }
        }
        assertEquals(1, count)

        val device = dao.allDevices().single()
        val buttons = dao.buttonsFlow(device.id).first()
        // boundSignalName 提至 sortOrder=0，与 AddDeviceViewModel.save() 一致
        assertEquals(listOf("Power_on", "Power", "Vol+", "Vol-", "Mute"), buttons.map { it.label })
        assertEquals(buttons.map { it.label }, buttons.map { it.signalName })
        assertEquals(listOf(0, 1, 2, 3, 4), buttons.map { it.sortOrder })
    }

    @Test
    fun `legacy explicit v1 empty buttons fallback caps at 80 and promotes bound signal`() = runTest {
        val legacyJson = """
            {
              "version": 1,
              "devices": [
                {
                  "name": "全键遥控",
                  "type": "BOX",
                  "libraryFileId": "flipper_box_many",
                  "boundSignalName": "Sig_95",
                  "buttons": []
                }
              ]
            }
        """.trimIndent()

        val dao = FakeRemoteDao()
        val signals = (0 until 100).map { "Sig_$it" }
        RemoteBackup.importJson(legacyJson, dao) { signals }

        val device = dao.allDevices().single()
        val buttons = dao.buttonsFlow(device.id).first()
        assertEquals(RemoteBackup.MAX_RESTORED_BUTTONS, buttons.size)
        assertEquals("Sig_95", buttons.first().label)
        assertEquals(0, buttons.first().sortOrder)
        assertEquals(buttons.size, buttons.map { it.label }.distinct().size)
    }

    @Test
    fun `legacy buttonless flipper backup restores buttons from bundled asset`() = runTest {
        val indexFile = File("src/main/assets/codes/index.json")
        assertTrue("缺少内置码库索引：${indexFile.absolutePath}", indexFile.exists())
        val index = json.decodeFromString(
            CodeLibrary.LibraryIndex.serializer(),
            indexFile.readText(Charsets.UTF_8),
        )
        val entry = index.entries.first { it.kind == "flipper" }
        val assetFile = File("src/main/assets/codes/${entry.file}")
        assertTrue("缺少码表文件：${assetFile.absolutePath}", assetFile.exists())

        val source = FlipperSignalSource { id ->
            if (id != entry.id) return@FlipperSignalSource emptyList()
            val text = CodeLibrary.decodeAsset(assetFile.readBytes())
            FlipperIrParser().parse(text)
                .filter { FlipperIrParser.render(it) != null }
                .map { it.name.ifBlank { "信号" } }
                .distinct()
        }

        val legacyJson = """
            {
              "version": 1,
              "devices": [
                {
                  "name": "旧备份电视",
                  "type": "TV",
                  "brand": "${entry.brand}",
                  "model": "${entry.model}",
                  "libraryFileId": "${entry.id}"
                }
              ]
            }
        """.trimIndent()

        val dao = FakeRemoteDao()
        assertEquals(1, RemoteBackup.importJson(legacyJson, dao, source))
        val buttons = dao.buttonsFlow(dao.allDevices().single().id).first()
        assertTrue(buttons.isNotEmpty())
        assertTrue(buttons.size <= RemoteBackup.MAX_RESTORED_BUTTONS)
    }

    @Test
    fun `legacy fallback handles ac, missing library, null bound signal, and loader failure cleanly`() = runTest {
        val legacyJson = """
            {
              "version": 1,
              "devices": [
                {"name": "空调", "type": "AC", "libraryFileId": "smartir_ac", "acPower": true, "acMode": "cool", "acTemp": 25},
                {"name": "无绑定信号电视", "type": "TV", "libraryFileId": "flipper_tv", "boundSignalName": "不存在"},
                {"name": "无码库设备", "type": "GENERIC"},
                {"name": "未知码库设备", "type": "FAN", "libraryFileId": "missing_id"},
                {"name": "坏码表设备", "type": "LIGHT", "libraryFileId": "broken_id"}
              ]
            }
        """.trimIndent()

        val dao = FakeRemoteDao()
        val count = RemoteBackup.importJson(legacyJson, dao) { id ->
            when (id) {
                "flipper_tv" -> listOf("Power", "Vol+")
                "broken_id" -> throw IOException("asset corrupted")
                else -> emptyList()
            }
        }
        assertEquals(5, count)

        val byName = dao.allDevices().associateBy { it.name }
        assertTrue(dao.buttonsFlow(byName.getValue("空调").id).first().isEmpty())
        assertEquals(
            listOf("Power", "Vol+"),
            dao.buttonsFlow(byName.getValue("无绑定信号电视").id).first().map { it.label },
        )
        assertTrue(dao.buttonsFlow(byName.getValue("无码库设备").id).first().isEmpty())
        assertTrue(dao.buttonsFlow(byName.getValue("未知码库设备").id).first().isEmpty())
        assertTrue(dao.buttonsFlow(byName.getValue("坏码表设备").id).first().isEmpty())
    }

    @Test
    fun `unknown json keys are tolerated and malformed json leaves dao untouched`() = runTest {
        val futureJson = """
            {
              "version": 99,
              "futureMeta": "ignored",
              "devices": [
                {
                  "name": "投影",
                  "type": "PROJECTOR",
                  "extraField": 123,
                  "buttons": [
                    {"label": "Power", "signalName": "Power", "sortOrder": 0, "color": "red"}
                  ]
                }
              ]
            }
        """.trimIndent()

        val dao = FakeRemoteDao()
        assertEquals(1, RemoteBackup.importJson(futureJson, dao) { emptyList() })
        assertEquals("Power", dao.buttonsFlow(dao.allDevices().single().id).first().single().label)

        var threw = false
        try {
            RemoteBackup.importJson("{broken json", dao) { emptyList() }
        } catch (_: SerializationException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(1, dao.allDevices().size)
    }

    /** 内存假 DAO：复用 RemoteDao 默认事务方法并模拟 SQLite 事务回滚。 */
    private class FakeRemoteDao : RemoteDao {
        private val devices = mutableListOf<RemoteDeviceEntity>()
        private val buttons = mutableListOf<DeviceButtonEntity>()
        private var nextDeviceId = 1L
        private var nextButtonId = 1L
        private var deviceInsertCalls = 0

        var failOnDeviceInsertCall: Int? = null
        var exportTransactions = 0
        var importTransactions = 0

        override fun devices(): Flow<List<RemoteDeviceEntity>> =
            flowOf(devices.sortedByDescending { it.createdAt })

        override fun deviceFlow(id: Long): Flow<RemoteDeviceEntity?> =
            flowOf(devices.firstOrNull { it.id == id })

        override suspend fun device(id: Long): RemoteDeviceEntity? =
            devices.firstOrNull { it.id == id }

        override suspend fun allDevices(): List<RemoteDeviceEntity> = devices.toList()

        override suspend fun insertDevice(d: RemoteDeviceEntity): Long {
            deviceInsertCalls++
            if (failOnDeviceInsertCall == deviceInsertCalls) {
                throw IllegalStateException("simulated insertDevice failure")
            }
            val id = nextDeviceId++
            devices += d.copy(id = id)
            return id
        }

        override suspend fun updateDevice(d: RemoteDeviceEntity) {
            val idx = devices.indexOfFirst { it.id == d.id }
            if (idx >= 0) devices[idx] = d
        }

        override suspend fun updateAcState(
            id: Long,
            acPower: Boolean,
            acMode: String?,
            acFan: String?,
            acTemp: Int?,
        ) {
            val idx = devices.indexOfFirst { it.id == id }
            if (idx >= 0) {
                devices[idx] = devices[idx].copy(
                    acPower = acPower,
                    acMode = acMode,
                    acFan = acFan,
                    acTemp = acTemp,
                )
            }
        }

        override suspend fun updateAcPower(id: Long, acPower: Boolean) {
            val idx = devices.indexOfFirst { it.id == id }
            if (idx >= 0) {
                devices[idx] = devices[idx].copy(acPower = acPower)
            }
        }

        override suspend fun deleteDevice(d: RemoteDeviceEntity) {
            devices.removeAll { it.id == d.id }
        }

        override fun buttonsFlow(deviceId: Long): Flow<List<DeviceButtonEntity>> =
            flowOf(buttons.filter { it.deviceId == deviceId }.sortedBy { it.sortOrder })

        override suspend fun allButtons(): List<DeviceButtonEntity> =
            buttons.sortedWith(compareBy({ it.deviceId }, { it.sortOrder }))

        override suspend fun insertButtons(buttons: List<DeviceButtonEntity>) {
            buttons.forEach { button ->
                this.buttons += button.copy(id = nextButtonId++)
            }
        }

        override suspend fun deleteButton(button: DeviceButtonEntity) {
            buttons.removeAll { it.id == button.id }
        }

        override suspend fun deleteButtonsOf(deviceId: Long) {
            buttons.removeAll { it.deviceId == deviceId }
        }

        override suspend fun allDevicesWithButtons(): List<DeviceWithButtons> {
            exportTransactions++
            return super.allDevicesWithButtons()
        }

        override suspend fun importDevicesWithButtons(items: List<DeviceWithButtons>): Int {
            importTransactions++
            val savedDevices = devices.toList()
            val savedButtons = buttons.toList()
            val savedNextDeviceId = nextDeviceId
            val savedNextButtonId = nextButtonId
            return try {
                super.importDevicesWithButtons(items)
            } catch (t: Throwable) {
                devices.clear()
                devices.addAll(savedDevices)
                buttons.clear()
                buttons.addAll(savedButtons)
                nextDeviceId = savedNextDeviceId
                nextButtonId = savedNextButtonId
                throw t
            }
        }
    }
}
