package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SetupStepsTest {
    @Test
    fun `a phone with everything on is set up, on the main screen where nothing provides the background screen`() {
        val view = STEPS.evaluate(SET_UP)
        assertNull(view.current)
        assertEquals(
            listOf(
                StepView(SetupStep.WIFI, StepStatus.DONE),
                StepView(SetupStep.DEVELOPER_OPTIONS, StepStatus.DONE),
                StepView(SetupStep.WIRELESS_DEBUGGING, StepStatus.DONE),
                StepView(SetupStep.PAIRING, StepStatus.DONE),
                StepView(SetupStep.HELPER, StepStatus.DONE),
                StepView(SetupStep.PERMISSION, StepStatus.NOT_NEEDED),
                StepView(SetupStep.ACCESSIBILITY, StepStatus.DONE),
                StepView(SetupStep.BACKGROUND_SCREEN, StepStatus.NOT_NEEDED),
            ),
            view.steps,
        )
        assertEquals(SetupMode.MAIN_SCREEN, view.mode)
        assertNull(view.modeReason)
    }

    @Test
    fun `from scratch the first step is Wi-Fi, and each step says what it needs`() {
        val scratch =
            NO_HELPER.copy(
                wifi = false,
                developerOptions = DeveloperOptionsRead.OFF,
                wirelessDebugging = false,
                notPaired = NotPairedReason.NEVER_PAIRED,
                accessibilityListed = false,
                accessibilityConnected = false,
            )
        val view = STEPS.evaluate(scratch)
        assertEquals(
            listOf(
                StepView(SetupStep.WIFI, StepStatus.TODO, SetupIssue.NO_WIFI, listOf(SetupAction.OPEN_WIFI_SETTINGS)),
                StepView(
                    SetupStep.DEVELOPER_OPTIONS,
                    StepStatus.TODO,
                    SetupIssue.DEVELOPER_OPTIONS_OFF,
                    listOf(SetupAction.OPEN_DEVICE_INFO),
                ),
                StepView(
                    SetupStep.WIRELESS_DEBUGGING,
                    StepStatus.TODO,
                    SetupIssue.WIRELESS_DEBUGGING_OFF,
                    listOf(SetupAction.OPEN_DEVELOPER_OPTIONS),
                ),
                StepView(SetupStep.PAIRING, StepStatus.TODO, SetupIssue.NOT_PAIRED, listOf(SetupAction.START_PAIRING)),
                StepView(SetupStep.HELPER, StepStatus.TODO),
                StepView(SetupStep.PERMISSION, StepStatus.TODO),
                StepView(
                    SetupStep.ACCESSIBILITY,
                    StepStatus.TODO,
                    SetupIssue.ACCESSIBILITY_OFF_RESTRICTED,
                    listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS, SetupAction.OPEN_APP_INFO),
                ),
                StepView(SetupStep.BACKGROUND_SCREEN, StepStatus.NOT_NEEDED),
            ),
            view.steps,
        )
        assertEquals(SetupStep.WIFI, view.current?.step)
    }

    /** Each way to launch a helper, missing alone. */
    private val missing =
        listOf(
            "wifi" to NO_HELPER.copy(wifi = false),
            "developer options" to NO_HELPER.copy(developerOptions = DeveloperOptionsRead.OFF),
            "wireless debugging" to NO_HELPER.copy(wirelessDebugging = false),
            "pairing" to NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED),
        )

    @Test
    fun `without a helper the first missing way to launch one is the current step`() {
        val expected =
            listOf(SetupStep.WIFI, SetupStep.DEVELOPER_OPTIONS, SetupStep.WIRELESS_DEBUGGING, SetupStep.PAIRING)
        assertRows(
            missing.zip(expected) { (label, facts), step ->
                Triple(label, STEPS.evaluate(facts).current?.let { it.step to it.status }, step to StepStatus.TODO)
            },
        )
    }

    @Test
    fun `while a helper runs the ways to launch one are not needed, so the setup is done`() {
        assertRows(
            missing.map { (label, facts) ->
                val running = STEPS.evaluate(facts.copy(helperConnected = true))
                Triple(label, running.current to running.steps.count { it.status == StepStatus.NOT_NEEDED }, null to 3)
            },
        )
    }

    @Test
    fun `the current step is the first that holds the setup up, not a later one`() {
        val view =
            STEPS.evaluate(
                NO_HELPER.copy(developerOptions = DeveloperOptionsRead.OFF, accessibilityListed = false),
            )
        assertEquals(SetupStep.DEVELOPER_OPTIONS, view.current?.step)
    }

    @Test
    fun `a working step holds the setup up too`() {
        assertEquals(
            SetupStep.HELPER to StepStatus.WORKING,
            STEPS.evaluate(NO_HELPER).current?.let {
                it.step to
                    it.status
            },
        )
    }

    @Test
    fun `wireless debugging that cannot be read is unknown and does not hold the setup up`() {
        val facts = SET_UP.copy(wirelessDebugging = null, helperConnected = false)
        val view = STEPS.evaluate(facts)
        assertEquals(
            StepView(
                SetupStep.WIRELESS_DEBUGGING,
                StepStatus.UNKNOWN,
                SetupIssue.WIRELESS_DEBUGGING_UNREADABLE,
                listOf(SetupAction.OPEN_DEVELOPER_OPTIONS),
            ),
            view.steps[2],
        )
        assertEquals(SetupStep.HELPER, view.current?.step)
        assertEquals(
            StepView(SetupStep.WIRELESS_DEBUGGING, StepStatus.NOT_NEEDED),
            facts.copy(helperConnected = true).step(SetupStep.WIRELESS_DEBUGGING),
        )
    }

    @Test
    fun `Wi-Fi not answered yet is in progress, with nothing to do, and holds the setup up`() {
        val facts = NO_HELPER.copy(wifi = null, wifiPending = true, developerOptions = DeveloperOptionsRead.OFF)
        assertEquals(StepView(SetupStep.WIFI, StepStatus.WORKING), facts.step(SetupStep.WIFI))
        assertEquals(SetupStep.WIFI, STEPS.evaluate(facts).current?.step)
        assertEquals(
            StepView(SetupStep.WIFI, StepStatus.NOT_NEEDED),
            facts.copy(helperConnected = true).step(SetupStep.WIFI),
        )
    }

    @Test
    fun `Wi-Fi unknown with no answer coming is unknown, and holds nothing up`() {
        val facts = NO_HELPER.copy(wifi = null, wifiPending = false, developerOptions = DeveloperOptionsRead.OFF)
        assertEquals(StepView(SetupStep.WIFI, StepStatus.UNKNOWN), facts.step(SetupStep.WIFI))
        assertEquals(SetupStep.DEVELOPER_OPTIONS, STEPS.evaluate(facts).current?.step)
    }

    @Test
    fun `a replaced identity asks for a pairing in its own words`() {
        val facts = NO_HELPER.copy(notPaired = NotPairedReason.IDENTITY_REPLACED)
        assertEquals(
            StepView(
                SetupStep.PAIRING,
                StepStatus.TODO,
                SetupIssue.IDENTITY_REPLACED,
                listOf(SetupAction.START_PAIRING),
            ),
            facts.step(SetupStep.PAIRING),
        )
        assertEquals(StepView(SetupStep.HELPER, StepStatus.TODO), facts.step(SetupStep.HELPER))
    }

    @Test
    fun `a code being paired with is in progress, with nothing to do, and holds the setup up`() {
        val rows =
            NotPairedReason.entries.map { reason ->
                val facts =
                    NO_HELPER.copy(
                        notPaired = reason,
                        pairing = PairingState(PairingStage.PAIRING, PairingProblem.TIMEOUT),
                    )
                val view = STEPS.evaluate(facts)
                Triple(reason.name, view.current, StepView(SetupStep.PAIRING, StepStatus.WORKING))
            }
        assertRows(rows)
    }

    @Test
    fun `the last try's problem is said on the pairing step, over why there is no pairing, with pairing again`() {
        val expected =
            mapOf(
                PairingProblem.NO_SERVICE to SetupIssue.PAIRING_NO_SERVICE,
                PairingProblem.UNREACHABLE to SetupIssue.PAIRING_UNREACHABLE,
                PairingProblem.REJECTED to SetupIssue.PAIRING_REJECTED,
                PairingProblem.WRONG_CODE to SetupIssue.PAIRING_WRONG_CODE,
                PairingProblem.TIMEOUT to SetupIssue.PAIRING_TIMEOUT,
                PairingProblem.ERROR to SetupIssue.PAIRING_ERROR,
                PairingProblem.KEY_STORE_FAILED to SetupIssue.PAIRING_KEY_STORE_FAILED,
            )
        assertEquals(PairingProblem.entries.toSet(), expected.keys)
        val rows =
            expected.flatMap { (problem, issue) ->
                PairingStage.entries.filter { it != PairingStage.PAIRING }.flatMap { stage ->
                    NotPairedReason.entries.map { reason ->
                        val facts = NO_HELPER.copy(notPaired = reason, pairing = PairingState(stage, problem))
                        Triple(
                            "$problem $stage $reason",
                            facts.step(SetupStep.PAIRING),
                            StepView(SetupStep.PAIRING, StepStatus.TODO, issue, listOf(SetupAction.START_PAIRING)),
                        )
                    }
                }
            }
        assertRows(rows)
    }

    @Test
    fun `a search under way with no problem asks for the pairing still`() {
        val facts =
            NO_HELPER.copy(
                notPaired = NotPairedReason.NEVER_PAIRED,
                pairing = PairingState(PairingStage.SEARCHING, null),
            )
        assertEquals(
            StepView(SetupStep.PAIRING, StepStatus.TODO, SetupIssue.NOT_PAIRED, listOf(SetupAction.START_PAIRING)),
            facts.step(SetupStep.PAIRING),
        )
    }

    @Test
    fun `once paired, or with a helper running, what the last pairing left is not shown`() {
        // While the user pairs again, step 3 shows it: RePairingStepTest.
        val states = (PairingProblem.entries + null).map { PairingState(PairingStage.IDLE, it) }
        val rows =
            states.flatMap { state ->
                listOf(
                    Triple(
                        "paired $state",
                        SET_UP.copy(pairing = state).step(SetupStep.PAIRING),
                        StepView(SetupStep.PAIRING, StepStatus.DONE),
                    ),
                    Triple(
                        "running $state",
                        SET_UP.copy(notPaired = NotPairedReason.NEVER_PAIRED, pairing = state).step(SetupStep.PAIRING),
                        StepView(SetupStep.PAIRING, StepStatus.NOT_NEEDED),
                    ),
                )
            }
        assertRows(rows)
    }

    @Test
    fun `the pairing panel shows while the pairing step is the current one, busy only while a code pairs`() {
        val notPaired = NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED)
        val rows =
            listOf(
                Triple("not paired", STEPS.evaluate(notPaired).pairing, PairingView(busy = false)),
                Triple(
                    "replaced",
                    STEPS.evaluate(notPaired.copy(notPaired = NotPairedReason.IDENTITY_REPLACED)).pairing,
                    PairingView(busy = false),
                ),
                Triple(
                    "pairing",
                    STEPS.evaluate(notPaired.copy(pairing = PairingState(PairingStage.PAIRING, null))).pairing,
                    PairingView(busy = true),
                ),
                Triple("earlier step missing", STEPS.evaluate(notPaired.copy(wirelessDebugging = false)).pairing, null),
                Triple("paired", STEPS.evaluate(NO_HELPER).pairing, null),
                Triple("helper running", STEPS.evaluate(notPaired.copy(helperConnected = true)).pairing, null),
                Triple("below Android 14", STEPS.evaluate(notPaired.copy(sdk = 33)).pairing, null),
            )
        assertRows(rows)
    }

    @Test
    fun `what keeps the pairing notification from showing is said once the user went to pair`() {
        val notPaired = NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED)
        val off =
            PairingView(false, SetupIssue.PAIRING_NOTIFICATIONS_OFF, listOf(SetupAction.OPEN_NOTIFICATION_SETTINGS))
        val channelOff = PairingView(false, SetupIssue.PAIRING_CHANNEL_OFF, listOf(SetupAction.OPEN_CHANNEL_SETTINGS))
        val quiet = PairingView(false, SetupIssue.PAIRING_CHANNEL_QUIET, listOf(SetupAction.OPEN_CHANNEL_SETTINGS))
        // Under way, where it cannot show, the step asks to turn it on, and the panel is the way left.
        val first = PairingView(false, null, emptyList(), withoutNotifications = true)
        val underWay =
            listOf(PairingState(PairingStage.SEARCHING, null), PairingState(PairingStage.PAIRING, null)).flatMap {
                val facts = notPaired.copy(pairing = it)
                val busy = it.stage == PairingStage.PAIRING
                listOf(
                    Triple("$it off", facts.copy(notificationsOn = false), first.copy(busy = busy)),
                    Triple("$it channel off", facts.copy(pairingChannelOff = true), first.copy(busy = busy)),
                    Triple("$it quiet", facts.copy(pairingChannelQuiet = true), quiet.copy(busy = busy)),
                    Triple(
                        "$it off and quiet",
                        facts.copy(notificationsOn = false, pairingChannelQuiet = true),
                        first.copy(busy = busy),
                    ),
                    Triple("$it on", facts, PairingView(busy)),
                )
            }
        // A problem from before: said on the panel, the step as it was (it asks once the user goes to pair).
        val before = notPaired.copy(pairing = PairingState(PairingStage.IDLE, PairingProblem.NO_SERVICE))
        val rows =
            underWay +
                listOf(
                    Triple("a problem kept, off", before.copy(notificationsOn = false), off),
                    Triple("a problem kept, channel off", before.copy(pairingChannelOff = true), channelOff),
                    Triple(
                        "a problem kept, off and channel off",
                        before.copy(notificationsOn = false, pairingChannelOff = true),
                        off,
                    ),
                    Triple("a problem kept, quiet", before.copy(pairingChannelQuiet = true), quiet),
                    Triple("not yet, off", notPaired.copy(notificationsOn = false), PairingView(false)),
                    Triple("not yet, channel off", notPaired.copy(pairingChannelOff = true), PairingView(false)),
                    Triple("not yet, quiet", notPaired.copy(pairingChannelQuiet = true), PairingView(false)),
                )
        assertRows(rows.map { (label, facts, want) -> Triple(label, STEPS.evaluate(facts).pairing, want) })
    }

    @Test
    fun `a code that is no code has nothing to do on a step`() {
        assertEquals(emptyList<SetupAction>(), actions(SetupIssue.PAIRING_CODE_INVALID))
    }

    @Test
    fun `below Android 14 only accessibility is part of the setup, on the main screen`() {
        val scratch =
            NO_HELPER.copy(
                wifi = false,
                developerOptions = DeveloperOptionsRead.OFF,
                wirelessDebugging = false,
                notPaired = NotPairedReason.NEVER_PAIRED,
                accessibilityListed = false,
                capability = SurfaceCapability.Available(false),
            )
        val rows =
            listOf(30, 31, 32, 33).flatMap { sdk ->
                val view = STEPS.evaluate(scratch.copy(sdk = sdk))
                val issue =
                    if (sdk >=
                        RESTRICTED_SETTINGS_SDK
                    ) {
                        SetupIssue.ACCESSIBILITY_OFF_RESTRICTED
                    } else {
                        SetupIssue.ACCESSIBILITY_OFF
                    }
                listOf(
                    Triple(
                        "$sdk steps",
                        view.steps.filter { it.status != StepStatus.NOT_NEEDED }.map {
                            it.step to
                                it.issue
                        },
                        listOf(SetupStep.ACCESSIBILITY to issue),
                    ),
                    Triple("$sdk mode", view.mode to view.modeReason, SetupMode.MAIN_SCREEN to ModeReason.API_TOO_OLD),
                    Triple("$sdk done", STEPS.evaluate(SET_UP.copy(sdk = sdk, helperConnected = false)).current, null),
                )
            }
        assertRows(rows)
    }

    @Test
    fun `from Android 14 the whole setup applies`() {
        val view = STEPS.evaluate(NO_HELPER.copy(sdk = BACKGROUND_SCREEN_SDK, wifi = false))
        assertEquals(SetupStep.WIFI, view.current?.step)
    }

    @Test
    fun `the background screen step and the mode follow the capability`() {
        fun unavailable(reason: SurfaceUnavailableReason) = SurfaceCapability.Unavailable(reason, "detail")

        fun expect(
            status: StepStatus,
            issue: SetupIssue? = null,
            mode: SetupMode = SetupMode.MAIN_SCREEN,
            reason: ModeReason? = null,
        ) = Triple(StepView(SetupStep.BACKGROUND_SCREEN, status, issue), mode, reason)
        val rows =
            listOf(
                Triple("unknown", SurfaceCapability.Unknown, expect(StepStatus.WORKING)),
                Triple(
                    "available",
                    SurfaceCapability.Available(true),
                    expect(StepStatus.DONE, mode = SetupMode.BACKGROUND_SCREEN),
                ),
                Triple(
                    "too old",
                    unavailable(SurfaceUnavailableReason.API_TOO_OLD),
                    expect(StepStatus.NOT_NEEDED, reason = ModeReason.API_TOO_OLD),
                ),
                Triple(
                    "in use",
                    unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY),
                    expect(StepStatus.WORKING, SetupIssue.BACKGROUND_SCREEN_IN_USE),
                ),
                Triple(
                    "probe",
                    unavailable(SurfaceUnavailableReason.PROBE_FAILED),
                    expect(
                        StepStatus.DONE,
                        SetupIssue.BACKGROUND_SCREEN_PROBE_FAILED,
                        reason = ModeReason.PROBE_FAILED,
                    ),
                ),
                Triple(
                    "create",
                    unavailable(SurfaceUnavailableReason.CREATE_FAILED),
                    expect(
                        StepStatus.DONE,
                        SetupIssue.BACKGROUND_SCREEN_CREATE_FAILED,
                        reason = ModeReason.CREATE_FAILED,
                    ),
                ),
            )
        assertRows(
            rows.map { (label, capability, expected) ->
                val view = STEPS.evaluate(SET_UP.copy(capability = capability))
                Triple(label, Triple(view.steps.last(), view.mode, view.modeReason), expected)
            },
        )
    }

    @Test
    fun `the setup tunables are validated`() {
        val max = SetupConfig.MAX_WAIT_MS
        SetupConfig(
            unauthorizedRepeats = 1,
            wifiAnswerMs = 1,
            keepWatchingMs = 0,
            pairingSearchMs = 1,
            pairingPortWaitMs = 1,
            replyBudgetMs = 1,
            pairedNoticeMs = 1,
            pairingNoticeMs = 1,
        )
        SetupConfig(
            unauthorizedRepeats = SetupConfig.MAX_REPEATS,
            wifiAnswerMs = max,
            keepWatchingMs = max,
            pairingSearchMs = SetupConfig.MAX_SEARCH_MS,
            pairingPortWaitMs = max,
            replyBudgetMs = SetupConfig.MAX_REPLY_MS,
            pairedNoticeMs = max,
            pairingNoticeMs = max,
        )
        val wrong =
            listOf(
                "repeats 0" to { SetupConfig(unauthorizedRepeats = 0) },
                "repeats over" to { SetupConfig(unauthorizedRepeats = SetupConfig.MAX_REPEATS + 1) },
                "wifi 0" to { SetupConfig(wifiAnswerMs = 0) },
                "wifi over" to { SetupConfig(wifiAnswerMs = max + 1) },
                "watching below 0" to { SetupConfig(keepWatchingMs = -1) },
                "watching over" to { SetupConfig(keepWatchingMs = max + 1) },
                "search 0" to { SetupConfig(pairingSearchMs = 0) },
                "search over" to { SetupConfig(pairingSearchMs = SetupConfig.MAX_SEARCH_MS + 1) },
                "port wait 0" to { SetupConfig(pairingPortWaitMs = 0) },
                "port wait over" to { SetupConfig(pairingPortWaitMs = max + 1) },
                "reply budget 0" to { SetupConfig(replyBudgetMs = 0) },
                "reply budget over" to { SetupConfig(replyBudgetMs = SetupConfig.MAX_REPLY_MS + 1) },
                "paired notice 0" to { SetupConfig(pairedNoticeMs = 0) },
                "paired notice over" to { SetupConfig(pairedNoticeMs = max + 1) },
                "pairing notice 0" to { SetupConfig(pairingNoticeMs = 0) },
                "pairing notice over" to { SetupConfig(pairingNoticeMs = max + 1) },
            )
        assertRows(
            wrong.map { (label, make) ->
                Triple(label, runCatching(make).exceptionOrNull() is IllegalArgumentException, true)
            },
        )
    }

    @Test
    fun `the accessibility tunables are validated`() {
        val max = SetupConfig.MAX_WAIT_MS
        SetupConfig(
            a11yConnectTimeoutMs = 1,
            a11yRepairAttempts = 1,
            a11yRepairGapMs = 1,
            a11yRepairBackoffMs = 1,
            a11yStuckGraceMs = 1,
            a11yRepairLimit = 1,
            a11yRepairWindowMs = 1,
        )
        SetupConfig(
            a11yConnectTimeoutMs = max,
            a11yRepairAttempts = SetupConfig.MAX_REPAIRS,
            a11yRepairGapMs = max,
            a11yRepairBackoffMs = max,
            a11yStuckGraceMs = max,
            a11yRepairLimit = SetupConfig.MAX_REPAIR_LIMIT,
            a11yRepairWindowMs = SetupConfig.MAX_REPAIR_WINDOW_MS,
        )
        val wrong =
            listOf(
                "connect 0" to { SetupConfig(a11yConnectTimeoutMs = 0) },
                "connect over" to { SetupConfig(a11yConnectTimeoutMs = max + 1) },
                "repairs 0" to { SetupConfig(a11yRepairAttempts = 0) },
                "repairs over" to { SetupConfig(a11yRepairAttempts = SetupConfig.MAX_REPAIRS + 1) },
                "repair gap 0" to { SetupConfig(a11yRepairGapMs = 0) },
                "repair gap over" to { SetupConfig(a11yRepairGapMs = max + 1) },
                "repair backoff 0" to { SetupConfig(a11yRepairBackoffMs = 0) },
                "repair backoff over" to { SetupConfig(a11yRepairBackoffMs = max + 1) },
                "stuck grace 0" to { SetupConfig(a11yStuckGraceMs = 0) },
                "stuck grace over" to { SetupConfig(a11yStuckGraceMs = max + 1) },
                "repair limit 0" to { SetupConfig(a11yRepairLimit = 0) },
                "repair limit over" to { SetupConfig(a11yRepairLimit = SetupConfig.MAX_REPAIR_LIMIT + 1) },
                "repair window 0" to { SetupConfig(a11yRepairWindowMs = 0) },
                "repair window over" to { SetupConfig(a11yRepairWindowMs = SetupConfig.MAX_REPAIR_WINDOW_MS + 1) },
            )
        assertRows(
            wrong.map { (label, make) ->
                Triple(label, runCatching(make).exceptionOrNull() is IllegalArgumentException, true)
            },
        )
    }
}
