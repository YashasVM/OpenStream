package dev.openstream.app.deck

internal enum class DeckPage(val dial: Boolean = false, val bar: Boolean = true) {
    Empty(dial = true), Ready(dial = true), Live(dial = true), Tools, View, Sound, Mic, Lost(bar = false);

    /** Opened by the person on top of the session, and closed again the same way. */
    val sheet get() = this == Tools || this == View || this == Sound
}

/** What the person opened on top of the page the session asks for. */
internal enum class DeckSheet { None, Tools, View, Sound, Adjust }

/** The one place that decides which page the deck shows. */
internal fun deckPage(
    lost: Boolean,
    connected: Boolean,
    connecting: Boolean,
    micOnly: Boolean,
    hasComputer: Boolean,
    sheet: DeckSheet,
): DeckPage = when {
    lost -> DeckPage.Lost
    sheet == DeckSheet.Tools -> DeckPage.Tools
    sheet == DeckSheet.View -> DeckPage.View
    sheet == DeckSheet.Sound -> DeckPage.Sound
    micOnly -> DeckPage.Mic
    connected || sheet == DeckSheet.Adjust -> DeckPage.Live
    connecting || hasComputer -> DeckPage.Ready
    else -> DeckPage.Empty
}

internal data class DeckComputer(val id: String, val name: String, val detail: String, val available: Boolean)

internal enum class DeckMain(val text: String) {
    Setup("Set up OBS"), Connect("Connect"), Cancel("Cancel"), End("End stream")
}

/** Everything the deck draws, so a render with nothing new costs one comparison. */
internal data class DeckState(
    val page: DeckPage = DeckPage.Empty,
    val main: DeckMain = DeckMain.Connect,
    val mainEnabled: Boolean = false,
    /** 0 camera, 1 screen, 2 microphone only. */
    val source: Int = 0,
    val computers: List<DeckComputer> = emptyList(),
    val computer: Int = 0,
    val computerNote: String = "",
    val connected: Boolean = false,
    val lostName: String = "",
    val torch: Boolean = false,
    val torchAvailable: Boolean = false,
    val flipAvailable: Boolean = false,
    val frameAvailable: Boolean = false,
    val mirror: Boolean = false,
    val rotation: String = "Rotate",
    val grid: Boolean = false,
    val center: Boolean = false,
    val safeZone: String = "Safe zone",
    val stayOn: Boolean = false,
    val aeLock: Boolean = false,
    val aeLockAvailable: Boolean = false,
    val cameraOn: Boolean = true,
    val muted: Boolean = false,
    val rumbleCut: Boolean = false,
    val limiter: Boolean = false,
    val input: String = "Auto",
)

internal interface DeckActions {
    fun onMain(action: DeckMain)
    fun onSheet(sheet: DeckSheet)
    fun onSource(source: Int)
    fun onComputer(index: Int)
    fun onTool(tool: DeckTool)
    fun onInput()
    fun onMute(on: Boolean)
    fun onRumbleCut(on: Boolean)
    fun onLimiter(on: Boolean)
    fun onStopTrying()
    fun onPickAnother()
    fun onTuck(tucked: Boolean)
    fun onTouched()
}

internal enum class DeckTool { Torch, Flip, Mirror, Rotate, Grid, Center, SafeZone, StayOn, BlackOut, AeLock, Reset, Adjust }
