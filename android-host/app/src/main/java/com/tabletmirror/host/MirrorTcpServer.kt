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
 * Servidor TCP do modo tablet (porta 8080, com fallback para 8888).
 *
 * Protocolo com o cliente iPad (mesma conexão TCP):
 *  - Servidor -> iPad: loop de vídeo a até 30 FPS. Cada frame é enviado como
 *    [4 bytes: tamanho big-endian via DataOutputStream.writeInt] + [bytes do JPEG].
 *    Frames repetidos (mesma referência de TabletModeService.latestFrame()) são pulados.
 *  - iPad -> Servidor: linhas de texto "DOWN,slot,x,y", "MOVE,slot,x,y", "UP,slot,x,y"
 *    (slot de 0 a 4) em coordenadas 1024x768. Quando o Shizuku está ativo e com
 *    permissão, os toques são injetados diretamente no display virtual via
 *    InputManager (ShizukuInputInjector); caso contrário, caem no
 *    RemoteTouchService (AccessibilityService) como fallback. O formato antigo
 *    sem slot ("DOWN,x,y") continua aceito.
 *
 * O bind e o accept() rodam em uma thread própria (nunca na main thread, para evitar
 * NetworkOnMainThreadException). O ServerSocket fica aberto durante todo o loop de
 * accept() e só é fechado por stop() ou quando o loop termina por erro.
 */
class MirrorTcpServer(
    private val port: Int = DEFAULT_PORT,
    private val onStateChanged: (() -> Unit)? = null
) {

    companion object {
        private const val TAG = "MirrorTcpServer"

        const val DEFAULT_PORT = 8080
        const val FALLBACK_PORT = 8888
        const val BIND_ADDRESS = "0.0.0.0"

        private const val TARGET_FPS = 30
        private const val FRAME_INTERVAL_NANOS = 1_000_000_000L / TARGET_FPS
        private const val IDLE_POLL_MS = 4L

        /** Porta em que o servidor está escutando (0 quando não está ativo). */
        @Volatile
        var activePort: Int = 0
            internal set

        /** Mensagem exata da exceção que impediu o servidor de escutar, ou null se OK. */
        @Volatile
        var lastError: String? = null
            internal set

        /** Socket atualmente em accept(); usado para confirmar isBound && !isClosed. */
        @Volatile
        private var listeningSocket: ServerSocket? = null

        /** Só é true quando o ServerSocket está de fato aberto e vinculado a uma porta. */
        val isListening: Boolean
            get() {
                val socket = listeningSocket ?: return false
                return socket.isBound && !socket.isClosed
            }
    }

    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val clients = CopyOnWriteArrayList<ClientConnection>()

    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null

    val isRunning: Boolean
        get() = running.get()

    /**
     * Inicia o servidor em uma thread separada. Tenta escutar em 0.0.0.0 na porta
     * configurada (8080) e, se o ServerSocket falhar, tenta a porta 8888.
     * O resultado fica disponível em [activePort] / [lastError] / [isListening]
     * e dispara [onStateChanged].
     */
    fun start() {
        if (!running.compareAndSet(false, true)) return

        activePort = 0
        lastError = null
        listeningSocket = null

        val thread = Thread({ bindAndAcceptLoop() }, "MirrorTcpServer").apply {
            isDaemon = true
        }
        synchronized(lock) {
            if (!running.get()) return
            serverThread = thread
            thread.start()
        }
    }

    fun stop() {
        val socketToClose: ServerSocket?
        val threadToInterrupt: Thread?
        val wasActive: Boolean

        synchronized(lock) {
            wasActive = running.compareAndSet(true, false) || serverSocket != null
            socketToClose = serverSocket
            serverSocket = null
            threadToInterrupt = serverThread
            serverThread = null
            listeningSocket = null
            activePort = 0
            lastError = null
        }

        if (wasActive) {
            try {
                socketToClose?.close()
            } catch (_: Exception) {
            }

            clients.forEach { it.close() }
            clients.clear()

            threadToInterrupt?.interrupt()
            Log.i(TAG, "Servidor TCP encerrado")
        }

        onStateChanged?.invoke()
    }

    private fun bindAndAcceptLoop() {
        val candidates = listOf(port, FALLBACK_PORT).distinct()
        var boundSocket: ServerSocket? = null
        var lastException: Exception? = null
        var boundPort = 0

        for (candidate in candidates) {
            if (!running.get()) break
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(BIND_ADDRESS, candidate))
                boundSocket = socket
                boundPort = candidate
                break
            } catch (e: Exception) {
                lastException = e
                lastError = e.message ?: e.toString()
                Log.e(
                    TAG,
                    "Falha ao abrir ServerSocket em $BIND_ADDRESS:$candidate: ${e.message}",
                    e
                )
            }
        }

        val socketToAccept: ServerSocket
        synchronized(lock) {
            if (!running.get()) {
                // stop() foi chamado enquanto o bind estava em andamento.
                try {
                    boundSocket?.close()
                } catch (_: Exception) {
                }
                return
            }

            if (boundSocket == null) {
                running.set(false)
                listeningSocket = null
                activePort = 0
                lastError = lastException?.message ?: lastException?.toString()
                    ?: "Falha desconhecida ao abrir o ServerSocket"
                Log.e(TAG, "Servidor TCP não iniciou: $lastError")
                onStateChanged?.invoke()
                return
            }

            serverSocket = boundSocket
            activePort = boundPort
            lastError = null
            // Só publica o estado "ativo" depois que o socket está bound e aberto.
            listeningSocket = boundSocket
            socketToAccept = boundSocket
        }

        Log.i(TAG, "Servidor TCP escutando em $BIND_ADDRESS:$boundPort")
        onStateChanged?.invoke()

        acceptLoop(socketToAccept)
    }

    private fun acceptLoop(socket: ServerSocket) {
        var acceptError: String? = null

        try {
            while (running.get()) {
                val clientSocket: Socket = try {
                    socket.accept()
                } catch (e: Exception) {
                    if (running.get()) {
                        acceptError = e.message ?: e.toString()
                        Log.w(TAG, "accept() falhou: $acceptError", e)
                    }
                    break
                }

                try {
                    clientSocket.tcpNoDelay = true
                    clientSocket.keepAlive = true
                } catch (e: Exception) {
                    Log.w(TAG, "Falha ao configurar socket do cliente", e)
                }

                val client = ClientConnection(clientSocket)
                clients.add(client)
                client.start()
                Log.i(TAG, "Cliente conectado: ${clientSocket.inetAddress?.hostAddress}")
            }
        } catch (e: Exception) {
            if (running.get()) {
                acceptError = e.message ?: e.toString()
                Log.e(TAG, "Erro inesperado no servidor TCP: $acceptError", e)
            }
        } finally {
            if (acceptError != null) {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
                synchronized(lock) {
                    if (running.compareAndSet(true, false)) {
                        listeningSocket = null
                        activePort = 0
                        lastError = acceptError
                        onStateChanged?.invoke()
                    }
                }
            }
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
            ShizukuInputInjector.releaseAll()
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

        /** Lê comandos de toque enviados pelo iPad e injeta via Shizuku ou AccessibilityService. */
        private fun commandLoop() {
            try {
                val reader = BufferedReader(
                    InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)
                )
                while (running.get() && !closed.get()) {
                    val line = reader.readLine() ?: break
                    val command = line.trim()
                    if (command.isEmpty()) continue

                    val handledByShizuku = try {
                        ShizukuInputInjector.tryHandleCommand(command)
                    } catch (e: Exception) {
                        Log.w(TAG, "Falha ao rotear toque para o Shizuku", e)
                        false
                    }
                    if (handledByShizuku) continue

                    val touchService = RemoteTouchService.instance
                    if (touchService != null) {
                        touchService.handleCommand(command)
                    } else {
                        Log.w(
                            TAG,
                            "Toque ignorado (Shizuku indisponível e RemoteTouchService inativo): $command"
                        )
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
