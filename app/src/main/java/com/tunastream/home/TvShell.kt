package com.tunastream.home

import android.content.Context
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher

/**
 * The TV's own debugging shell, reached the way a computer reaches it with adb over the network
 * (Developer options, Network debugging): what lets TunaHome move and resize other apps'
 * windows and mute one of them, which no ordinary app is allowed to do. The TV asks once
 * whether to allow TunaHome ("Allow network debugging?"); after "Always allow", TunaHome's key
 * is remembered and it connects without asking. Nothing leaves the TV: the connection is to the
 * TV itself (127.0.0.1).
 *
 * This speaks adb's own protocol: a connect message, the key's signature over the TV's token
 * (or, the first time, the public key for the TV to ask about), then one "shell:" stream per
 * command, whose output is read until the TV closes it.
 */
object TvShell {
    private const val TAG = "TunaHome"
    private const val PORT = 5555

    private const val A_CNXN = 0x4e584e43
    private const val A_AUTH = 0x48545541
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_CLSE = 0x45534c43
    private const val A_WRTE = 0x45545257
    private const val A_STLS = 0x534c5453

    private const val AUTH_TOKEN = 1
    private const val AUTH_SIGNATURE = 2
    private const val AUTH_RSAPUBLICKEY = 3

    private const val VERSION = 0x01000000
    private const val MAX_DATA = 256 * 1024

    /** How a connection went. */
    enum class State {
        /** Connected: TunaHome is allowed. */
        READY,
        /** The TV answered, but hasn't allowed TunaHome (yet, or it was refused). */
        NOT_ALLOWED,
        /** Nothing answers: Network debugging is off (or this TV has no such setting). */
        NO_DEBUGGING,
        /** The TV only offers the newer, paired kind of wireless debugging. */
        PAIRING_ONLY,
    }

    class Refused(val state: State) : Exception(state.name)

    private const val ALLOWED_BEFORE = "tv_shell_allowed_before"

    /**
     * Whether the TV has allowed TunaHome at some point. If it then refuses, it has forgotten
     * TunaHome (Android 11 and later drop an allowed key that hasn't connected for 7 days, unless
     * "Disable adb authorization timeout" is on in Developer options), rather than never allowed it.
     */
    fun allowedBefore(context: Context): Boolean {
        val p = Prefs.of(context)
        // (Two at once's own note counts too: it was kept before this one was)
        return p.getBoolean(ALLOWED_BEFORE, false) || p.getBoolean("two_up_control_ok", false)
    }

    // ------------------------------------------------------------------ the key

    private var keys: KeyPair? = null

    private fun keyPair(context: Context): KeyPair = synchronized(this) {
        keys?.let { return it }
        val dir = File(context.filesDir, "tv_shell").apply { mkdirs() }
        val private = File(dir, "key")
        val public = File(dir, "key.pub")
        val factory = KeyFactory.getInstance("RSA")
        val pair = try {
            KeyPair(
                factory.generatePublic(X509EncodedKeySpec(public.readBytes())),
                factory.generatePrivate(PKCS8EncodedKeySpec(private.readBytes())),
            )
        } catch (e: Exception) {
            val made = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            private.writeBytes(made.private.encoded)
            public.writeBytes(made.public.encoded)
            made
        }
        keys = pair
        // The public key as the TV keeps it (adb_keys), for reading if something goes wrong
        try {
            val text = publicKeyText(pair)
            File(dir, "key.adb").writeBytes(text.copyOf(text.size - 1) + '\n'.code.toByte())
        } catch (e: Exception) {
            // Only for looking at
        }
        pair
    }

    /** PKCS#1 v1.5 type 1 padding and SHA-1's DigestInfo, around the TV's 20-byte token. */
    internal fun sign(pair: KeyPair, token: ByteArray): ByteArray {
        val digestInfo = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )
        val size = 256
        val block = ByteArray(size)
        block[0] = 0
        block[1] = 1
        val fillEnd = size - digestInfo.size - token.size - 1
        for (i in 2 until fillEnd) block[i] = 0xff.toByte()
        block[fillEnd] = 0
        System.arraycopy(digestInfo, 0, block, fillEnd + 1, digestInfo.size)
        System.arraycopy(token, 0, block, fillEnd + 1 + digestInfo.size, token.size)
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, pair.private)
        return cipher.doFinal(block)
    }

    /** The public key the way adb writes it: Android's RSA layout, in base64, then a name. */
    private fun publicKeyText(pair: KeyPair): ByteArray {
        val text = Base64.encodeToString(publicKeyBytes(pair.public as RSAPublicKey), Base64.NO_WRAP) + " TunaHome@tv"
        return text.toByteArray() + 0.toByte()
    }

    /** Android's RSA public key layout (what adb's keys hold, before base64). */
    internal fun publicKeyBytes(key: RSAPublicKey): ByteArray {
        val n = key.modulus
        val words = 64
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(n.mod(r32).modInverse(r32))
        val rr = BigInteger.ONE.shiftLeft(words * 32 * 2).mod(n)
        val buffer = ByteBuffer.allocate(4 + 4 + words * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(words)
        buffer.putInt(n0inv.toInt())
        buffer.put(littleEndian(n, words * 4))
        buffer.put(littleEndian(rr, words * 4))
        buffer.putInt(key.publicExponent.toInt())
        return buffer.array()
    }

    private fun littleEndian(value: BigInteger, size: Int): ByteArray {
        val big = value.toByteArray()
        return ByteArray(size) { i -> if (i < big.size) big[big.size - 1 - i] else 0 }
    }

    // ------------------------------------------------------------------ messages

    private class Message(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private fun send(out: OutputStream, command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) {
        var sum = 0
        for (b in data) sum += b.toInt() and 0xff
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(data.size).putInt(sum).putInt(command xor -1)
        out.write(header.array())
        out.write(data)
        out.flush()
    }

    private fun receive(input: DataInputStream): Message {
        val header = ByteArray(24)
        input.readFully(header)
        val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = b.int
        val arg0 = b.int
        val arg1 = b.int
        val length = b.int
        if (length < 0 || length > 1024 * 1024) throw java.io.IOException("Bad adb message")
        val data = ByteArray(length)
        input.readFully(data)
        return Message(command, arg0, arg1, data)
    }

    // ------------------------------------------------------------------ connecting

    class Connection internal constructor(val socket: Socket, val input: DataInputStream, val output: OutputStream) : java.io.Closeable {
        /** Each command's stream has its own number on TunaHome's side. */
        var streams = 0

        /** One message at a time, whichever thread sends it. */
        fun send(command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) {
            synchronized(output) { TvShell.send(output, command, arg0, arg1, data) }
        }

        override fun close() {
            try {
                socket.close()
            } catch (e: Exception) {
                // Already closed
            }
        }
    }

    /**
     * Connects and signs in. [askMs] > 0: if the TV doesn't know TunaHome's key yet, it's sent so
     * the TV asks whether to allow it, and the answer is waited for that long; otherwise an
     * unknown key is [State.NOT_ALLOWED] straight away, so nothing pops up on the TV unasked.
     */
    private fun connect(context: Context, askMs: Int): Connection {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress("127.0.0.1", PORT), 1500)
        } catch (e: Exception) {
            socket.close()
            Log.i(TAG, "TV shell: nothing at port $PORT: $e")
            throw Refused(State.NO_DEBUGGING)
        }
        val connection = Connection(socket, DataInputStream(socket.getInputStream().buffered()), socket.getOutputStream().buffered())
        try {
            socket.soTimeout = 5000
            send(connection.output, A_CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray())
            val pair = keyPair(context)
            var signed = false
            var offered = false
            while (true) {
                val m = try {
                    receive(connection.input)
                } catch (e: SocketTimeoutException) {
                    Log.i(TAG, "TV shell: no answer (signed=$signed, offered=$offered)")
                    throw Refused(State.NOT_ALLOWED)
                } catch (e: java.io.EOFException) {
                    Log.i(TAG, "TV shell: the TV closed the connection (signed=$signed, offered=$offered)")
                    throw Refused(State.NOT_ALLOWED)
                }
                when (m.command) {
                    A_CNXN -> {
                        if (!allowedBefore(context)) Prefs.of(context).edit().putBoolean(ALLOWED_BEFORE, true).apply()
                        return connection
                    }
                    A_STLS -> throw Refused(State.PAIRING_ONLY)
                    A_AUTH -> {
                        if (m.arg0 != AUTH_TOKEN) continue
                        if (!signed) {
                            send(connection.output, A_AUTH, AUTH_SIGNATURE, 0, sign(pair, m.data))
                            signed = true
                        } else if (askMs > 0 && !offered) {
                            send(connection.output, A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyText(pair))
                            offered = true
                            socket.soTimeout = askMs
                        } else {
                            throw Refused(State.NOT_ALLOWED)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            connection.close()
            if (e is Refused) throw e
            Log.w(TAG, "TV shell: $e")
            throw Refused(State.NOT_ALLOWED)
        }
    }

    private fun shell(connection: Connection, command: String, timeoutMs: Int): String {
        val local = ++connection.streams
        connection.socket.soTimeout = timeoutMs
        send(connection.output, A_OPEN, local, 0, "shell:$command\u0000".toByteArray())
        val out = ByteArrayOutputStream()
        var remote = 0
        while (true) {
            val m = receive(connection.input)
            if (m.arg1 != local) continue
            when (m.command) {
                A_OKAY -> remote = m.arg0
                A_WRTE -> {
                    out.write(m.data)
                    send(connection.output, A_OKAY, local, m.arg0)
                }
                A_CLSE -> {
                    try {
                        send(connection.output, A_CLSE, local, remote)
                    } catch (e: Exception) {
                        // The TV already went
                    }
                    return out.toString("UTF-8")
                }
            }
        }
    }


    /**
     * A command that keeps running (TunaHome's helper, the controller's pad): what's written goes
     * to its input, and its output comes back a line at a time. It ends when closed, or when the
     * command or the connection does; then [open] is false.
     */
    class Stream internal constructor(private val connection: Connection, private val local: Int) : java.io.Closeable {
        @Volatile private var remote = 0
        @Volatile var open = true
            private set
        private val canWrite = java.util.concurrent.Semaphore(0)
        private val lines = java.util.concurrent.LinkedBlockingQueue<String>()
        private val partial = StringBuilder()

        init {
            Thread({ readLoop() }, "TunaHome TV shell").apply { isDaemon = true }.start()
        }

        private fun readLoop() {
            try {
                connection.socket.soTimeout = 0
                while (open) {
                    val m = receive(connection.input)
                    if (m.arg1 != local) continue
                    when (m.command) {
                        A_OKAY -> {
                            remote = m.arg0
                            canWrite.release()
                        }
                        A_WRTE -> {
                            collect(m.data)
                            connection.send(A_OKAY, local, m.arg0)
                        }
                        A_CLSE -> break
                    }
                }
            } catch (e: Exception) {
                // The command or the connection ended
            }
            open = false
            canWrite.release(1000)
            lines.offer(END)
            connection.close()
        }

        private fun collect(data: ByteArray) {
            partial.append(String(data, Charsets.UTF_8))
            while (true) {
                val end = partial.indexOf("\n")
                if (end < 0) break
                lines.offer(partial.substring(0, end).trimEnd('\r'))
                partial.delete(0, end + 1)
            }
            // Output nobody reads (the controller's pad runs for days) is let go of, oldest first
            while (lines.size > 500) lines.poll()
            if (partial.length > 64 * 1024) partial.setLength(0)
        }

        /** Sends to the command's input, once the TV has taken the last piece; false if it has ended. */
        fun write(data: ByteArray): Boolean {
            if (!open) return false
            if (!canWrite.tryAcquire(3, java.util.concurrent.TimeUnit.SECONDS) || !open) return false
            return try {
                connection.send(A_WRTE, local, remote, data)
                true
            } catch (e: Exception) {
                close()
                false
            }
        }

        fun writeLine(line: String) = write((line + "\n").toByteArray())

        /** The next line of output, or null when there's none within [timeoutMs] or the command has ended. */
        fun readLine(timeoutMs: Long): String? {
            val line = lines.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) ?: return null
            if (line === END) {
                lines.offer(END)
                return null
            }
            return line
        }

        override fun close() {
            if (!open) return
            open = false
            try {
                connection.send(A_CLSE, local, remote)
            } catch (e: Exception) {
                // Already gone
            }
            connection.close()
        }

        private companion object {
            val END = String(charArrayOf('\u0000'))
        }
    }

    /**
     * Starts a command that keeps running ("exec:" has no terminal in between, so input and
     * output pass through as they are); null when the shell can't be used (off the main thread).
     */
    fun open(context: Context, command: String): Stream? = try {
        val connection = connect(context, 0)
        val local = ++connection.streams
        connection.send(A_OPEN, local, 0, "exec:$command\u0000".toByteArray())
        Stream(connection, local)
    } catch (e: Exception) {
        Log.w(TAG, "TV shell: $command: $e")
        null
    }

    // ------------------------------------------------------------------ for the rest of TunaHome

    /** Whether TunaHome can use the shell now, without asking anything on the TV (off the main thread). */
    fun state(context: Context): State = try {
        connect(context, 0).close()
        State.READY
    } catch (e: Refused) {
        e.state
    }.also { Log.i(TAG, "TV shell: $it") }

    /** Connects, and if needed has the TV ask whether to allow TunaHome, waiting up to a minute (off the main thread). */
    fun ask(context: Context): State = try {
        connect(context, 60_000).close()
        State.READY
    } catch (e: Refused) {
        e.state
    }.also { Log.i(TAG, "TV shell, after asking: $it") }

    /**
     * Runs shell commands, one after another on one connection, and returns their outputs; null
     * when the shell can't be used (off the main thread).
     */
    fun run(context: Context, vararg commands: String, timeoutMs: Int = 10_000): List<String>? = try {
        connect(context, 0).use { connection -> commands.map { shell(connection, it, timeoutMs) } }
    } catch (e: Exception) {
        Log.w(TAG, "TV shell: ${commands.firstOrNull()}: $e")
        null
    }
}
