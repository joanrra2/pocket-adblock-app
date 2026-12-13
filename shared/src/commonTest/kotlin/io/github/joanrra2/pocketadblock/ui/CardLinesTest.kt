package io.github.joanrra2.pocketadblock.ui

import io.github.joanrra2.pocketadblock.board.BoardClient
import kotlin.test.Test
import kotlin.test.assertEquals

class CardLinesTest {
    private val en = Strings.EN
    private val es = Strings.ES

    @Test
    fun internetLine() {
        assertEquals(null, internetLine(null, en))
        // No answer yet since the board started: say nothing rather than "down".
        assertEquals(null, internetLine(BoardClient.Internet(known = false), en))
        assertEquals("Internet 15 ms" to false, internetLine(BoardClient.Internet(known = true, online = true, latency = 15), en))
        assertEquals("No Internet for 4 min" to true, internetLine(BoardClient.Internet(known = true, online = false, downFor = 245), en))
        assertEquals("Sin Internet desde hace 4 min" to true, internetLine(BoardClient.Internet(known = true, online = false, downFor = 245), es))
    }

    @Test
    fun newDevicesLine() {
        fun d(vararg ago: Long) = BoardClient.NewDevices(recent = ago.mapIndexed { i, a ->
            BoardClient.NewDevices.Recent(ip = "192.168.1.${70 + i}", mac = "aa:bb:cc:00:00:0$i", ago = a)
        })
        assertEquals(null, newDevicesLine(null, en))
        assertEquals(null, newDevicesLine(d(), en))
        // Older than a day: only in the dialog.
        assertEquals(null, newDevicesLine(d(90_000), en))
        assertEquals("New device on the network: 192.168.1.70, 12 min ago", newDevicesLine(d(720), en))
        assertEquals("3 new devices on the network in the last 24 h", newDevicesLine(d(60, 600, 6000, 90_000), en))
    }

    @Test
    fun newDevicesState() {
        assertEquals("Knows 14 devices.", newDevicesState(BoardClient.NewDevices(known = 14), en))
        assertEquals("Learning the devices at home: 9 so far, 2 d left.",
            newDevicesState(BoardClient.NewDevices(known = 9, learning = true, learnLeft = 2 * 86_400), en))
    }
}
