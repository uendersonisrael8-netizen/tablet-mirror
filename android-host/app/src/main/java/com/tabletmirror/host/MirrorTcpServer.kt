package com.tabletmirror.host

import android.util.Log
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Servidor TCP do modo tablet (porta 8080).
 *
 * Protocolo com o cliente iPad (mesma conexão TCP):
 *  - Servidor -> iPad: loop de vídeo a até 30 FPS. Cada frame é enviado como
 *    [4 bytes: tamanho big-endian via DataOutputStream.writeInt] + [bytes do JPEG].
 *    Frames repetidos (mesma referência de TabletModeService.latestFrame()) são pulados.
 *  - iPad -> Servidor: linhas de texto "DOWN,slot,x,y", "MOVE,slot,x,y", "UP,slot,x,y"
 *    (slot de 0 a 4) em coordenadas 1024x768, repassadas ao RemoteTouchService para
 *    injeção via dispatchGesture. O formato antigo sem slot ("DOWN,x,y") continua aceito.
 */
class MirrorTcpServer(private val port: Int = DEFAULT_PORT) {

    companion object {
        private const val TAG = "MirrorTcpServer"

        const val DEFAULT_PORT = 8080

        private const val TARGET_FPS = 30
        private const val FRAME_INTERVAL_NANOS = 1_000_000_000L / TARGET_FPS
        private const val IDLE_POLL_MS = 4L
    }

    private val running = AtomicBoolean(false)
    private val clients = CopyOnWriteArrayList<ClientConnection>()

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val isRunning: Boolean
        get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
            serverSocket = socket
        } catch (e: IOException) {
            running.set(false)
            Log.e(TAG, "Falha ao abrir ServerSocket na porta $port", e)
            return
        }

        acceptThread = Thread({ acceptLoop() }, "MirrorTcpAccept").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "Servidor TCP escutando na porta $port")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null

        clients.forEach { it.close() }
        clients.clear()

        acceptThread?.interrupt()
        acceptThread = null
        Log.i(TAG, "Servidor TCP encerrado")
    }

    private fun acceptLoop() {
        while (running.get()) {
            val socket: Socket = try {
                serverSocket?.accept() ?: break
            } catch (e: IOException) {
                if (running.get()) Log.w(TAG, "accept() falhou", e)
                break
            }

            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
            } catch (e: IOException) {
                Log.w(TAG, "Falha ao configurar socket do cliente", e)
            }

            val client = ClientConnection(socket)
            clients.add(client)
            client.start()
            Log.i(TAG, "Cliente conectado: ${socket.inetAddress?.hostAddress}")
        }
    }

    private inner class ClientConnection(private val socket: Socket) {

        private val closed = AtomicBoolean(false)
        private var videoThread: Thread? = null
        private var commandThread: Thread? = null

        fun start() {
            videoThread = Thread({ videoLoop() }, "MirrorTcpVideo").apply {
                isDaemon = true
                start()
            }
            commandThread = Thread({ commandLoop() }, "MirrorTcpCommands").apply {
                isDaemon = true
                start()
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                socket.close()
            } catch (_: IOException) {
            }
            videoThread?.interrupt()
            commandThread?.interrupt()
            clients.remove(this)
            // Se o iPad cair no meio de um toque, solta os dedos no Android.
            RemoteTouchService.instance?.releaseAllTouches()
        }

        /** Envia frames JPEG novos a até 30 FPS, com prefixo de tamanho de 4 bytes. */
        private fun videoLoop() {
            try {
                val out = DataOutputStream(socket.getOutputStream().buffered())
                var lastSent: ByteArray? = null
                var nextFrameNanos = 0L

                while (running.get() && !closed.get()) {
                    val frame = TabletModeService.latestFrame()
                    if (frame == null || frame === lastSent) {
                        // Nenhum frame novo: aguarda o próximo sem ocupar a CPU.
                        Thread.sleep(IDLE_POLL_MS)
                        continue
                    }

                    // Respeita o limite de 30 FPS entre envios.
                    val now = System.nanoTime()
                    if (now < nextFrameNanos) {
                        val waitMs = (nextFrameNanos - now) / 1_000_000L
                        if (waitMs > 0) Thread.sleep(waitMs)
                    }

                    // Após a espera, envia sempre o frame mais recente disponível.
                    val toSend = TabletModeService.latestFrame() ?: continue
                    if (toSend === lastSent) continue

                    out.writeInt(toSend.size)
                    out.write(toSend)
                    out.flush()

                    lastSent = toSend
                    nextFrameNanos = System.nanoTime() + FRAME_INTERVAL_NANOS
                }
            } catch (_: InterruptedException) {
                // Encerramento normal do loop.
            } catch (e: IOException) {
                if (!closed.get()) Log.i(TAG, "Cliente desconectou (vídeo): ${e.message}")
            } finally {
                close()
            }
        }

        /** Lê comandos de toque enviados pelo iPad e repassa ao AccessibilityService. */
        private fun commandLoop() {
            try {
                val reader = BufferedReader(
                    InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)
                )
                while (running.get() && !closed.get()) {
                    val line = reader.readLine() ?: break
                    val command = line.trim()
                    if (command.isEmpty()) continue

                    val touchService = RemoteTouchService.instance
                    if (touchService != null) {
                        touchService.handleCommand(command)
                    } else {
                        Log.w(TAG, "Toque ignorado (RemoteTouchService inativo): $command")
                    }
                }
            } catch (e: IOException) {
                if (!closed.get()) Log.i(TAG, "Cliente desconectou (comandos): ${e.message}")
            } finally {
                close()
            }
        }
    }
}
