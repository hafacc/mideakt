package io.hafa.mideakt

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

class ClientTest {
    /** A captured 0xC0 response, with [setting] as its mode and temperature byte. */
    private fun stateResponse(setting: Byte): ByteArray {
        val frame = "aa23ac00000000000303c00146507f7f000000000064580000000000000000000000001a".hexToByteArray()
        frame[12] = setting
        frame[frame.size - 1] = Frame.checksum(frame, 1, frame.size - 1).toByte()
        return frame
    }

    /** Reads one command from a version-2 client, or null once it has disconnected. */
    private fun readCommand(socket: Socket): ByteArray? {
        val buffer = ByteArray(1024)
        val count = socket.getInputStream().read(buffer)
        return if (count < 0) null else V2Packet.decode(buffer.copyOf(count))
    }

    /** A relative change whose reply is lost is sent again as it was, not worked out again. */
    @Test
    fun retriedChangeIsAppliedOnce() {
        var setting: Byte = 0x46 // cooling to 22 °C
        var stored = 0
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val device = thread {
                repeat(2) {
                    server.accept().use { socket ->
                        while (true) {
                            val command = readCommand(socket) ?: break
                            if (command[10].toInt() == 0x40) {
                                setting = command[12]
                                stored++
                                if (stored == 1) break
                            }
                            socket.getOutputStream().write(V2Packet.encode(1, stateResponse(setting)))
                        }
                    }
                }
            }
            val credentials = DeviceCredentials(
                DiscoveredDevice(1, "127.0.0.1", server.localPort, 2, "ac", null),
            )
            val state = MideaClient(credentials).use { client -> client.update { it.targetTemperature += 1 } }
            assertEquals(23.0, state.targetTemperature)
            device.join(5_000)
        }
    }
}
