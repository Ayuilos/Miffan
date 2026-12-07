package me.rerere.workspace

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Fixed-capacity blocking byte pipe backed by a circular buffer.
 *
 * Used via [com.jcraft.jsch.Channel.setOutputStream] instead of JSch's resizable
 * `Channel$MyPipedInputStream` (which silently drops wrapped bytes in JSch 2.28.7 when
 * `max_input_buffer_size > 32768` and the circular buffer grows at `in == out > 0`).
 */
internal class ChannelBytePipe(private val capacity: Int) {
    init {
        require(capacity in 1..(Int.MAX_VALUE / 2)) { "Invalid pipe capacity: $capacity" }
    }

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val notFull = lock.newCondition()
    private val buffer = ByteArray(capacity)
    private var head = 0
    private var count = 0
    private var writerClosed = false
    private var readerClosed = false

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            lock.withLock {
                while (count == capacity && !readerClosed && !writerClosed) {
                    try {
                        notFull.await()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("Channel pipe write interrupted")
                    }
                }
                if (readerClosed || writerClosed) throw IOException("Channel pipe closed")
                buffer[(head + count) % capacity] = b.toByte()
                count++
                notEmpty.signal()
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            if (len == 0) {
                lock.withLock {
                    if (readerClosed || writerClosed) throw IOException("Channel pipe closed")
                }
                return
            }
            var pos = off
            var remaining = len
            lock.withLock {
                while (remaining > 0) {
                    while (count == capacity && !readerClosed && !writerClosed) {
                        try {
                            notFull.await()
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw InterruptedIOException("Channel pipe write interrupted")
                        }
                    }
                    if (readerClosed || writerClosed) throw IOException("Channel pipe closed")
                    val toWrite = minOf(remaining, capacity - count)
                    val tail = (head + count) % capacity
                    val firstPart = minOf(toWrite, capacity - tail)
                    System.arraycopy(b, pos, buffer, tail, firstPart)
                    val secondPart = toWrite - firstPart
                    if (secondPart > 0) {
                        System.arraycopy(b, pos + firstPart, buffer, 0, secondPart)
                    }
                    count += toWrite
                    pos += toWrite
                    remaining -= toWrite
                    notEmpty.signal()
                }
            }
        }

        override fun flush() = Unit

        override fun close() {
            lock.withLock {
                writerClosed = true
                notEmpty.signalAll()
                notFull.signalAll()
            }
        }
    }

    val input: InputStream = object : InputStream() {
        override fun read(): Int = lock.withLock {
            while (count == 0 && !writerClosed && !readerClosed) {
                try {
                    notEmpty.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Channel pipe read interrupted")
                }
            }
            if (readerClosed || count == 0) return -1
            val value = buffer[head].toInt() and 0xFF
            head = (head + 1) % capacity
            count--
            notFull.signal()
            value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            return lock.withLock {
                while (count == 0 && !writerClosed && !readerClosed) {
                    try {
                        notEmpty.await()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("Channel pipe read interrupted")
                    }
                }
                if (readerClosed || count == 0) return -1
                val toRead = minOf(len, count)
                val firstPart = minOf(toRead, capacity - head)
                System.arraycopy(buffer, head, b, off, firstPart)
                val secondPart = toRead - firstPart
                if (secondPart > 0) {
                    System.arraycopy(buffer, 0, b, off + firstPart, secondPart)
                }
                head = (head + toRead) % capacity
                count -= toRead
                notFull.signal()
                toRead
            }
        }

        override fun available(): Int = lock.withLock {
            if (readerClosed) 0 else count
        }

        override fun close() {
            lock.withLock {
                readerClosed = true
                notFull.signalAll()
                notEmpty.signalAll()
            }
        }
    }

    fun closeInput() = input.close()

    fun closeOutput() = output.close()
}
