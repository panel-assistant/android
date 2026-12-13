package io.panelassistant.android.hardware

/** Reviewed board mappings for relays on the vendor `/dev/gpio_control` ioctl. */
object GpioControlRelays {
    /** Electron SMT97T: relay 1 is GPIO 4 and relay 2 is GPIO 5 (ha-integration #37). */
    val SMT97_GPIOS: List<Int> = listOf(4, 5)

    /** Zhicai / Electron SMT1019 & ZX-SMT156: relay 1 (IN1) is index 3 and relay 2 (IN2) is index 2. */
    val SMT_RELAY_GPIOS: List<Int> = listOf(3, 2)

    /** Zhicai / Electron SMT1019 & ZX-SMT156 digital IO-1 (0) and IO-2 (1), kept distinct from mains relays. */
    val SMT_DIGITAL_IO_GPIOS: List<Int> = listOf(0, 1)

    // Documented board identities. Trailing hyphens keep near-miss families (ZX-SMT970, ZX-SMT1560) out;
    // SMT1019 requires exact WF2489T rather than any substring containing wf2489.
    private const val RK3566_T_DEVICE = "rk3566_t"
    private const val SMT97_BUILD_PREFIX = "zx-smt97-"
    private const val SMT156_BUILD_PREFIX = "zx-smt156-"
    private const val SMT1019_DEVICE = "wf2489t"

    private val REVIEWED_PROFILE_MAPPINGS: Map<String, List<Int>> = mapOf(
        "zx-smt97" to SMT97_GPIOS,
        "smt1019" to SMT_RELAY_GPIOS,
        "zx-smt156" to SMT_RELAY_GPIOS,
    )

    /** True only when [gpios] is the exact reviewed mapping for the bundled [profileId]. */
    fun isReviewedForProfile(profileId: String, gpios: List<Int>): Boolean =
        REVIEWED_PROFILE_MAPPINGS[profileId] == gpios

    /**
     * True only when [gpios] is the reviewed mapping for the selected bundled [profileId] AND the live
     * [device] and [buildDisplay] match that profile's documented board identity.
     */
    fun boardMatches(profileId: String, gpios: List<Int>, device: String, buildDisplay: String): Boolean {
        if (!isReviewedForProfile(profileId, gpios)) return false
        val dev = device.lowercase()
        val display = buildDisplay.lowercase()
        return when (profileId) {
            "zx-smt97" -> dev == RK3566_T_DEVICE && display.startsWith(SMT97_BUILD_PREFIX)
            "zx-smt156" -> dev == RK3566_T_DEVICE && display.startsWith(SMT156_BUILD_PREFIX)
            "smt1019" -> dev == SMT1019_DEVICE
            else -> false
        }
    }
}
