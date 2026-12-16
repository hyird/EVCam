package io.github.hyird.evcam.permissions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AdbPermissionPatrolTest {
    @Test fun directRootIsReportedWithoutAKeyOrRestart() {
        val device = Device("0").apply { direct = true }
        assertTrue(device.checkRoot())
        assertTrue(device.messages.any { "已直连" in it && "UID=0" in it })
        assertFalse(device.messages.any { "未授权" in it })
        assertTrue(device.changes.isEmpty())
        assertFalse(device.connected)
    }

    @Test fun directSessionCanReadIdentityButDoesNotAuthorizeBackgroundChanges() {
        val device = Device("2000").apply {
            direct = true
            missing += AppPermission.CAMERA
        }
        assertFalse(device.checkRoot())
        val commandsAfterRootCheck = device.shellCommandsExecuted
        assertFalse(device.check())
        // Direct-handshake permission patrol must short-circuit before spawning shell commands.
        assertEquals(commandsAfterRootCheck, device.shellCommandsExecuted)
        assertTrue(device.changes.isEmpty())
        assertTrue(device.messages.any { "已直连" in it })
        assertFalse(device.connected)
    }

    @Test fun rootCheckInvokesVerifiedHookOnlyWhenRootIsConfirmed() {
        var hookRuns = 0
        val rootDevice = Device("0").apply { direct = true }
        assertTrue(rootDevice.checkRoot { hookRuns++ })
        assertEquals(1, hookRuns)

        val nonRootDevice = Device("2000").apply { direct = true }
        assertFalse(nonRootDevice.checkRoot { hookRuns++ })
        assertEquals(1, hookRuns)
    }

    @Test fun healthyPermissionsDoNotNeedAdb() {
        val device = Device().apply { authorized = false }
        assertTrue(device.check())
        assertTrue(device.changes.isEmpty())
    }

    @Test fun rootCheckVerifiesFreshIdentityWithoutGrantingPermissions() {
        val device = Device("2000", "0").apply {
            disconnect = true
            missing += AppPermission.CAMERA
        }
        assertTrue(device.checkRoot())
        assertEquals(listOf("root"), device.changes)
        assertFalse(device.connected)
    }

    @Test fun ordinaryShellCanRepairPermissionsWithoutRoot() {
        val device = Device("2000")
        device.missing += AppPermission.CAMERA
        assertTrue(device.check())
        assertEquals(listOf("pm grant --user 12 test.app android.permission.CAMERA"), device.changes)
        assertTrue(device.missing.isEmpty())
    }

    @Test fun onlyMissingAppPermissionsAreGrantedAndRechecked() {
        val device = Device("0", "0").apply {
            missing += AppPermission.OVERLAY
            applied = false
        }
        assertFalse(device.check())
        assertEquals(setOf(AppPermission.OVERLAY), device.missing)
        device.applied = true
        assertTrue(device.check())
        assertTrue(device.missing.isEmpty())
        assertTrue(device.changes.all { it == "appops set --user 12 test.app SYSTEM_ALERT_WINDOW allow" })
    }

    @Test fun unknownIdentityAndWrongUserNeverCauseChanges() {
        for (device in listOf(
            Device("uid=0"), Device("10191"), Device("2000").apply { matchingUser = false },
            Device("2000").apply { authorized = false },
        )) {
            device.missing += AppPermission.CAMERA
            assertFalse(device.check())
            assertTrue(device.changes.isEmpty())
        }
    }

    @Test fun losingAuthorizationOrUserDuringRestartFailsRootCheck() {
        for (device in listOf(
            Device("2000").apply { revokeOnRestart = true },
            Device("2000", "0").apply { changeUserOnRestart = true },
            Device("2000", "bad"),
        )) {
            device.missing += AppPermission.CAMERA
            assertFalse(device.checkRoot())
            assertFalse(device.connected)
            assertEquals(listOf("root"), device.changes)
        }
    }

    @Test fun mediaGrantMatchesAndroidVersionAndExcludesUnrelatedPermissions() {
        fun media(sdk: Int) = AdbPermissionGrantPlan.build("test.app", sdk, 12, setOf(AppPermission.MEDIA))
            .map { it.shellCommand.substringAfter("android.permission.") }
        assertEquals(listOf("READ_EXTERNAL_STORAGE"), media(30))
        assertEquals(listOf("READ_MEDIA_VIDEO", "READ_MEDIA_IMAGES"), media(33))
        assertEquals(listOf("READ_MEDIA_VIDEO", "READ_MEDIA_IMAGES", "READ_MEDIA_VISUAL_USER_SELECTED"), media(34))
    }

    @Test fun restoresSpecialPermissionsOnceAndPreservesOtherComponents() {
        val device = Device("2000").apply {
            services = "other.app/.Reader:test.app/.Other"
            missing += setOf(AppPermission.BATTERY, AppPermission.ACCESSIBILITY)
        }
        assertTrue(device.check())
        assertEquals("other.app/.Reader:test.app/.Other:test.app/test.app.Reader", device.services)
        assertTrue(device.missing.isEmpty())
        val changes = device.changes.toList()
        assertTrue(device.check())
        assertEquals(changes, device.changes)
    }

    @Test fun emptyServiceListIsDifferentFromMissingShellResponse() {
        for (response in listOf("null", "\n", "\r\n", "")) {
            val device = Device("0").apply {
                services = response
                missing += AppPermission.ACCESSIBILITY
            }
            assertEquals(response.isNotEmpty(), device.check())
            if (response.isEmpty()) assertTrue(device.changes.isEmpty())
            else assertEquals("test.app/test.app.Reader", device.services)
        }
    }

    @Test fun disabledSwitchDoesNotDuplicateShortComponentName() {
        val device = Device("0").apply {
            services = "test.app/.Reader"
            enabled = "0"
            missing += AppPermission.ACCESSIBILITY
        }
        assertTrue(device.check())
        assertEquals(listOf("settings --user 12 put secure accessibility_enabled 1"), device.changes)
    }

    @Test fun failedReadLeavesServicesUntouchedAndBatteryFailureIsRechecked() {
        val device = Device("0").apply {
            services = "Permission denied"
            missing += setOf(AppPermission.BATTERY, AppPermission.ACCESSIBILITY)
            applied = false
        }
        assertFalse(device.check())
        assertEquals(listOf("dumpsys deviceidle whitelist +test.app"), device.changes)
        assertEquals(setOf(AppPermission.BATTERY, AppPermission.ACCESSIBILITY), device.missing)
    }

    @Test fun fallsBackToAmWhenCmdActivityDoesNotReportCurrentUser() {
        val device = Device("2000").apply {
            cmdActivityUserSupported = false
            missing += AppPermission.CAMERA
        }
        assertTrue(device.check())
        assertEquals(listOf("pm grant --user 12 test.app android.permission.CAMERA"), device.changes)
        assertTrue(device.missing.isEmpty())
    }

    private class Device(vararg identities: String) : AdbShellConnection {
        val uids = ArrayDeque(identities.toList())
        val missing = mutableSetOf<AppPermission>()
        val changes = mutableListOf<String>()
        var services = "null"
        var enabled = "1"
        var applied = true
        var authorized = true
        var direct = false
        val messages = mutableListOf<String>()
        var matchingUser = true
        var cmdActivityUserSupported = true
        var disconnect = false
        var changeUserOnRestart = false
        var revokeOnRestart = false
        var connected = false
            private set
        var shellCommandsExecuted = 0
            private set

        fun check() = patrol().check()
        fun checkRoot(onRootVerified: (AdbShellConnection) -> Unit = {}) = patrol().checkRoot(onRootVerified)

        private fun patrol() = AdbPermissionPatrol(
            client = this,
            connect = {
                connected = authorized
                when {
                    !connected -> AdbHandshake.AUTH_REQUIRED
                    direct -> AdbHandshake.DIRECT
                    else -> AdbHandshake.AUTHENTICATED
                }
            },
            packageName = "test.app",
            appUid = 1212345,
            sdk = 30,
            missing = { missing.toSet() },
            grant = {
                check(connected)
                changes += it.shellCommand
                if (applied) missing.clear()
            },
            special = AdbSpecialPermissionGrantHandler("test.app", this, "test.app.Reader", {}, {}, {}, { false }),
            log = messages::add,
            pause = {},
        )

        override fun executeShellCommand(command: String): String {
            check(connected)
            shellCommandsExecuted++
            val put = "settings --user 12 put secure enabled_accessibility_services "
            if (command.startsWith(put)) {
                changes += command
                services = command.removePrefix(put).removeSurrounding("'")
                if (enabled == "1") missing.remove(AppPermission.ACCESSIBILITY)
                return ""
            }
            return when (command) {
                "dumpsys deviceidle whitelist +test.app" -> {
                    changes += command
                    if (applied) missing.remove(AppPermission.BATTERY)
                    ""
                }
                "settings --user 12 get secure enabled_accessibility_services" -> services
                "settings --user 12 get secure accessibility_enabled" -> enabled
                "settings --user 12 put secure accessibility_enabled 1" -> {
                    changes += command
                    enabled = "1"
                    missing.remove(AppPermission.ACCESSIBILITY)
                    ""
                }
                "id -u" -> uids.removeFirst()
                "cmd activity get-current-user" -> if (cmdActivityUserSupported) "12" else "Unknown command: get-current-user"
                "am get-current-user" -> "12"
                "cmd package list packages -U --user 12 test.app" ->
                    if (matchingUser) "package:test.app uid:1212345" else "package:test.app uid:12345"
                else -> error("Unexpected command $command")
            }
        }

        override fun requestRoot(): String {
            check(connected)
            changes += "root"
            connected = false
            if (revokeOnRestart) authorized = false
            if (changeUserOnRestart) matchingUser = false
            if (disconnect) throw IOException("restarting")
            return "restarting"
        }

        override fun close() { connected = false }
    }
}
