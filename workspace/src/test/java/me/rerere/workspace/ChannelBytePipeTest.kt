package me.rerere.workspace

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ChannelBytePipeTest {
    @Test
    fun fullWrapAroundNeverDropsBytes() {
        val capacity = 32 * 1024
        val pipe = ChannelBytePipe(capacity)
        val totalSize = 20_000 + 22_768 + 200_000
        val expected = ByteArray(totalSize)
        Random(0x5eed1234L).nextBytes(expected)

        // Reproduce the exact wrapped full-buffer state (head == tail == 10_000 > 0)
        // where JSch 2.28.7's resizable MyPipedInputStream.checkSpace silently drops [0..out-1].
        pipe.output.write(expected, 0, 20_000)
        val received = ByteArrayOutputStream(totalSize)
        val firstChunk = ByteArray(10_000)
        readFully(pipe.input, firstChunk)
        received.write(firstChunk)

        // Fill remaining capacity to wrap tail around to head (head == 10_000, count == 32_768).
        pipe.output.write(expected, 20_000, 22_768)
        assertEquals(capacity, pipe.input.available())

        val writerFailure = AtomicReference<Throwable?>()
        val writer = Thread {
            try {
                var offset = 42_768
                val sizes = intArrayOf(1, 37, 4096, 13_337, 40_000, 17, 8192)
                var idx = 0
                while (offset < expected.size) {
                    val step = minOf(sizes[idx++ % sizes.size], expected.size - offset)
                    pipe.output.write(expected, offset, step)
                    offset += step
                }
                pipe.output.close()
            } catch (t: Throwable) {
                writerFailure.set(t)
            }
        }
        writer.start()

        val readSizes = intArrayOf(7, 1024, 5333, 64 * 1024, 1, 997, 16_384)
        var rIdx = 0
        while (true) {
            val buf = ByteArray(readSizes[rIdx++ % readSizes.size])
            val n = pipe.input.read(buf)
            if (n < 0) break
            received.write(buf, 0, n)
        }
        writer.join(10_000)
        assertFalse("Writer thread did not finish", writer.isAlive)
        writerFailure.get()?.let { throw AssertionError("Writer failed", it) }

        val actual = received.toByteArray()
        assertEquals(expected.size, actual.size)
        assertArrayEquals(expected, actual)
    }

    @Test
    fun concurrentMultiMegabyteTransferPreservesSha256UnderBackpressure() {
        val totalBytes = 16 * 1024 * 1024
        val pipe = ChannelBytePipe(64 * 1024)
        val expectedDigest = AtomicReference<ByteArray>()
        val writerFailure = AtomicReference<Throwable?>()

        val writer = Thread {
            try {
                val rng = Random(0x13579bdfL)
                val sha = MessageDigest.getInstance("SHA-256")
                val chunk = ByteArray(96 * 1024)
                val sizes = intArrayOf(1, 17, 513, 16_384, 65_536, 96 * 1024)
                var written = 0
                var stepIdx = 0
                while (written < totalBytes) {
                    val step = minOf(sizes[stepIdx++ % sizes.size], totalBytes - written)
                    rng.nextBytes(chunk)
                    if (step == 1) {
                        val b = chunk[0].toInt() and 0xFF
                        sha.update(chunk, 0, 1)
                        pipe.output.write(b)
                    } else {
                        sha.update(chunk, 0, step)
                        pipe.output.write(chunk, 0, step)
                    }
                    written += step
                }
                expectedDigest.set(sha.digest())
                pipe.output.close()
            } catch (t: Throwable) {
                writerFailure.set(t)
            }
        }
        writer.start()

        val readerSha = MessageDigest.getInstance("SHA-256")
        val readBuf = ByteArray(31_337)
        var totalRead = 0L
        var reads = 0
        while (true) {
            if (reads % 64 == 0) {
                val b = pipe.input.read()
                if (b < 0) break
                readerSha.update(b.toByte())
                totalRead++
            } else {
                val n = pipe.input.read(readBuf, 0, if (reads % 5 == 0) 4096 else readBuf.size)
                if (n < 0) break
                readerSha.update(readBuf, 0, n)
                totalRead += n
            }
            if (++reads % 256 == 0) {
                Thread.sleep(1)
            }
        }

        writer.join(20_000)
        assertFalse("Writer thread did not finish", writer.isAlive)
        writerFailure.get()?.let { throw AssertionError("Writer failed", it) }

        assertEquals(totalBytes.toLong(), totalRead)
        assertArrayEquals(expectedDigest.get(), readerSha.digest())
    }

    @Test
    fun outputCloseDeliversAllBufferedBytesBeforeEof() {
        val pipe = ChannelBytePipe(1024)
        val payload = ByteArray(777) { (it * 7 + 3).toByte() }
        pipe.output.write(payload)
        pipe.output.close()

        val out = ByteArrayOutputStream()
        val buf = ByteArray(100)
        while (true) {
            val n = pipe.input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        assertArrayEquals(payload, out.toByteArray())
        assertEquals(-1, pipe.input.read())
        assertEquals(-1, pipe.input.read(buf))
    }

    @Test
    fun inputCloseUnblocksBlockedWriterWithIOException() {
        val pipe = ChannelBytePipe(1024)
        pipe.output.write(ByteArray(1024))

        val writerStarted = CountDownLatch(1)
        val writerError = AtomicReference<Throwable?>()
        val writer = Thread {
            writerStarted.countDown()
            try {
                pipe.output.write(byteArrayOf(1, 2, 3))
            } catch (t: Throwable) {
                writerError.set(t)
            }
        }
        writer.start()
        assertTrue(writerStarted.await(5, TimeUnit.SECONDS))
        Thread.sleep(30)
        assertTrue("Writer should be blocked on full pipe", writer.isAlive)

        pipe.input.close()
        writer.join(5_000)
        assertFalse("Writer did not unblock on input.close()", writer.isAlive)
        assertTrue("Expected IOException, got ${writerError.get()}", writerError.get() is IOException)
        assertEquals(0, pipe.input.available())
        assertEquals(-1, pipe.input.read())
        assertEquals(-1, pipe.input.read(ByteArray(16)))
    }

    @Test
    fun closeOutputUnblocksBlockedWriterAndDeliversBufferedBytes() {
        val pipe = ChannelBytePipe(1024)
        val buffered = ByteArray(1024) { (it xor 0x5A).toByte() }
        pipe.output.write(buffered)

        val writerStarted = CountDownLatch(1)
        val writerError = AtomicReference<Throwable?>()
        val writer = Thread {
            writerStarted.countDown()
            try {
                pipe.output.write(42)
            } catch (t: Throwable) {
                writerError.set(t)
            }
        }
        writer.start()
        assertTrue(writerStarted.await(5, TimeUnit.SECONDS))
        Thread.sleep(30)
        assertTrue("Writer should be blocked on full pipe", writer.isAlive)

        pipe.closeOutput()
        writer.join(5_000)
        assertFalse("Writer did not unblock on closeOutput()", writer.isAlive)
        assertTrue("Expected IOException, got ${writerError.get()}", writerError.get() is IOException)

        val drained = ByteArray(1024)
        readFully(pipe.input, drained)
        assertArrayEquals(buffered, drained)
        assertEquals(-1, pipe.input.read())
    }

    @Test
    fun boundsAndInterruptionAreHandledCleanly() {
        val pipe = ChannelBytePipe(64)
        val buf = ByteArray(10)
        assertThrows(IndexOutOfBoundsException::class.java) { pipe.output.write(buf, -1, 1) }
        assertThrows(IndexOutOfBoundsException::class.java) { pipe.output.write(buf, 0, -1) }
        assertThrows(IndexOutOfBoundsException::class.java) { pipe.output.write(buf, 6, 5) }
        assertThrows(IndexOutOfBoundsException::class.java) { pipe.input.read(buf, -1, 1) }
        assertThrows(IndexOutOfBoundsException::class.java) { pipe.input.read(buf, 0, -1) }
        assertThrows(IndexOutOfBoundsException::class.java) { pipe.input.read(buf, 8, 3) }

        pipe.output.write(buf, 0, 0)
        assertEquals(0, pipe.input.read(buf, 0, 0))

        // Interrupted blocked reader
        val readerInterruptedFlag = AtomicBoolean(false)
        val readerError = AtomicReference<Throwable?>()
        val readerStarted = CountDownLatch(1)
        val reader = Thread {
            readerStarted.countDown()
            try {
                pipe.input.read(buf)
            } catch (t: Throwable) {
                readerError.set(t)
                readerInterruptedFlag.set(Thread.currentThread().isInterrupted)
            }
        }
        reader.start()
        assertTrue(readerStarted.await(5, TimeUnit.SECONDS))
        Thread.sleep(30)
        reader.interrupt()
        reader.join(5_000)
        assertFalse(reader.isAlive)
        assertTrue("Expected InterruptedIOException, got ${readerError.get()}", readerError.get() is InterruptedIOException)
        assertTrue("Interrupt flag should be restored", readerInterruptedFlag.get())

        // Interrupted blocked writer
        pipe.output.write(ByteArray(64))
        val writerInterruptedFlag = AtomicBoolean(false)
        val writerError = AtomicReference<Throwable?>()
        val writerStarted = CountDownLatch(1)
        val writer = Thread {
            writerStarted.countDown()
            try {
                pipe.output.write(buf, 0, 1)
            } catch (t: Throwable) {
                writerError.set(t)
                writerInterruptedFlag.set(Thread.currentThread().isInterrupted)
            }
        }
        writer.start()
        assertTrue(writerStarted.await(5, TimeUnit.SECONDS))
        Thread.sleep(30)
        writer.interrupt()
        writer.join(5_000)
        assertFalse(writer.isAlive)
        assertTrue("Expected InterruptedIOException, got ${writerError.get()}", writerError.get() is InterruptedIOException)
        assertTrue("Interrupt flag should be restored", writerInterruptedFlag.get())

        // Zero-length write on closed pipe throws IOException
        pipe.closeInput()
        assertThrows(IOException::class.java) { pipe.output.write(buf, 0, 0) }
    }

    private fun readFully(input: java.io.InputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val n = input.read(dest, offset, dest.size - offset)
            assertTrue("Unexpected EOF after $offset bytes", n > 0)
            offset += n
        }
    }
}
