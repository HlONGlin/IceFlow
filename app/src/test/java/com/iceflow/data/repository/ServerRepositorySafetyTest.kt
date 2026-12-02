package com.iceflow.data.repository

import com.iceflow.data.model.Protocol
import com.iceflow.data.model.LocalGroup
import com.iceflow.data.model.ServerProfile
import com.iceflow.data.model.ServerStore
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerRepositorySafetyTest {
    @get:Rule val temp = TemporaryFolder()
    private fun node(name: String) = ServerProfile(name = name, protocol = Protocol.SOCKS, address = "localhost", port = 1080)

    @Test fun legacyAnyTlsOptionsAreMigratedAndPersisted() {
        val file = File(temp.root, "servers.json")
        val legacy = ServerProfile(
            name = "AnyTLS",
            protocol = Protocol.ANYTLS,
            address = "example.com",
            port = 443,
            password = "secret",
            protocolOptions = mapOf(
                "security" to "tls",
                "type" to "tcp",
                "headerType" to "none",
                "insecure" to "1",
            ),
        )
        file.writeText(Json { encodeDefaults = true }.encodeToString(ServerStore.serializer(), ServerStore(servers = listOf(legacy))))

        val repository = ServerRepository(file)
        val migrated = repository.store.value.servers.single()
        assertTrue(migrated.allowInsecure)
        assertTrue(migrated.protocolOptions.isEmpty())

        val persisted = Json.decodeFromString<ServerStore>(file.readText()).servers.single()
        assertTrue(persisted.allowInsecure)
        assertTrue(persisted.protocolOptions.isEmpty())
    }

    @Test fun damagedPrimaryRecoversPreviousCommittedDataAndCanSaveAgain() {
        val file = File(temp.root, "servers.json")
        val first = node("first")
        val repository = ServerRepository(file)
        repository.addServers(listOf(first))
        repository.addServers(listOf(node("second")))
        file.writeText("{broken")
        val recovered = ServerRepository(file)
        assertEquals(listOf(first), recovered.store.value.servers)
        assertNotNull(recovered.recoveryMessage)
        recovered.addServers(listOf(node("third")))
        assertEquals(listOf("first", "third"), ServerRepository(file).store.value.servers.map { it.name })
    }

    @Test fun unreadableFilesAreProtectedUntilAnExplicitRestore() {
        val file = File(temp.root, "servers.json").apply { writeText("broken primary") }
        val backup = File(file.path + ".bak").apply { writeText("broken backup") }
        val repository = ServerRepository(file)
        assertThrows(IllegalStateException::class.java) { repository.addServers(listOf(node("lost"))) }
        assertEquals("broken primary", file.readText())
        assertEquals("broken backup", backup.readText())
        repository.replace(ServerStore())
        assertTrue(ServerRepository(file).store.value.servers.isEmpty())
        assertEquals(2, temp.root.listFiles()!!.count { ".corrupt-" in it.name })
    }

    @Test fun failedDiskWriteDoesNotPublishUnsavedState() {
        val blockedParent = temp.newFile("not-a-directory")
        val repository = ServerRepository(File(blockedParent, "servers.json"))
        assertThrows(java.io.IOException::class.java) { repository.addServers(listOf(node("unsaved"))) }
        assertTrue(repository.store.value.servers.isEmpty())
    }

    @Test fun failedSelectionWriteCanRetryWithoutChangingSelection() {
        val file = File(temp.root, "servers.json")
        val first = node("first")
        val second = node("second")
        val repository = ServerRepository(file)
        repository.replace(ServerStore(servers = listOf(first, second), selectedId = first.id))
        val writeObstacle = temp.newFolder("servers.json.bak.tmp")
        val failure = CountDownLatch(1)
        val logger = Logger.getLogger(ServerRepository::class.java.name)
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                if (record.thrown is java.io.IOException) failure.countDown()
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        logger.addHandler(handler)
        try {
            repository.select(second.id)
            assertTrue("Expected a failed background write", failure.await(5, TimeUnit.SECONDS))
            assertEquals(second.id, repository.store.value.selectedId)
            assertEquals(first.id, Json.decodeFromString<ServerStore>(file.readText()).selectedId)

            assertTrue(writeObstacle.delete())
            repository.select(second.id)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var savedSelection = Json.decodeFromString<ServerStore>(file.readText()).selectedId
            while (savedSelection != second.id && System.nanoTime() < deadline) {
                Thread.sleep(10)
                savedSelection = Json.decodeFromString<ServerStore>(file.readText()).selectedId
            }
            assertEquals(second.id, savedSelection)
        } finally {
            logger.removeHandler(handler)
        }
    }

    @Test fun trafficUpdatesRetainConcurrentNodeEdits() {
        val repository = ServerRepository(File(temp.root, "servers.json"))
        val node = node("before")
        repository.addServers(listOf(node))
        repository.updateServer(node.copy(name = "after"))
        repository.addTraffic(node.id, 20, 40)
        val stored = ServerRepository(File(temp.root, "servers.json")).store.value.servers.single()
        assertEquals("after", stored.name)
        assertEquals(20L, stored.uploadBytes)
        assertEquals(40L, stored.downloadBytes)
    }

    @Test fun clipboardImportUsesCurrentLocalGroupAndCreatesOneWhenMissing() {
        val repository = ServerRepository(File(temp.root, "servers.json"))
        val current = LocalGroup(name = "当前分组")
        repository.replace(ServerStore(localGroups = listOf(current), selectedGroupId = current.id))

        val imported = repository.importServers(listOf(node("clipboard")), current.id)
        assertEquals(current.id, imported.id)
        assertEquals(current.id, repository.store.value.servers.single().groupId)

        val second = ServerRepository(File(temp.root, "second.json"))
        val created = second.importServers(listOf(node("first import")), null)
        assertEquals("新分组", created.name)
        assertEquals(created.id, second.store.value.selectedGroupId)
        assertEquals(created.id, second.store.value.servers.single().groupId)
    }

    @Test fun ungroupedNodesCanBeGroupedAndDeleted() {
        val repository = ServerRepository(File(temp.root, "servers.json"))
        repository.addServers(listOf(node("one"), node("two")))

        val grouped = repository.createGroupFromUngrouped("整理后")
        assertTrue(repository.store.value.servers.all { it.groupId == grouped.id })

        repository.addServers(listOf(node("orphan")))
        repository.deleteUngroupedServers()
        assertEquals(listOf("one", "two"), repository.store.value.servers.map { it.name })
    }
}
