package com.wmwlwmwl.lumeterm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeSearchTest {
    @Test
    fun showsNoResultsOnlyWhenSearchingExistingServers() {
        assertTrue(homeSearchHasNoResults("prod", totalConnections = 3, visibleGroups = 0))
        assertFalse(homeSearchHasNoResults("", totalConnections = 3, visibleGroups = 0))
        assertFalse(homeSearchHasNoResults("prod", totalConnections = 0, visibleGroups = 0))
        assertFalse(homeSearchHasNoResults("prod", totalConnections = 3, visibleGroups = 1))
    }

    @Test
    fun serverSearchMatchesGroupName() {
        val conn = Connection(id = "1", name = "服务器", host = "10.0.0.1", username = "root", group = "分组1")
        assertTrue(connectionMatchesSearch(conn, "分组"))
        assertTrue(connectionMatchesSearch(conn, "服务器"))
        assertTrue(connectionMatchesSearch(conn, "10.0.0.1"))
        assertTrue(connectionMatchesSearch(conn, "root"))
        assertFalse(connectionMatchesSearch(conn, "不存在"))
    }

    @Test
    fun quickCommandSearchMatchesFolderAndKeepsHierarchy() {
        val command = QuickCommandNode.Command(QuickCommand(name = "deploy", command = "ls"), indexPath = listOf(0, 0))
        val folder = QuickCommandNode.Folder(path = "prod", name = "prod", children = listOf(command), indexPath = listOf(0))
        val byFolder = quickCommandSearchNodes(listOf(folder), "prod")
        assertEquals(2, byFolder.size)
        assertTrue(byFolder[0].node is QuickCommandNode.Folder)
        assertTrue(byFolder[1].node is QuickCommandNode.Command)

        val byCommand = quickCommandSearchNodes(listOf(folder), "deploy")
        assertEquals(2, byCommand.size)
        assertTrue(byCommand[0].node is QuickCommandNode.Folder)
        assertTrue(byCommand[1].node is QuickCommandNode.Command)
    }
}
