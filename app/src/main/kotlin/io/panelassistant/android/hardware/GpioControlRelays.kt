package io.panelassistant.android.hardware

/** Reviewed board mappings for relays on the vendor `/dev/gpio_control` ioctl. */
object GpioControlRelays {
    /** Electron SMT97T: relay 1 is GPIO 4 and relay 2 is GPIO 5 (ha-integration #37). */
    val SMT97_GPIOS: List<Int> = listOf(4, 5)

    /**
     * ZX-SMT156: relay 1 (terminal IN1) is GPIO 3 and relay 2 (IN2) is GPIO 2, from the vendor's
     * "Smart Home Interface Call" document for this board and confirmed by an owner switching both relays.
     * GPIO 0 and 1 are the IO-1/IO-2 dry-contact lines on the same node; they are not relays.
     */
    val SMT156_GPIOS: List<Int> = listOf(3, 2)

    private data class Board(val gpios: List<Int>, val device: String, val buildPrefix: String)

    // Both boards report Build.DEVICE rk3566_t; only the build string names them (ZX-SMT97-R..., ZX-SMT156-R...).
    // The trailing hyphen keeps a ZX-SMT970 or ZX-SMT1560 build out. A mapping is honoured only on its own
    // board, so neither panel can drive the other's pins.
    private val BOARDS: List<Board> = listOf(
        Board(SMT97_GPIOS, "rk3566_t", "zx-smt97-"),
        Board(SMT156_GPIOS, "rk3566_t", "zx-smt156-"),
    )

    /** The mappings a shipped profile may declare. */
    val REVIEWED_GPIOS: Set<List<Int>> = BOARDS.mapTo(linkedSetOf()) { it.gpios }

    /** True when [gpios] is a reviewed mapping and the live [device] and [buildDisplay] are that board's. */
    fun boardMatches(gpios: List<Int>, device: String, buildDisplay: String): Boolean =
        BOARDS.any {
            it.gpios == gpios &&
                device.lowercase() == it.device &&
                buildDisplay.lowercase().startsWith(it.buildPrefix)
        }
}
