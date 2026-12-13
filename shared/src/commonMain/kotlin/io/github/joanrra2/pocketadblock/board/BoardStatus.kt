package io.github.joanrra2.pocketadblock.board

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The parts of the board's GET /api/status that the app shows. Unknown fields are ignored. */
@Serializable
data class BoardStatus(
    val version: String = "",
    val edition: String = "",
    val hostname: String = "",
    val uptime: Long = 0,
    val defaultPassword: Boolean = false,
    val wifi: Wifi = Wifi(),
    val dns: Dns = Dns(),
    val blocklist: Blocklist = Blocklist(),
    val firmware: Firmware = Firmware(),
    /** The blocklist's automatic download. */
    val update: ListUpdate = ListUpdate(),
    /** The board's clock, unix seconds; 0 until NTP set it or before firmware 0.6. */
    val time: Long = 0,
    /** Why the board last started ("power on", "crash", ...); empty before firmware 0.6. */
    val lastRestart: String = "",
    /**
     * The chip's own temperature in tenths of a °C (firmware 0.7, chips with a sensor:
     * ESP32-C3, C6, S3); null on the classic ESP32 and older firmware. The die runs
     * warmer than the room.
     */
    val chipTempC10: Int? = null,
) {
    /**
     * The firmware is [major].[minor] or newer. A pre-release ("0.8.0-dev") counts as its
     * own number; an unreadable version counts as old.
     */
    fun firmwareAtLeast(major: Int, minor: Int): Boolean {
        val parts = version.removePrefix("v").split('.', '-')
        val ma = parts.getOrNull(0)?.toIntOrNull() ?: return false
        val mi = parts.getOrNull(1)?.toIntOrNull() ?: return false
        return ma > major || (ma == major && mi >= minor)
    }

    /** Firmware 0.8: Internet monitor and new-device list (Lite and Pro). */
    val hasInternetMonitor: Boolean get() = firmwareAtLeast(0, 8)

    /** [chipTempC10] in °C, or null when the board doesn't report it. */
    val chipTemp: Double? get() = chipTempC10?.let { it / 10.0 }

    /** The last restart was a crash, a watchdog or a power dip (not something a person did). */
    val unexpectedRestart: Boolean get() = isUnexpected(lastRestart)

    @Serializable
    data class Firmware(
        val latest: String = "",
        val available: Boolean = false,
        /** Downloading or writing an update right now; the board restarts when done. */
        val installing: Boolean = false,
        /** Installs updates by itself (signed builds only). */
        val auto: Boolean = false,
        val message: String = "",
    )

    @Serializable
    data class Wifi(
        val ssid: String = "",
        val ip: String = "",
        /** Signal in dBm; 0 when unknown. */
        val rssi: Int = 0,
    ) {
        val weakSignal: Boolean get() = rssi in -127..-76
    }

    @Serializable
    data class ListUpdate(
        val running: Boolean = false,
        val lastOk: Boolean = true,
        /** Seconds since the last try; -1 when it never ran. */
        val lastAgo: Long = -1,
        val message: String = "",
    ) {
        /** The last automatic download failed (and none is running now). */
        val failed: Boolean get() = !running && !lastOk && lastAgo >= 0
    }

    @Serializable
    data class Dns(
        val blocking: Boolean = true,
        val resumeIn: Long = 0,
        val blocked: Long = 0,
        val allowed: Long = 0,
    )

    @Serializable
    data class Blocklist(val count: Long = 0)

    val queries: Long get() = dns.blocked + dns.allowed

    /** Share of queries blocked since boot, 0..100. */
    val blockedPercent: Double get() = if (queries == 0L) 0.0 else dns.blocked * 100.0 / queries

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): BoardStatus = json.decodeFromString(serializer(), text)

        /**
         * The firmware's unexpected restart reasons (crash, watchdog, brownout). GET
         * /api/restarts says it per item; /api/status only has the text.
         */
        fun isUnexpected(reason: String): Boolean {
            val r = reason.lowercase()
            return "crash" in r || "watchdog" in r || "brownout" in r
        }
    }
}
